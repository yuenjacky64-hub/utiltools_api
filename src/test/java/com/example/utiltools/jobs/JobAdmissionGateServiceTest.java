package com.example.utiltools.jobs;

import com.example.utiltools.audit.model.AuditEntry;
import com.example.utiltools.audit.model.OperationType;
import com.example.utiltools.audit.service.AuditJournalService;
import com.example.utiltools.crypto.dto.HashRequest;
import com.example.utiltools.crypto.dto.HashResponse;
import com.example.utiltools.crypto.service.CryptoService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Service-level contract of the process-wide, token-fenced job admission suspension gate
 * (REQ-01, REQ-02, REQ-03, REQ-06): the snapshot/token lifecycle, the 409 refusals with no mutation
 * on every new admission path, the drain-not-drop behaviour of already-admitted work and the
 * audit-journal silence of both gate moves.
 *
 * <p>Plain JUnit 5 + AssertJ, no Spring context, and a {@link MutableJobClock} so every instant the
 * gate stamps or compares is deterministic.</p>
 */
class JobAdmissionGateServiceTest {

    private static final long TIMEOUT_SECONDS = 10;
    private static final Instant START = Instant.parse("2026-01-01T00:00:00Z");
    private static final long LEASE_SECONDS = 30;
    private static final long RETENTION_SECONDS = 300;
    private static final int MAX_ATTEMPTS = 3;
    private static final String CLIENT = "198.51.100.7";
    private static final String REASON = "planned hashing key rotation";

    private BatchHashJobService service;
    private GateCryptoService crypto;

    @AfterEach
    void tearDown() {
        if (crypto != null) {
            crypto.releaseAll();
        }
        if (service != null) {
            service.shutdown();
        }
    }

    /**
     * DOD-01 (REQ-01): the three moves of the gate state machine. A released gate reports three
     * nulls; a suspend stamps the operator instant, a fresh opaque token and the reason; a resume
     * with that exact token echoes the released interval once and drops the token, so a replay can
     * only answer 409 and the next suspend issues a different token.
     */
    @Test
    @DisplayName("REQ-01: suspend and resume flip the snapshot and issue exactly one usable token")
    void suspendAndResumeFlipTheSnapshotAndIssueOneToken() {
        MutableJobClock clock = new MutableJobClock(START);
        service = newService(new CryptoService(), clock, journal(), 0);

        JobAdmissionGateResponse released = service.admissionGate();
        assertThat(released.suspended()).isFalse();
        assertThat(released.suspensionId()).isNull();
        assertThat(released.suspendedAt()).isNull();
        assertThat(released.reason()).isNull();

        clock.advanceSeconds(120);
        JobAdmissionGateResponse closed = service.suspendAdmission(REASON);
        assertThat(closed.suspended()).isTrue();
        assertThat(closed.suspensionId()).isNotBlank()
                .hasSizeLessThanOrEqualTo(BatchHashJobService.MAX_ADMISSION_SUSPENSION_ID_LENGTH);
        assertThat(closed.suspendedAt()).isEqualTo(START.plusSeconds(120));
        assertThat(closed.reason()).isEqualTo(REASON);
        // The read route reports exactly the closed snapshot and changes nothing.
        assertThat(service.admissionGate()).isEqualTo(closed);
        assertThat(service.admissionGate()).isEqualTo(closed);

        // The resume echoes the released interval once and the gate forgets the token.
        JobAdmissionGateResponse resumed = service.resumeAdmission(closed.suspensionId());
        assertThat(resumed.suspended()).isFalse();
        assertThat(resumed.suspensionId()).isEqualTo(closed.suspensionId());
        assertThat(resumed.suspendedAt()).isEqualTo(closed.suspendedAt());
        assertThat(resumed.reason()).isEqualTo(REASON);
        assertThat(service.admissionGate())
                .isEqualTo(new JobAdmissionGateResponse(false, null, null, null));

        // The consumed token can never reopen anything: no gate is active any more.
        assertThatThrownBy(() -> service.resumeAdmission(closed.suspensionId()))
                .isInstanceOf(JobAdmissionGateConflictException.class)
                .hasMessageContaining("not suspended")
                .satisfies(thrown -> assertThat(
                        ((JobAdmissionGateConflictException) thrown).kind())
                        .isEqualTo(JobAdmissionGateConflictException.Kind.NOT_SUSPENDED));

        // A later window issues a different token, so the previous one stays dead.
        JobAdmissionGateResponse second = service.suspendAdmission("second window");
        assertThat(second.suspensionId()).isNotEqualTo(closed.suspensionId());
        assertThat(service.admissionGate()).isEqualTo(second);
    }

