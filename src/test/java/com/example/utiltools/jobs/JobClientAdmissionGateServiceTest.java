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
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Service-level contract of the operator-fenced <em>per-client</em> batch-hash job admission gate
 * (REQ-01, REQ-02, REQ-03, REQ-04, REQ-06).
 *
 * <p>The gate is addressed externally only by the selector {@code jobId} and the opaque
 * {@code suspensionId}, is keyed internally by the normalized client key, refuses every admission
 * path of the gated client only, and never discloses that key.</p>
 *
 * <p>Plain JUnit 5 + AssertJ, no Spring context, and a {@link MutableJobClock} so every instant the
 * gate stamps or compares is deterministic.</p>
 */
class JobClientAdmissionGateServiceTest {

    private static final long TIMEOUT_SECONDS = 10;
    private static final Instant START = Instant.parse("2026-01-01T00:00:00Z");
    private static final long LEASE_SECONDS = 30;
    private static final long RETENTION_SECONDS = 300;
    private static final int MAX_ATTEMPTS = 3;
    private static final int DEFAULT_GATES = 100;
    private static final String CLIENT_A = "198.51.100.7";
    private static final String CLIENT_B = "203.0.113.28";
    private static final String CLIENT_C = "203.0.113.29";
    private static final String REASON = "noisy client isolation window";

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
     * DOD-07 (REQ-02): a non-positive {@code utiltools.jobs.max-client-admission-gates} fails
     * construction (and therefore application startup) with the property name in the error, so a
     * bound that would refuse every per-client suspend is rejected loudly instead of silently.
     */
    @Test
    @DisplayName("REQ-02/DOD-07: a non-positive max-client-admission-gates fails startup naming the property")
    void nonPositiveMaxClientAdmissionGatesFailsStartupNamingTheProperty() {
        for (int invalid : List.of(0, -1, -100)) {
            assertThatThrownBy(() -> newService(new CryptoService(), new MutableJobClock(START),
                    journal(), invalid))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("utiltools.jobs.max-client-admission-gates")
                    .hasMessageContaining(Integer.toString(invalid));
        }
        // The positive bound is accepted and the default of 100 still builds a working service.
        service = newService(new CryptoService(), new MutableJobClock(START), journal(),
                DEFAULT_GATES);
        assertThat(service.clientAdmissionGates()).isEmpty();
    }

    /**
     * DOD-01 / DOD-05 (REQ-01, REQ-02): the per-client gate state machine. The selector resolves
     * to the job's normalized client key under the registry lock; the opened gate reports only the
     * opaque token, the selector, the opening instant and the reason; the read route is oldest-first
     * and mutates nothing; and the resume is token-fenced - the exact token releases exactly one
     * gate once, a replay answers {@code 409 TOKEN_MISMATCH} and the next window issues a different
     * token.
     */
    @Test
    @DisplayName("REQ-01/DOD-01: suspend, list and resume flip one per-client gate and issue exactly one token")
    void suspendListAndResumeFlipOneClientGate() throws Exception {
        MutableJobClock clock = new MutableJobClock(START);
        service = newService(new CryptoService(), clock, journal(), DEFAULT_GATES);
        String selectorA = completedJob(CLIENT_A, "a-item");
        String selectorB = completedJob(CLIENT_B, "b-item");

        assertThat(service.clientAdmissionGates()).isEmpty();

        // -- 200: suspend by selector, no raw client key on the wire.
        clock.advanceSeconds(120);
        JobClientAdmissionGateResponse gateA = service.suspendClientAdmission(selectorA, REASON);
        assertThat(gateA.suspended()).isTrue();
        assertThat(gateA.jobId()).isEqualTo(selectorA);
        assertThat(gateA.suspensionId()).isNotBlank()
                .hasSizeLessThanOrEqualTo(
                        BatchHashJobService.MAX_CLIENT_ADMISSION_SUSPENSION_ID_LENGTH);
        assertThat(gateA.suspendedAt()).isEqualTo(START.plusSeconds(120));
        assertThat(gateA.reason()).isEqualTo(REASON);

        // -- The read route reports the live gates oldest first and mutates nothing.
        clock.advanceSeconds(60);
        JobClientAdmissionGateResponse gateB = service.suspendClientAdmission(selectorB, REASON);
        List<JobClientAdmissionGateResponse> live = service.clientAdmissionGates();
        assertThat(live).containsExactly(gateA, gateB);
        assertThat(service.clientAdmissionGates()).isEqualTo(live);

        // -- 200: the exact token retires exactly that gate and echoes it once.
        clock.advanceSeconds(60);
        JobClientAdmissionGateResponse resumed = service.resumeClientAdmission(gateA.suspensionId());
        assertThat(resumed.suspended()).isFalse();
        assertThat(resumed.suspensionId()).isEqualTo(gateA.suspensionId());
        assertThat(resumed.jobId()).isEqualTo(selectorA);
        assertThat(resumed.suspendedAt()).isEqualTo(gateA.suspendedAt());
        assertThat(resumed.reason()).isEqualTo(REASON);
        // The other client's gate is untouched: no rotation, no retirement.
        assertThat(service.clientAdmissionGates()).containsExactly(gateB);

        // -- The retired token can never release another gate, and a replay finds it stale.
        assertThatThrownBy(() -> service.resumeClientAdmission(gateA.suspensionId()))
                .isInstanceOf(JobAdmissionGateConflictException.class)
                .satisfies(thrown -> assertThat(
                        ((JobAdmissionGateConflictException) thrown).kind())
                        .isEqualTo(JobAdmissionGateConflictException.Kind.TOKEN_MISMATCH));
        assertThat(service.clientAdmissionGates()).containsExactly(gateB);

        // -- A later window for the same client issues a different token.
        JobClientAdmissionGateResponse second = service.suspendClientAdmission(selectorA,
                "second window");
        assertThat(second.suspensionId()).isNotEqualTo(gateA.suspensionId());
        assertThat(service.clientAdmissionGates()).containsExactly(gateB, second);
    }