    /**
     * DOD-03 (REQ-01): a second suspend while the gate is closed is a 409 conflict that leaves the
     * active suspension byte-identical — same token, same instant, same reason — even after the
     * clock has moved on.
     */
    @Test
    @DisplayName("REQ-01: a second suspend is a 409 conflict that mutates nothing")
    void secondSuspendIs409ConflictWithoutMutation() {
        MutableJobClock clock = new MutableJobClock(START);
        service = newService(new CryptoService(), clock, journal(), 0);
        JobAdmissionGateResponse closed = service.suspendAdmission(REASON);
        clock.advanceSeconds(600);

        assertThatThrownBy(() -> service.suspendAdmission("a competing operator"))
                .isInstanceOf(JobAdmissionGateConflictException.class)
                .hasMessageContaining("already suspended")
                .satisfies(thrown -> {
                    JobAdmissionGateConflictException conflict =
                            (JobAdmissionGateConflictException) thrown;
                    assertThat(conflict.kind()).isEqualTo(
                            JobAdmissionGateConflictException.Kind.ALREADY_SUSPENDED);
                    assertThat(conflict.suspendedAt()).isEqualTo(closed.suspendedAt());
                });

        // The winner's token, instant and reason are untouched and still resume the gate.
        assertThat(service.admissionGate()).isEqualTo(closed);
        assertThat(service.resumeAdmission(closed.suspensionId()).suspended()).isFalse();
    }

    /**
     * DOD-03 (REQ-01): a resume with a stale or unknown token is a 409 TOKEN_MISMATCH, a resume with
     * no gate active is a 409 NOT_SUSPENDED, and neither moves the gate — the live token still
     * works afterwards.
     */
    @Test
    @DisplayName("REQ-01: a stale-token resume and a resume of a released gate are 409s with no mutation")
    void resumeWithStaleTokenOrNoGateIs409WithoutMutation() {
        MutableJobClock clock = new MutableJobClock(START);
        service = newService(new CryptoService(), clock, journal(), 0);

        assertThatThrownBy(() -> service.resumeAdmission("no-such-token"))
                .isInstanceOf(JobAdmissionGateConflictException.class)
                .hasMessageContaining("not suspended")
                .satisfies(thrown -> {
                    JobAdmissionGateConflictException conflict =
                            (JobAdmissionGateConflictException) thrown;
                    assertThat(conflict.kind()).isEqualTo(
                            JobAdmissionGateConflictException.Kind.NOT_SUSPENDED);
                    assertThat(conflict.suspendedAt()).isNull();
                });
        assertThat(service.admissionGate().suspended()).isFalse();

        JobAdmissionGateResponse closed = service.suspendAdmission(REASON);
        for (String stale : List.of("stale-token", "", " " + closed.suspensionId(),
                closed.suspensionId().toUpperCase())) {
            assertThatThrownBy(() -> service.resumeAdmission(stale))
                    .isInstanceOf(JobAdmissionGateConflictException.class)
                    .hasMessageContaining("suspensionId does not match")
                    .satisfies(thrown -> {
                        JobAdmissionGateConflictException conflict =
                                (JobAdmissionGateConflictException) thrown;
                        assertThat(conflict.kind()).isEqualTo(
                                JobAdmissionGateConflictException.Kind.TOKEN_MISMATCH);
                        assertThat(conflict.suspendedAt()).isEqualTo(closed.suspendedAt());
                    });
            assertThat(service.admissionGate()).isEqualTo(closed);
        }

        // The active token survived every refusal and still reopens the gate.
        assertThat(service.resumeAdmission(closed.suspensionId()).suspended()).isFalse();
    }

    /**
     * DOD-03 (REQ-01): the service re-validates the reason bound so a direct caller cannot publish
     * an unbounded or control-bearing reason; a valid 200-character reason is accepted and no
     * refusal ever closes the gate.
     */
    @Test
    @DisplayName("REQ-01: blank, oversized and control-character reasons are refused without closing the gate")
    void suspendRejectsBlankOversizeAndControlReason() {
        service = newService(new CryptoService(), new MutableJobClock(START), journal(), 0);

        List<String> refused = new ArrayList<>();
        refused.add(null);
        refused.add("");
        refused.add("   ");
        refused.add("x".repeat(BatchHashJobService.MAX_ADMISSION_SUSPENSION_REASON_LENGTH + 1));
        refused.add("line\nbreak");
        refused.add("tab\there");
        refused.add("carriage\rreturn");
        refused.add("bell\u0007");
        for (String reason : refused) {
            assertThatThrownBy(() -> service.suspendAdmission(reason))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("reason must be 1..200 printable characters");
            assertThat(service.admissionGate().suspended()).isFalse();
        }

        // The exact bound is accepted, and the stored reason is the operator's own text.
        String maximal = "r".repeat(BatchHashJobService.MAX_ADMISSION_SUSPENSION_REASON_LENGTH);
        JobAdmissionGateResponse closed = service.suspendAdmission(maximal);
        assertThat(closed.suspended()).isTrue();
        assertThat(closed.reason()).isEqualTo(maximal);
    }

    /**
     * DOD-01 (REQ-02): while the gate is closed every new admission path — submit, retry,
     * retry-failed and redrive — answers the gate's own 409, and the refusal carries the instant the
     * active suspension was opened so the caller can correlate it with the GET snapshot.
     */
    @Test
    @DisplayName("REQ-02: submit, retry, retry-failed and redrive are all refused with 409 while suspended")
    void submitRetryRetryFailedAndRedriveAreRefusedWith409WhileSuspended() throws Exception {
        crypto = new GateCryptoService();
        // retry: one whole-attempt fault, so attempt 1 fails and attempt 2 is still affordable.
        crypto.wholeAttemptFault("retryme", 1);
        // redrive: the whole attempt budget is spent, which is exactly what redrive buys back.
        crypto.wholeAttemptFault("redriveme", MAX_ATTEMPTS);
        // retry-failed: an item-level failure, recorded in failedItems.
        crypto.itemFault("rehashme", 1);
        MutableJobClock clock = new MutableJobClock(START);
        service = newService(crypto, clock, journal(), 0);

        BatchHashJobResponse retryable = awaitStatus(
                service.submit(request(List.of("retryme", "tail-1")), CLIENT).jobId(),
                JobStatus.FAILED);
        assertThat(retryable.attempt()).isEqualTo(1);
        assertThat(retryable.attempt()).isLessThan(retryable.maxAttempts());
        BatchHashJobResponse redrivable = submitRedriveEligible(List.of("redriveme"));
        assertThat(redrivable.attempt()).isEqualTo(MAX_ATTEMPTS);
        BatchHashJobResponse rehashable = awaitStatus(
                service.submit(request(List.of("rehashme", "tail-2")), CLIENT).jobId(),
                JobStatus.FAILED);
        assertThat(rehashable.failedItems()).containsExactly(0);
        awaitCountersBaseline();

        JobAdmissionGateResponse closed = service.suspendAdmission(REASON);

        assertRefusedAsSuspended(closed, () -> service.submit(
                request(List.of("fresh-item")), CLIENT));
        assertRefusedAsSuspended(closed, () -> service.retry(retryable.jobId()));
        assertRefusedAsSuspended(closed,
                () -> service.retryFailedItems(rehashable.jobId(), rehashable.attempt()));
        assertRefusedAsSuspended(closed,
                () -> service.redrive(redrivable.jobId(), redrivable.attempt()));

        // Every refused path left the registry exactly as it was and admitted nothing.
        assertThat(service.listJobs(null, 100)).hasSize(3);
        assertThat(service.redriveLog(100)).isEmpty();
        assertThat(service.activeJobsForClient(CLIENT)).isZero();
        assertThat(service.reservedCapacityForTests()).isZero();
        assertThat(service.runningJobsTotalForTests()).isZero();

        // After resume the same calls succeed, which proves the refusals were the gate and nothing else.
        service.resumeAdmission(closed.suspensionId());
        assertThat(service.retry(retryable.jobId()).status()).isEqualTo(JobStatus.QUEUED);
        assertThat(service.retryFailedItems(rehashable.jobId(), rehashable.attempt()).status())
                .isEqualTo(JobStatus.QUEUED);
        assertThat(service.redrive(redrivable.jobId(), redrivable.attempt()).status())
                .isEqualTo(JobStatus.QUEUED);
    }