    /**
     * DOD-02 (REQ-04): with one client's gate closed, {@code submit}, {@code retry},
     * {@code retry-failed} and {@code redrive} for that client answer {@code 409
     * JOB_ADMISSION_SUSPENDED} and change no state, while another client's admissions still
     * succeed - and after resume the gated client is admitted again.
     */
    @Test
    @DisplayName("REQ-04/DOD-02: a closed per-client gate refuses every admission path for that client only")
    void closedGateRefusesEveryAdmissionPathForOneClientOnly() throws Exception {
        crypto = new GateCryptoService();
        AuditJournalService journal = journal();
        MutableJobClock clock = new MutableJobClock(START);
        service = newService(crypto, clock, journal, DEFAULT_GATES);

        // -- Shapes for the gated client: retryable, rehashable and exhausted (redrive-only).
        crypto.wholeAttemptFault("a-retry", 1);
        BatchHashJobResponse retryTarget = awaitStatus(
                service.submit(request(List.of("a-retry")), CLIENT_A).jobId(), JobStatus.FAILED);
        crypto.itemFault("a-rehash", 1);
        BatchHashJobResponse rehashTarget = awaitStatus(
                service.submit(request(List.of("a-rehash")), CLIENT_A).jobId(), JobStatus.FAILED);
        BatchHashJobResponse redriveTarget = exhaustedJob(CLIENT_A, "a-redrive");
        // A retryable FAILED job owned by another client: the isolation control.
        crypto.wholeAttemptFault("b-retry", 1);
        BatchHashJobResponse otherClient = awaitStatus(
                service.submit(request(List.of("b-retry")), CLIENT_B).jobId(), JobStatus.FAILED);

        // A FAILED status is published under the job monitor while the attempt's quota slot and
        // global capacity unit are returned just after it, so the baseline snapshots below are
        // taken once every terminal job has settled its reservations.
        awaitNoReservations();
        List<BatchHashJobResponse> jobsBefore = service.listJobs(null, 100);
        List<AuditEntry> journalBefore = journal.list(500, null);
        assertThat(journalBefore).isNotEmpty();

        // -- Close the gate through the selector of a job the noisy client owns.
        JobClientAdmissionGateResponse closed = service.suspendClientAdmission(
                redriveTarget.jobId(), REASON);
        assertThat(closed.suspended()).isTrue();

        // Every admission path of the gated client is refused with no mutation at all.
        assertRefusedAsSuspended(closed, () -> service.submit(request(List.of("late")), CLIENT_A));
        assertRefusedAsSuspended(closed, () -> service.retry(retryTarget.jobId()));
        assertRefusedAsSuspended(closed, () -> service.retryFailedItems(rehashTarget.jobId(), 1));
        assertRefusedAsSuspended(closed, () -> service.redrive(redriveTarget.jobId(), MAX_ATTEMPTS));

        assertThat(service.listJobs(null, 100)).isEqualTo(jobsBefore);
        assertThat(service.getJob(retryTarget.jobId())).isEqualTo(retryTarget);
        assertThat(service.getJob(rehashTarget.jobId())).isEqualTo(rehashTarget);
        assertThat(service.getJob(redriveTarget.jobId())).isEqualTo(redriveTarget);
        assertThat(service.activeJobsForClient(CLIENT_A)).isZero();
        assertThat(service.reservedCapacityForTests()).isZero();
        assertThat(service.runningJobsTotalForTests()).isZero();
        assertThat(journal.list(500, null)).isEqualTo(journalBefore);

        // -- The other client is untouched: its submit and its retry both still admit.
        BatchHashJobResponse admitted = service.submit(
                request(List.of("b-fresh")), CLIENT_B);
        assertThat(awaitStatus(admitted.jobId(), JobStatus.COMPLETED).attempt()).isEqualTo(1);
        assertThat(service.retry(otherClient.jobId()).status()).isEqualTo(JobStatus.QUEUED);
        assertThat(awaitStatus(otherClient.jobId(), JobStatus.COMPLETED).attempt()).isEqualTo(2);

        // -- Resume: the gated client is admitted again and its FAILED rows are operable again.
        assertThat(service.resumeClientAdmission(closed.suspensionId()).suspended()).isFalse();
        BatchHashJobResponse afterResume = service.submit(
                request(List.of("a-fresh")), CLIENT_A);
        assertThat(awaitStatus(afterResume.jobId(), JobStatus.COMPLETED).attempt()).isEqualTo(1);
        assertThat(service.retry(retryTarget.jobId()).status()).isEqualTo(JobStatus.QUEUED);
        assertThat(awaitStatus(retryTarget.jobId(), JobStatus.COMPLETED).attempt()).isEqualTo(2);
    }