    /**
     * DOD-02 (REQ-02): a refused admission is a pure read. The job snapshots, the idempotency
     * index, the per-client quota, {@code reservedCapacity}, the running-slot count, the
     * attempt/redrives/autoFailovers counters, the attempt correlation, the redrive log and the
     * audit journal are all byte-identical after the four refusals, and the same idempotency key
     * still submits exactly once after resume.
     */
    @Test
    @DisplayName("REQ-02: a refused admission leaves snapshot, counters, idempotency index and journal unchanged")
    void refusedAdmissionLeavesSnapshotCountersIdempotencyAndJournalUnchanged() throws Exception {
        crypto = new GateCryptoService();
        crypto.wholeAttemptFault("retryme", 1);
        crypto.wholeAttemptFault("redriveme", MAX_ATTEMPTS);
        crypto.itemFault("rehashme", 1);
        AuditJournalService journal = journal();
        MutableJobClock clock = new MutableJobClock(START);
        service = newService(crypto, clock, journal, 0);

        BatchHashJobResponse retryable = awaitStatus(
                service.submit(request(List.of("retryme", "tail-1")), CLIENT).jobId(),
                JobStatus.FAILED);
        BatchHashJobResponse redrivable = submitRedriveEligible(List.of("redriveme"));
        BatchHashJobResponse rehashable = awaitStatus(
                service.submit(request(List.of("rehashme", "tail-2")), CLIENT).jobId(),
                JobStatus.FAILED);
        awaitCountersBaseline();

        JobAdmissionGateResponse closed = service.suspendAdmission(REASON);

        List<BatchHashJobResponse> jobsBefore = service.listJobs(null, 100);
        List<AuditEntry> journalBefore = journal.list(500, null);
        JobsQuarantineStatusResponse quarantineBefore = service.quarantineStatus();
        assertThat(journalBefore).isNotEmpty();
        assertThat(journalBefore).hasSize(MAX_ATTEMPTS + 2);

        assertRefusedAsSuspended(closed, () -> service.submit(
                request(List.of("fresh-item"), "fresh-key"), CLIENT));
        assertRefusedAsSuspended(closed, () -> service.retry(retryable.jobId()));
        assertRefusedAsSuspended(closed,
                () -> service.retryFailedItems(rehashable.jobId(), rehashable.attempt()));
        assertRefusedAsSuspended(closed,
                () -> service.redrive(redrivable.jobId(), redrivable.attempt()));

        // Nothing moved: no job row, no counter, no index entry, no log row, no journal entry.
        assertThat(service.listJobs(null, 100)).isEqualTo(jobsBefore);
        assertThat(service.getJob(retryable.jobId())).isEqualTo(retryable);
        assertThat(service.getJob(redrivable.jobId())).isEqualTo(redrivable);
        assertThat(service.getJob(rehashable.jobId())).isEqualTo(rehashable);
        assertThat(service.quarantineStatus()).isEqualTo(quarantineBefore);
        assertThat(journal.list(500, null)).isEqualTo(journalBefore);
        assertThat(service.redriveLog(100)).isEmpty();
        assertThat(service.forceCancelLog(100)).isEmpty();
        assertThat(counters()).containsExactly(0, 0, 0, 0);
        // No job row was created by the refused submit either.
        assertThat(service.listJobs(null, 100)).hasSize(3);

        // The refused submit registered no idempotency mapping: after resume the same key enrols a
        // brand-new job that hashes its item exactly once, and a second submit of that key dedupes.
        service.resumeAdmission(closed.suspensionId());
        BatchHashJobResponse admitted = service.submit(
                request(List.of("fresh-item"), "fresh-key"), CLIENT);
        assertThat(jobsBefore).noneMatch(job -> job.jobId().equals(admitted.jobId()));
        awaitStatus(admitted.jobId(), JobStatus.COMPLETED);
        assertThat(crypto.count("fresh-item")).isEqualTo(1);
        assertThat(service.submit(request(List.of("fresh-item"), "fresh-key"), CLIENT).jobId())
                .isEqualTo(admitted.jobId());
    }

    /**
     * DOD-05 (REQ-03): drain-not-drop. While the gate is closed, already-admitted work keeps
     * dispatching, hashing, heartbeating, cancelling, being force-cancelled, completing and being
     * evicted; after resume, admissions work normally again.
     */
    @Test
    @DisplayName("REQ-03: already-admitted jobs keep draining while the gate is closed")
    void alreadyAdmittedJobsDrainWhileGateIsActive() throws Exception {
        crypto = new GateCryptoService();
        crypto.armGate("wedge", 1);
        crypto.armGate("wedge-2", 1);
        AuditJournalService journal = journal();
        MutableJobClock clock = new MutableJobClock(START);
        service = newService(crypto, clock, journal, 0);

        BatchHashJobResponse running = service.submit(
                request(List.of("wedge", "tail-1")), CLIENT);
        BatchHashJobResponse runningToForce = service.submit(
                request(List.of("wedge-2", "tail-2")), CLIENT);
        assertThat(crypto.awaitEntered("wedge")).isTrue();
        assertThat(crypto.awaitEntered("wedge-2")).isTrue();
        BatchHashJobResponse queued = service.submit(request(List.of("q-1", "q-2")), CLIENT);
        BatchHashJobResponse queuedToCancel = service.submit(request(List.of("c-1")), CLIENT);
        assertThat(queued.status()).isEqualTo(JobStatus.QUEUED);
        assertThat(queuedToCancel.status()).isEqualTo(JobStatus.QUEUED);
        assertThat(service.reservedCapacityForTests()).isEqualTo(4);

        JobAdmissionGateResponse closed = service.suspendAdmission(REASON);

        // New work is refused while the gate is closed ...
        assertRefusedAsSuspended(closed, () -> service.submit(request(List.of("late")), CLIENT));
        assertThat(service.reservedCapacityForTests()).isEqualTo(4);

        // ... but the lease of a RUNNING job is still renewed by heartbeat.
        clock.advanceSeconds(5);
        BatchHashJobResponse heartbeated = service.heartbeat(running.jobId());
        assertThat(heartbeated.lastHeartbeatAt()).isEqualTo(START.plusSeconds(5));
        assertThat(heartbeated.executionLeaseExpiresAt())
                .isEqualTo(START.plusSeconds(5 + LEASE_SECONDS));

        // A queued job is still withdrawable outright.
        assertThat(service.cancel(queuedToCancel.jobId()).status()).isEqualTo(JobStatus.CANCELLED);
        // A running job still moves to CANCELLING and can still be force-cancelled.
        assertThat(service.cancel(runningToForce.jobId()).status())
                .isEqualTo(JobStatus.CANCELLING);
        BatchHashJobResponse forced = service.forceCancel(
                runningToForce.jobId(), 1, "operator force-cancel during the gate window");
        assertThat(forced.status()).isEqualTo(JobStatus.CANCELLED);

        // The admitted work still dispatches and completes: the freed worker picks up the queue.
        crypto.unblock("wedge");
        crypto.unblock("wedge-2");
        assertThat(awaitStatus(running.jobId(), JobStatus.COMPLETED).results()).hasSize(2);
        assertThat(awaitStatus(queued.jobId(), JobStatus.COMPLETED).results()).hasSize(2);
        assertThat(crypto.count("q-1")).isEqualTo(1);
        assertThat(crypto.count("tail-1")).isEqualTo(1);

        // Retention eviction still runs while the gate is closed.
        clock.advanceSeconds(RETENTION_SECONDS + 1);
        assertThat(service.evictExpiredJobs(clock.instant())).isGreaterThanOrEqualTo(2);
        assertThatThrownBy(() -> service.getJob(queued.jobId()))
                .isInstanceOf(JobNotFoundException.class);

        // After resume, admissions are accepted and run normally again.
        assertThat(service.resumeAdmission(closed.suspensionId()).suspended()).isFalse();
        BatchHashJobResponse afterResume = service.submit(
                request(List.of("resumed-item")), CLIENT);
        assertThat(awaitStatus(afterResume.jobId(), JobStatus.COMPLETED).attempt()).isEqualTo(1);
        assertThat(crypto.count("resumed-item")).isEqualTo(1);
    }