    /**
     * DOD-05 (REQ-02, REQ-03): the suspend refusals in their fixed order, and every one of them
     * leaves the gate map and the job registry byte-identical. Unknown and evicted selectors are
     * {@code 404 JOB_NOT_FOUND}, a live process-wide gate wins ({@code PROCESS_WIDE_GATE_ACTIVE}),
     * a duplicate gate is {@code ALREADY_SUSPENDED}, the bounded map refuses at capacity with
     * {@code CLIENT_GATE_CAPACITY_EXCEEDED} and evicts no live gate, and every resume refusal is
     * {@code TOKEN_MISMATCH} or {@code NOT_SUSPENDED}.
     */
    @Test
    @DisplayName("REQ-02/REQ-03/DOD-05: suspend and resume refusals are ordered and mutate nothing")
    void suspendRefusalOrderAndEdgeCases() throws Exception {
        MutableJobClock clock = new MutableJobClock(START);
        // A bound of two gates makes the capacity refusal reachable.
        service = newService(new CryptoService(), clock, journal(), 2);

        // -- An already-evicted selector: a job that lapsed out of retention before the three live
        // selectors below were submitted.
        BatchHashJobResponse evicted = awaitStatus(
                service.submit(request(List.of("evict-me")), CLIENT_C).jobId(),
                JobStatus.COMPLETED);
        clock.advanceSeconds(RETENTION_SECONDS + 1);

        String selectorA = completedJob(CLIENT_A, "cap-a");
        String selectorB = completedJob(CLIENT_B, "cap-b");
        String selectorC = completedJob(CLIENT_C, "cap-c");
        assertThat(service.evictExpiredJobs(clock.instant())).isGreaterThanOrEqualTo(1);
        assertThatThrownBy(() -> service.getJob(evicted.jobId()))
                .isInstanceOf(JobNotFoundException.class);
        List<BatchHashJobResponse> jobsBefore = service.listJobs(null, 100);
        assertThat(jobsBefore).hasSize(3);

        // -- 400 path re-validated for direct callers: bad selector or bad reason, no gate opened.
        for (String badSelector : List.of("", "   ", "x".repeat(65), "evict\nme")) {
            assertThatThrownBy(() -> service.suspendClientAdmission(badSelector, REASON))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("jobId");
        }
        for (String badReason : List.of("", "   ", "x".repeat(201), "line\nbreak")) {
            assertThatThrownBy(() -> service.suspendClientAdmission(selectorA, badReason))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("reason");
        }
        assertThat(service.clientAdmissionGates()).isEmpty();

        // -- 404: an unknown selector resolves to no client and opens no gate.
        assertThatThrownBy(() -> service.suspendClientAdmission("no-such-job", REASON))
                .isInstanceOf(JobNotFoundException.class);
        assertThat(service.clientAdmissionGates()).isEmpty();

        // -- 404: an already-evicted selector is gone with its row.
        assertThatThrownBy(() -> service.suspendClientAdmission(evicted.jobId(), REASON))
                .isInstanceOf(JobNotFoundException.class);
        assertThat(service.clientAdmissionGates()).isEmpty();
        assertThat(service.listJobs(null, 100)).isEqualTo(jobsBefore);

        // -- 409 PROCESS_WIDE_GATE_ACTIVE: the process-wide gate overlays every client, so no
        // per-client gate can be opened while it is up.
        JobAdmissionGateResponse processWide = service.suspendAdmission("process-wide window");
        assertThatThrownBy(() -> service.suspendClientAdmission(selectorA, REASON))
                .isInstanceOf(JobAdmissionGateConflictException.class)
                .hasMessageContaining("process-wide")
                .satisfies(thrown -> {
                    JobAdmissionGateConflictException conflict =
                            (JobAdmissionGateConflictException) thrown;
                    assertThat(conflict.kind()).isEqualTo(
                            JobAdmissionGateConflictException.Kind.PROCESS_WIDE_GATE_ACTIVE);
                    assertThat(conflict.suspendedAt()).isEqualTo(processWide.suspendedAt());
                });
        assertThat(service.clientAdmissionGates()).isEmpty();
        assertThat(service.resumeAdmission(processWide.suspensionId()).suspended()).isFalse();

        // -- 200 twice, then 409 ALREADY_SUSPENDED for the same client with no rotation.
        JobClientAdmissionGateResponse gateA = service.suspendClientAdmission(selectorA, REASON);
        clock.advanceSeconds(30);
        assertThatThrownBy(() -> service.suspendClientAdmission(selectorA, "competing operator"))
                .isInstanceOf(JobAdmissionGateConflictException.class)
                .hasMessageContaining("already suspended")
                .satisfies(thrown -> {
                    JobAdmissionGateConflictException conflict =
                            (JobAdmissionGateConflictException) thrown;
                    assertThat(conflict.kind()).isEqualTo(
                            JobAdmissionGateConflictException.Kind.ALREADY_SUSPENDED);
                    assertThat(conflict.suspendedAt()).isEqualTo(gateA.suspendedAt());
                });
        assertThat(service.clientAdmissionGates()).containsExactly(gateA);

        JobClientAdmissionGateResponse gateB = service.suspendClientAdmission(selectorB, REASON);

        // -- 409 CLIENT_GATE_CAPACITY_EXCEEDED at the bound: no live gate is evicted and the
        // refused client opens nothing.
        assertThatThrownBy(() -> service.suspendClientAdmission(selectorC, REASON))
                .isInstanceOf(JobAdmissionGateConflictException.class)
                .satisfies(thrown -> assertThat(
                        ((JobAdmissionGateConflictException) thrown).kind())
                        .isEqualTo(JobAdmissionGateConflictException.Kind
                                .CLIENT_GATE_CAPACITY_EXCEEDED));
        assertThat(service.clientAdmissionGates()).containsExactly(gateA, gateB);
        assertThat(service.listJobs(null, 100)).isEqualTo(jobsBefore);

        // -- 409 TOKEN_MISMATCH for stale, blank-ish, foreign and replayed tokens: every live gate
        // survives and other clients' tokens are not disclosed.
        for (String stale : List.of("stale-token", " " + gateA.suspensionId(),
                gateA.suspensionId().toUpperCase())) {
            assertThatThrownBy(() -> service.resumeClientAdmission(stale))
                    .isInstanceOf(JobAdmissionGateConflictException.class)
                    .satisfies(thrown -> {
                        JobAdmissionGateConflictException conflict =
                                (JobAdmissionGateConflictException) thrown;
                        assertThat(conflict.kind()).isEqualTo(
                                JobAdmissionGateConflictException.Kind.TOKEN_MISMATCH);
                        assertThat(conflict.suspendedAt()).isNull();
                    });
            assertThat(service.clientAdmissionGates()).containsExactly(gateA, gateB);
        }

        // -- Token fencing across clients: releasing B never releases A and vice versa.
        assertThat(service.resumeClientAdmission(gateB.suspensionId()).suspended()).isFalse();
        assertThat(service.clientAdmissionGates()).containsExactly(gateA);
        assertThat(service.resumeClientAdmission(gateA.suspensionId()).suspended()).isFalse();
        assertThat(service.clientAdmissionGates()).isEmpty();

        // -- 409 NOT_SUSPENDED once no per-client gate is open at all.
        assertThatThrownBy(() -> service.resumeClientAdmission("any-token"))
                .isInstanceOf(JobAdmissionGateConflictException.class)
                .hasMessageContaining("not suspended")
                .satisfies(thrown -> assertThat(
                        ((JobAdmissionGateConflictException) thrown).kind())
                        .isEqualTo(JobAdmissionGateConflictException.Kind.NOT_SUSPENDED));
        assertThat(service.clientAdmissionGates()).isEmpty();
    }