    /**
     * DOD-06 (REQ-03): neither gate move writes an audit journal entry, and neither touches a job
     * row — the registry, the counters and every snapshot are byte-identical across suspend and
     * resume, while the job the gate was closed around still completes.
     */
    @Test
    @DisplayName("REQ-03: suspend and resume write no audit journal entry and touch no job row")
    void suspendAndResumeWriteNoAuditJournalEntry() throws Exception {
        crypto = new GateCryptoService();
        crypto.armGate("wedge", 1);
        AuditJournalService journal = journal();
        MutableJobClock clock = new MutableJobClock(START);
        service = newService(crypto, clock, journal, 0);

        BatchHashJobResponse running = service.submit(
                request(List.of("wedge", "tail")), CLIENT);
        assertThat(crypto.awaitEntered("wedge")).isTrue();
        BatchHashJobResponse snapshotBefore = service.getJob(running.jobId());
        List<BatchHashJobResponse> jobsBefore = service.listJobs(null, 100);
        List<AuditEntry> journalBefore = journal.list(500, null);
        assertThat(journalBefore).hasSize(1);
        assertThat(journalBefore.get(0).operation()).isEqualTo(OperationType.BATCH_HASH);

        JobAdmissionGateResponse closed = service.suspendAdmission(REASON);
        assertThat(service.listJobs(null, 100)).isEqualTo(jobsBefore);
        assertThat(service.getJob(running.jobId())).isEqualTo(snapshotBefore);
        assertThat(journal.list(500, null)).isEqualTo(journalBefore);

        // The refused admission writes no journal entry either.
        assertRefusedAsSuspended(closed, () -> service.submit(request(List.of("late")), CLIENT));
        assertThat(journal.list(500, null)).isEqualTo(journalBefore);

        service.resumeAdmission(closed.suspensionId());
        assertThat(service.listJobs(null, 100)).isEqualTo(jobsBefore);
        assertThat(service.getJob(running.jobId())).isEqualTo(snapshotBefore);
        assertThat(journal.list(500, null)).isEqualTo(journalBefore);

        // The one journal entry stays the job's own; the gate added none of its own.
        crypto.unblock("wedge");
        awaitStatus(running.jobId(), JobStatus.COMPLETED);
        List<AuditEntry> afterDrain = journal.list(500, null);
        assertThat(afterDrain).hasSize(1);
        assertThat(afterDrain.get(0).operation()).isEqualTo(OperationType.BATCH_HASH);
        assertThat(afterDrain).noneMatch(entry -> entry.operation() != OperationType.BATCH_HASH);
    }

    // ---------------------------------------------------------------------------------------------
    // Fixtures
    // ---------------------------------------------------------------------------------------------