    /**
     * DOD-06 (REQ-06): neither gate move writes an audit journal entry, neither touches a job row,
     * and no snapshot, refusal message or listing carries the normalized client key - the gate is
     * addressed in and out only by the selector and the opaque token.
     */
    @Test
    @DisplayName("REQ-06/DOD-06: gate moves write no journal entry, touch no job row and never disclose the client key")
    void gateMovesAreJournalSilentAndNeverDiscloseTheClientKey() throws Exception {
        crypto = new GateCryptoService();
        crypto.armGate("wedge", 1);
        AuditJournalService journal = journal();
        MutableJobClock clock = new MutableJobClock(START);
        service = newService(crypto, clock, journal, DEFAULT_GATES);

        BatchHashJobResponse running = service.submit(
                request(List.of("wedge", "tail")), CLIENT_A);
        assertThat(crypto.awaitEntered("wedge")).isTrue();
        BatchHashJobResponse snapshotBefore = service.getJob(running.jobId());
        List<BatchHashJobResponse> jobsBefore = service.listJobs(null, 100);
        List<AuditEntry> journalBefore = journal.list(500, null);
        assertThat(journalBefore).hasSize(1);
        assertThat(journalBefore.get(0).operation()).isEqualTo(OperationType.BATCH_HASH);

        JobClientAdmissionGateResponse closed = service.suspendClientAdmission(
                running.jobId(), REASON);
        List<JobClientAdmissionGateResponse> live = service.clientAdmissionGates();
        assertThat(service.listJobs(null, 100)).isEqualTo(jobsBefore);
        assertThat(service.getJob(running.jobId())).isEqualTo(snapshotBefore);
        assertThat(journal.list(500, null)).isEqualTo(journalBefore);

        // No component of the gate snapshot, and no listing line, carries the client key.
        assertThat(live).containsExactly(closed);
        for (JobClientAdmissionGateResponse gate : live) {
            assertThat(gate.toString()).doesNotContain(CLIENT_A);
            assertThat(gate.jobId()).isEqualTo(running.jobId());
            assertThat(gate.reason()).isEqualTo(REASON);
        }
        assertThat(closed.suspensionId()).doesNotContain(CLIENT_A);

        // The refused admission writes no journal entry, no job row and no idempotency mapping.
        assertThatThrownBy(() -> service.submit(request(List.of("late-a")), CLIENT_A))
                .isInstanceOf(JobAdmissionSuspendedException.class)
                .hasMessage("job admission is suspended")
                .hasMessageNotContaining(CLIENT_A);
        assertThat(journal.list(500, null)).isEqualTo(journalBefore);
        assertThat(service.listJobs(null, 100)).isEqualTo(jobsBefore);

        // The drain is untouched: the already-admitted job still dispatches and completes.
        crypto.unblock("wedge");
        assertThat(awaitStatus(running.jobId(), JobStatus.COMPLETED).results()).hasSize(2);
        assertThat(service.getJob(running.jobId()).attempt()).isEqualTo(1);

        service.resumeClientAdmission(closed.suspensionId());
        assertThat(service.clientAdmissionGates()).isEmpty();
        // The gate added no journal entry of its own: the only entries are the job's own attempts.
        assertThat(journal.list(500, null))
                .allMatch(entry -> entry.operation() == OperationType.BATCH_HASH);
    }