    private static void assertRefusedAsSuspended(JobAdmissionGateResponse closed,
            org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call)
                .isInstanceOf(JobAdmissionSuspendedException.class)
                .hasMessage("job admission is suspended")
                .satisfies(thrown -> assertThat(
                        ((JobAdmissionSuspendedException) thrown).suspendedAt())
                        .isEqualTo(closed.suspendedAt()));
    }

    /** Two workers, 10 queue slots, 3 attempts, a 30 s lease, no auto-failover, a fixed clock. */
    private BatchHashJobService newService(CryptoService cryptoService, MutableJobClock clock,
            AuditJournalService journal, int maxAutoFailovers) {
        return new BatchHashJobService(cryptoService, 2, 10, RETENTION_SECONDS, MAX_ATTEMPTS,
                LEASE_SECONDS, 5000, 2, 10, 0L, BatchHashJobService.DEFAULT_MAX_RETAINED_JOBS,
                maxAutoFailovers, BatchHashJobService.DEFAULT_MAX_REDRIVES, clock, journal);
    }

    private static BatchHashRequest request(List<String> items) {
        return new BatchHashRequest("SHA-256", items, null, null);
    }

    private static BatchHashRequest request(List<String> items, String idempotencyKey) {
        return new BatchHashRequest("SHA-256", items, null, idempotencyKey);
    }

    /**
     * Submits a job and spends its whole attempt budget through the retry route, so the returned
     * snapshot is {@code FAILED} at {@code attempt == maxAttempts} — the exactly-redrive-eligible
     * shape ({@code redriveEligible} requires the attempt budget to be spent).
     */
    private BatchHashJobResponse submitRedriveEligible(List<String> items)
            throws InterruptedException {
        BatchHashJobResponse snapshot = awaitStatus(
                service.submit(request(items), CLIENT).jobId(), JobStatus.FAILED);
        while (snapshot.attempt() < snapshot.maxAttempts()) {
            assertThat(service.retry(snapshot.jobId()).status()).isEqualTo(JobStatus.QUEUED);
            snapshot = awaitStatus(snapshot.jobId(), JobStatus.FAILED);
        }
        return snapshot;
    }

    private static AuditJournalService journal() {
        return new AuditJournalService(new ObjectMapper(), 200, 65536, 300L);
    }

    /** The four observable admission counters: active, reserved, running-per-client, running-total. */
    private List<Integer> counters() {
        return List.of(
                service.activeJobsForClient(CLIENT),
                service.reservedCapacityForTests(),
                service.runningJobsForClient(CLIENT),
                service.runningJobsTotalForTests());
    }

    /** Waits for the counters to be handed back by a terminal transition. */
    private void awaitCountersBaseline() throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
        while (System.nanoTime() < deadline) {
            if (counters().equals(List.of(0, 0, 0, 0))) {
                return;
            }
            Thread.sleep(10);
        }
        throw new AssertionError("counters did not return to baseline: " + counters());
    }

    private BatchHashJobResponse awaitStatus(String jobId, JobStatus expected)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
        while (System.nanoTime() < deadline) {
            BatchHashJobResponse snapshot = service.getJob(jobId);
            if (snapshot.status() == expected) {
                return snapshot;
            }
            Thread.sleep(10);
        }
        throw new AssertionError("job " + jobId + " did not reach " + expected + "; last="
                + service.getJob(jobId));
    }

    /**
     * The whole-attempt fault a {@link CryptoService} raises as an unchecked {@link Error}: it
     * reaches the worker's outer fence and fails the whole attempt (an item-level
     * {@link RuntimeException} would instead be recorded as that item's own failure).
     */
    private static final class WholeAttemptFault extends Error {

        private WholeAttemptFault(String message) {
            super(message);
        }
    }

    /**
     * Hashing stub that can fail a whole attempt a bounded number of times, fail a single item a
     * bounded number of times, and block a worker inside {@code hash()} on a latch so an attempt can
     * be held mid-batch across a gate move. Every other item delegates to real hashing.
     */
    private static final class GateCryptoService extends CryptoService {

        private final Map<String, AtomicInteger> attemptFaults = new ConcurrentHashMap<>();
        private final Map<String, AtomicInteger> itemFaults = new ConcurrentHashMap<>();
        private final Map<String, Gate> gates = new ConcurrentHashMap<>();
        private final Map<String, AtomicInteger> invocations = new ConcurrentHashMap<>();

        /** The next {@code times} hashes of {@code item} abort the whole attempt. */
        private void wholeAttemptFault(String item, int times) {
            attemptFaults.put(item, new AtomicInteger(times));
        }

        /** The next {@code times} hashes of {@code item} fail that item only. */
        private void itemFault(String item, int times) {
            itemFaults.put(item, new AtomicInteger(times));
        }

        /** The next {@code times} hashes of {@code item} block until {@link #unblock(String)}. */
        private void armGate(String item, int times) {
            gates.put(item, new Gate(times));
        }

        private boolean awaitEntered(String item) throws InterruptedException {
            Gate gate = gates.get(item);
            return gate != null && gate.entered.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        }

        private void unblock(String item) {
            Gate gate = gates.get(item);
            if (gate != null) {
                gate.released.countDown();
            }
        }

        private void releaseAll() {
            gates.values().forEach(gate -> gate.released.countDown());
        }

        private int count(String item) {
            AtomicInteger counter = invocations.get(item);
            return counter == null ? 0 : counter.get();
        }

        @Override
        public HashResponse hash(HashRequest request) {
            String content = request.content();
            invocations.computeIfAbsent(content, key -> new AtomicInteger()).incrementAndGet();
            AtomicInteger aborts = attemptFaults.get(content);
            if (aborts != null && aborts.getAndUpdate(n -> n > 0 ? n - 1 : 0) > 0) {
                throw new WholeAttemptFault("transient hashing failure for " + content);
            }
            Gate gate = gates.get(content);
            if (gate != null && gate.remaining.getAndUpdate(n -> n > 0 ? n - 1 : 0) > 0) {
                gate.entered.countDown();
                try {
                    gate.released.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            AtomicInteger failures = itemFaults.get(content);
            if (failures != null && failures.getAndUpdate(n -> n > 0 ? n - 1 : 0) > 0) {
                throw new IllegalStateException("transient item failure for " + content);
            }
            return super.hash(request);
        }

        private static final class Gate {

            private final AtomicInteger remaining;
            private final CountDownLatch entered = new CountDownLatch(1);
            private final CountDownLatch released = new CountDownLatch(1);

            private Gate(int times) {
                this.remaining = new AtomicInteger(times);
            }
        }
    }
}