    // ---------------------------------------------------------------------------------------------
    // Fixtures
    // ---------------------------------------------------------------------------------------------

    private static void assertRefusedAsSuspended(JobClientAdmissionGateResponse closed,
            org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call)
                .isInstanceOf(JobAdmissionSuspendedException.class)
                .hasMessage("job admission is suspended")
                .hasMessageNotContaining(CLIENT_A)
                .satisfies(thrown -> assertThat(
                        ((JobAdmissionSuspendedException) thrown).suspendedAt())
                        .isEqualTo(closed.suspendedAt()));
    }

    /** Two workers, 10 queue slots, 3 attempts, a 30 s lease, no auto-failover, a fixed clock. */
    private BatchHashJobService newService(CryptoService cryptoService, MutableJobClock clock,
            AuditJournalService journal, int maxClientAdmissionGates) {
        return new BatchHashJobService(cryptoService, 2, 10, RETENTION_SECONDS, MAX_ATTEMPTS,
                LEASE_SECONDS, 5000, 2, 10, 0L, BatchHashJobService.DEFAULT_MAX_RETAINED_JOBS, 0,
                BatchHashJobService.DEFAULT_MAX_REDRIVES,
                BatchHashJobService.DEFAULT_MAX_RUNNING_JOBS_PER_CLIENT, maxClientAdmissionGates,
                clock, journal);
    }

    private static BatchHashRequest request(List<String> items) {
        return new BatchHashRequest("SHA-256", items, null, null);
    }

    /** Submits a one-item job for {@code client} and waits for its completion. */
    private String completedJob(String client, String item) throws InterruptedException {
        BatchHashJobResponse submitted = service.submit(request(List.of(item)), client);
        return awaitStatus(submitted.jobId(), JobStatus.COMPLETED).jobId();
    }

    /**
     * Submits a job and spends its whole attempt budget through the retry route, so the returned
     * snapshot is {@code FAILED} at {@code attempt == maxAttempts} - the exactly-redrive-eligible
     * shape.
     */
    private BatchHashJobResponse exhaustedJob(String client, String item)
            throws InterruptedException {
        crypto.wholeAttemptFault(item, MAX_ATTEMPTS);
        BatchHashJobResponse snapshot = awaitStatus(
                service.submit(request(List.of(item)), client).jobId(), JobStatus.FAILED);
        while (snapshot.attempt() < snapshot.maxAttempts()) {
            assertThat(service.retry(snapshot.jobId()).status()).isEqualTo(JobStatus.QUEUED);
            snapshot = awaitStatus(snapshot.jobId(), JobStatus.FAILED);
        }
        return snapshot;
    }

    private static AuditJournalService journal() {
        return new AuditJournalService(new ObjectMapper(), 200, 65536, 300L);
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

    /** Waits until every terminal job has returned its running slot and reserved capacity unit. */
    private void awaitNoReservations() throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
        while (System.nanoTime() < deadline) {
            if (service.runningJobsTotalForTests() == 0 && service.reservedCapacityForTests() == 0) {
                return;
            }
            Thread.sleep(10);
        }
        throw new AssertionError("running slots=" + service.runningJobsTotalForTests()
                + ", reserved capacity=" + service.reservedCapacityForTests() + ", expected 0/0");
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

        @Override
        public HashResponse hash(HashRequest request) {
            String content = request.content();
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
            private final java.util.concurrent.CountDownLatch entered =
                    new java.util.concurrent.CountDownLatch(1);
            private final java.util.concurrent.CountDownLatch released =
                    new java.util.concurrent.CountDownLatch(1);

            private Gate(int times) {
                this.remaining = new AtomicInteger(times);
            }
        }
    }
}
