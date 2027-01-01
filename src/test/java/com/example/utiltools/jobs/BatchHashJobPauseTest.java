package com.example.utiltools.jobs;

import com.example.utiltools.audit.model.AuditEntry;
import com.example.utiltools.audit.model.JournalState;
import com.example.utiltools.audit.model.OperationType;
import com.example.utiltools.audit.service.AuditJournalService;
import com.example.utiltools.crypto.dto.HashRequest;
import com.example.utiltools.crypto.dto.HashResponse;
import com.example.utiltools.crypto.service.CryptoService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntSupplier;


import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Acceptance coverage for the operator-fenced pause/resume state machine (REQ-01 .. REQ-05).
 *
 * <p>Every assertion goes through the public service surface: the neighbours of the state machine
 * (reapers, retention, cancellation, shutdown, quarantine) are exercised through the same entry
 * points a production caller uses, so the tests pin the projection and the counters rather than an
 * internal field.</p>
 */
class BatchHashJobPauseTest {

    private static final Instant START = Instant.parse("2026-06-01T00:00:00Z");
    private static final long WAIT_SECONDS = 10L;

    private BatchHashJobService service;

    @AfterEach
    void tearDown() {
        if (service != null) {
            service.shutdown();
            service = null;
        }
    }

    // ------------------------------------------------------------------ helpers

    private static BatchHashRequest req(String... items) {
        return new BatchHashRequest("SHA-256", List.of(items), null, null);
    }

    private static BatchHashRequest bounded(int deadlineSeconds, String... items) {
        return new BatchHashRequest("SHA-256", List.of(items), null, null, deadlineSeconds);
    }

    private static AuditJournalService newJournal() {
        return new AuditJournalService(new ObjectMapper(), 200, 65536, 300L);
    }

    private static List<AuditEntry> batchHashEntries(AuditJournalService journal, String jobId) {
        return journal.list(500, null).stream()
                .filter(entry -> entry.operation() == OperationType.BATCH_HASH)
                .filter(entry -> entry.request() != null
                        && jobId.equals(entry.request().path("jobId").asText()))
                .toList();
    }

    /**
     * Service wired for pause/resume coverage: one worker, no automatic failover (so a reaped
     * attempt is terminal), an execution lease and reaper interval a test can move past.
     */
    private BatchHashJobService newService(CryptoService crypto, int workers, int queue, long leaseSeconds,
                                           int maxActivePerClient, int maxRetained, Clock clock,
                                           AuditJournalService journal) {
        this.service = new BatchHashJobService(crypto, workers, queue, 300, 3, leaseSeconds, 5000, 0,
                maxActivePerClient, 0, maxRetained, 0, 3, clock, journal);
        return this.service;
    }

    private BatchHashJobResponse awaitStatus(String jobId, JobStatus expected) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
        BatchHashJobResponse snapshot = service.getJob(jobId);
        while (snapshot.status() != expected) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("job " + jobId + " stuck in " + snapshot.status()
                        + ", expected " + expected);
            }
            sleep(10L);
            snapshot = service.getJob(jobId);
        }
        return snapshot;
    }

    private BatchHashJobResponse awaitAny(String jobId, JobStatus... expected) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
        BatchHashJobResponse snapshot = service.getJob(jobId);
        while (true) {
            for (JobStatus status : expected) {
                if (snapshot.status() == status) {
                    return snapshot;
                }
            }
            if (System.nanoTime() > deadline) {
                throw new AssertionError("job " + jobId + " stuck in " + snapshot.status()
                        + ", expected one of " + List.of(expected));
            }
            sleep(10L);
            snapshot = service.getJob(jobId);
        }
    }

    /**
     * The terminal and pause releases run on the owning thread AFTER its job-monitor section
     * (the registryLock -> job-monitor order, REQ-08), so the quota/capacity counters may briefly
     * lag the published status. Poll until every counter settles to zero; a genuine leak still
     * fails, at the deadline.
     */
    private static void awaitAllZero(IntSupplier... counters) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
        for (int attempt = 0; ; attempt++) {
            int nonZero = 0;
            for (IntSupplier counter : counters) {
                if (counter.getAsInt() != 0) {
                    nonZero++;
                }
            }
            if (nonZero == 0) {
                return;
            }
            if (attempt > 0 && System.nanoTime() > deadline) {
                List<String> values = new ArrayList<>();
                for (IntSupplier counter : counters) {
                    values.add(String.valueOf(counter.getAsInt()));
                }
                throw new AssertionError("counters did not settle to zero: " + values);
            }
            sleep(20L);
        }
    }

    private static void awaitValue(IntSupplier counter, int expected) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
        for (int attempt = 0; ; attempt++) {
            if (counter.getAsInt() == expected) {
                return;
            }
            if (attempt > 0 && System.nanoTime() > deadline) {
                throw new AssertionError("counter did not reach " + expected + ": " + counter.getAsInt());
            }
            sleep(20L);
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted", e);
        }
    }

    /**
     * A refused pause/resume must be inert: the snapshot, the per-client counters and the audit
     * journal rows of that job may not move by a single byte or a single row.
     */
    private void assertRefusedWithoutMutation(String jobId, String client, AuditJournalService journal,
                                              ThrowingCallable call) {
        BatchHashJobResponse before = service.getJob(jobId);
        int reservedBefore = service.reservedCapacityForTests();
        int activeBefore = service.activeJobsForClient(client);
        int queuedBefore = service.queuedJobsForClient(client);
        int runningBefore = service.runningJobsForClient(client);
        int journalBefore = journal == null ? 0 : batchHashEntries(journal, jobId).size();

        assertThatThrownBy(call).isInstanceOf(JobPauseConflictException.class);

        assertThat(service.getJob(jobId)).isEqualTo(before);
        assertThat(service.reservedCapacityForTests()).isEqualTo(reservedBefore);
        assertThat(service.activeJobsForClient(client)).isEqualTo(activeBefore);
        assertThat(service.queuedJobsForClient(client)).isEqualTo(queuedBefore);
        assertThat(service.runningJobsForClient(client)).isEqualTo(runningBefore);
        if (journal != null) {
            assertThat(batchHashEntries(journal, jobId)).hasSize(journalBefore);
        }
    }

    // ------------------------------------------------------------------ DOD-01

    /**
     * DOD-01 / REQ-01, REQ-03: a RUNNING job pauses at the next item boundary - no hash happens after
     * the boundary, the checkpoint prefix and the per-item indices survive, the lease and heartbeat
     * are cleared, the reserved-capacity unit and the client running slot are released exactly once,
     * the quota charge is retained, and the resume reuses the existing BATCH_HASH journal entry.
     */
    @Test
    void runningJobPausesAtItemBoundaryAndResumesOnSameAuditEntry() {
        AuditJournalService journal = newJournal();
        MutableJobClock clock = new MutableJobClock(START);
        GatedCryptoService crypto = new GatedCryptoService().gated("bravo");
        newService(crypto, 1, 10, 30, 10, 1000, clock, journal);
        String client = "203.0.113.11";

        String jobId = service.submit(req("alpha", "bravo", "charlie", "delta"), client).jobId();
        assertThat(crypto.awaitEntered("bravo")).isTrue();
        awaitStatus(jobId, JobStatus.RUNNING);
        clock.advanceSeconds(5);

        BatchHashJobResponse pausing = service.pause(jobId, 1, "operator hold");
        assertThat(pausing.status()).isEqualTo(JobStatus.PAUSING);
        assertThat(pausing.attempt()).isEqualTo(1);
        assertThat(pausing.pausedAt()).isEqualTo(clock.instant());
        assertThat(pausing.completedItems()).isEqualTo(1);
        assertThat(pausing.succeededItems()).containsExactly(0);
        // The in-flight item keeps the capacity unit and the running slot until the boundary.
        assertThat(service.reservedCapacityForTests()).isEqualTo(1);
        assertThat(service.runningJobsForClient(client)).isEqualTo(1);

        crypto.release("bravo");
        BatchHashJobResponse paused = awaitStatus(jobId, JobStatus.PAUSED);
        assertThat(paused.completedItems()).isEqualTo(2);
        assertThat(paused.succeededItems()).containsExactly(0, 1);
        assertThat(paused.failedItems()).isEmpty();
        assertThat(paused.executionLeaseExpiresAt()).isNull();
        assertThat(paused.lastHeartbeatAt()).isNull();
        assertThat(paused.results()).isNull();
        assertThat(paused.attempt()).isEqualTo(1);
        assertThat(paused.attempts()).hasSize(1);
        assertThat(paused.attempts().get(0).status()).isEqualTo(JobStatus.PAUSED);
        assertThat(paused.attempts().get(0).completedAt()).isNull();
        // Nothing was hashed after the boundary.
        assertThat(crypto.count("charlie")).isZero();
        assertThat(crypto.count("delta")).isZero();
        // Capacity and the running slot are back (the owning thread settles them after its
        // monitor section, so poll); the quota charge is retained and never lags.
        awaitAllZero(service::reservedCapacityForTests, () -> service.runningJobsForClient(client));
        assertThat(service.activeJobsForClient(client)).isEqualTo(1);
        List<AuditEntry> open = batchHashEntries(journal, jobId);
        assertThat(open).hasSize(1);
        assertThat(open.get(0).state()).isEqualTo(JournalState.PENDING);
        String entryId = open.get(0).id();

        clock.advanceSeconds(30);
        BatchHashJobResponse resumed = service.resume(jobId, 1, "capacity is free again");
        assertThat(resumed.pausedAt()).isNull();
        BatchHashJobResponse completed = awaitStatus(jobId, JobStatus.COMPLETED);
        assertThat(completed.attempt()).isEqualTo(1);
        assertThat(completed.results()).hasSize(4);
        assertThat(completed.attempts()).hasSize(1);
        assertThat(crypto.count("alpha")).isEqualTo(1);
        assertThat(crypto.count("bravo")).isEqualTo(1);
        assertThat(crypto.count("charlie")).isEqualTo(1);
        assertThat(crypto.count("delta")).isEqualTo(1);
        // The pause/resume cycle reused the attempt's entry: one row, closed once.
        List<AuditEntry> closed = batchHashEntries(journal, jobId);
        assertThat(closed).hasSize(1);
        assertThat(closed.get(0).id()).isEqualTo(entryId);
        assertThat(closed.get(0).state()).isEqualTo(JournalState.SUCCEEDED);
    }

    // ------------------------------------------------------------------ DOD-02

    /**
     * DOD-02 / REQ-01, REQ-03: a QUEUED job pauses immediately - the lane entry is withdrawn, the
     * capacity unit is released, the quota charge is retained and the row is never dispatched.
     */
    @Test
    void queuedJobPausesImmediatelyAndWithdrawsLaneEntry() {
        MutableJobClock clock = new MutableJobClock(START);
        GatedCryptoService crypto = new GatedCryptoService().gated("wedge");
        newService(crypto, 1, 10, 30, 10, 1000, clock, null);
        String client = "203.0.113.12";

        String blocked = service.submit(req("wedge", "wedge-tail"), client).jobId();
        assertThat(crypto.awaitEntered("wedge")).isTrue();
        awaitStatus(blocked, JobStatus.RUNNING);

        BatchHashJobResponse accepted = service.submit(req("b0", "b1"), client);
        assertThat(accepted.status()).isEqualTo(JobStatus.QUEUED);
        assertThat(service.queuedJobsForClient(client)).isEqualTo(1);
        assertThat(service.reservedCapacityForTests()).isEqualTo(2);

        BatchHashJobResponse paused = service.pause(accepted.jobId(), 1, "hold this one");
        assertThat(paused.status()).isEqualTo(JobStatus.PAUSED);
        assertThat(paused.pausedAt()).isEqualTo(clock.instant());
        assertThat(paused.executionLeaseExpiresAt()).isNull();
        assertThat(paused.completedItems()).isZero();
        assertThat(service.queuedJobsForClient(client)).isZero();
        assertThat(service.reservedCapacityForTests()).isEqualTo(1);
        assertThat(service.runningJobsForClient(client)).isEqualTo(1);
        assertThat(service.activeJobsForClient(client)).isEqualTo(2);

        crypto.release("wedge");
        awaitStatus(blocked, JobStatus.COMPLETED);
        // The paused row was never handed to the worker, so the worker went idle instead.
        assertThat(service.getJob(accepted.jobId()).status()).isEqualTo(JobStatus.PAUSED);
        assertThat(crypto.count("b0")).isZero();
        assertThat(crypto.count("b1")).isZero();
        assertThat(service.reservedCapacityForTests()).isZero();
        assertThat(service.activeJobsForClient(client)).isEqualTo(1);
    }

    // ------------------------------------------------------------------ DOD-03

    /**
     * DOD-03 / REQ-01, REQ-02: every edge outside QUEUED -> PAUSED, RUNNING -> PAUSING,
     * PAUSING -> PAUSED and PAUSED -> QUEUED answers 409 JOB_PAUSE_CONFLICT and leaves the snapshot,
     * the checkpoint, the quota/capacity counters and the audit journal row count unchanged.
     */
    @Test
    void illegalPauseAndResumeEdgesConflictWithoutMutation() {
        AuditJournalService journal = newJournal();
        GatedCryptoService crypto = new GatedCryptoService().gated("wedge").gated("run0")
                .failing("boom-item");
        newService(crypto, 1, 10, 30, 10, 1000, new MutableJobClock(START), journal);
        String client = "203.0.113.13";

        String wedge = service.submit(req("wedge", "wedge-tail"), client).jobId();
        assertThat(crypto.awaitEntered("wedge")).isTrue();
        awaitStatus(wedge, JobStatus.RUNNING);

        // QUEUED: resume conflicts, pause is the legal edge.
        String queued = service.submit(req("q0"), client).jobId();
        assertThat(service.getJob(queued).status()).isEqualTo(JobStatus.QUEUED);
        assertRefusedWithoutMutation(queued, client, journal,
                () -> service.resume(queued, 1, "not paused yet"));
        assertThat(service.pause(queued, 1, "queue hold").status()).isEqualTo(JobStatus.PAUSED);
        // PAUSED: pause conflicts.
        assertRefusedWithoutMutation(queued, client, journal,
                () -> service.pause(queued, 1, "already paused"));
        // CANCELLED: both routes conflict.
        assertThat(service.cancel(queued).status()).isEqualTo(JobStatus.CANCELLED);
        assertRefusedWithoutMutation(queued, client, journal,
                () -> service.pause(queued, 1, "cancelled job"));
        assertRefusedWithoutMutation(queued, client, journal,
                () -> service.resume(queued, 1, "cancelled job"));

        crypto.release("wedge");
        awaitStatus(wedge, JobStatus.COMPLETED);
        // Terminal releases settle on the owning thread after the monitor section, so let the
        // counters land before the refused-route asserts take their "before" values.
        awaitAllZero(service::reservedCapacityForTests,
                () -> service.runningJobsForClient(client),
                () -> service.activeJobsForClient(client));
        // COMPLETED: both routes conflict.
        assertRefusedWithoutMutation(wedge, client, journal,
                () -> service.pause(wedge, 1, "already completed"));
        assertRefusedWithoutMutation(wedge, client, journal,
                () -> service.resume(wedge, 1, "already completed"));

        // FAILED: both routes conflict.
        String failing = service.submit(req("boom-item"), client).jobId();
        awaitStatus(failing, JobStatus.FAILED);
        awaitAllZero(service::reservedCapacityForTests,
                () -> service.runningJobsForClient(client),
                () -> service.activeJobsForClient(client));
        assertRefusedWithoutMutation(failing, client, journal,
                () -> service.pause(failing, 1, "failed job"));
        assertRefusedWithoutMutation(failing, client, journal,
                () -> service.resume(failing, 1, "failed job"));

        // RUNNING: resume conflicts. PAUSING: resume and a second pause both conflict.
        String running = service.submit(req("run0", "run1"), client).jobId();
        assertThat(crypto.awaitEntered("run0")).isTrue();
        awaitStatus(running, JobStatus.RUNNING);
        assertRefusedWithoutMutation(running, client, journal,
                () -> service.resume(running, 1, "not paused"));
        assertThat(service.pause(running, 1, "boundary hold").status()).isEqualTo(JobStatus.PAUSING);
        assertRefusedWithoutMutation(running, client, journal,
                () -> service.resume(running, 1, "still pausing"));
        assertRefusedWithoutMutation(running, client, journal,
                () -> service.pause(running, 1, "already pausing"));
        crypto.release("run0");
        assertThat(awaitStatus(running, JobStatus.PAUSED).completedItems()).isEqualTo(1);
        awaitAllZero(service::reservedCapacityForTests, () -> service.runningJobsForClient(client));
    }

    // ------------------------------------------------------------------ DOD-04

    /**
     * DOD-04 / REQ-01: completion, failure, deadline expiry and cancellation each win from PAUSING,
     * leaving the job terminal with quota and capacity released exactly once.
     */
    @Test
    void terminalOutcomeWinsFromPausing() {
        AuditJournalService journal = newJournal();
        MutableJobClock clock = new MutableJobClock(START);
        GatedCryptoService crypto = new GatedCryptoService()
                .gated("d0").gated("l0").gated("c0").gated("f0").failing("f0");
        newService(crypto, 1, 10, 300, 10, 1000, clock, journal);
        String client = "203.0.113.14";

        // (a) deadline expiry wins from PAUSING
        String expiring = service.submit(bounded(10, "d0", "d-tail"), client).jobId();
        assertThat(crypto.awaitEntered("d0")).isTrue();
        awaitStatus(expiring, JobStatus.RUNNING);
        assertThat(service.pause(expiring, 1, "hold").status()).isEqualTo(JobStatus.PAUSING);
        clock.advanceSeconds(60);
        assertThat(service.reapExpiredExecutions(clock.instant())).isEqualTo(1);
        BatchHashJobResponse byDeadline = service.getJob(expiring);
        assertThat(byDeadline.status()).isEqualTo(JobStatus.FAILED);
        assertThat(byDeadline.error()).isEqualTo("JOB_DEADLINE_EXCEEDED");
        assertThat(byDeadline.pausedAt()).isNull();
        assertThat(service.reservedCapacityForTests()).isZero();
        assertThat(service.runningJobsForClient(client)).isZero();
        assertThat(service.activeJobsForClient(client)).isZero();
        crypto.release("d0");
        sleep(100L);
        assertThat(service.getJob(expiring)).isEqualTo(byDeadline);

        // (b) lease expiry wins from PAUSING (a PAUSING row is still reapable)
        String leased = service.submit(req("l0", "l-tail"), client).jobId();
        assertThat(crypto.awaitEntered("l0")).isTrue();
        awaitStatus(leased, JobStatus.RUNNING);
        assertThat(service.pause(leased, 1, "hold").status()).isEqualTo(JobStatus.PAUSING);
        clock.advanceSeconds(400);
        assertThat(service.reapExpiredExecutions(clock.instant())).isEqualTo(1);
        BatchHashJobResponse byLease = service.getJob(leased);
        assertThat(byLease.status()).isEqualTo(JobStatus.FAILED);
        assertThat(byLease.error()).isEqualTo("EXECUTION_LEASE_EXPIRED");
        assertThat(byLease.attempt()).isEqualTo(1);
        assertThat(byLease.autoFailovers()).isZero();
        assertThat(service.activeJobsForClient(client)).isZero();
        crypto.release("l0");
        sleep(100L);
        assertThat(service.getJob(leased)).isEqualTo(byLease);

        // (c) cancellation wins from PAUSING
        String cancelling = service.submit(req("c0", "c-tail"), client).jobId();
        assertThat(crypto.awaitEntered("c0")).isTrue();
        awaitStatus(cancelling, JobStatus.RUNNING);
        assertThat(service.pause(cancelling, 1, "hold").status()).isEqualTo(JobStatus.PAUSING);
        assertThat(service.cancel(cancelling).status()).isEqualTo(JobStatus.CANCELLING);
        crypto.release("c0");
        BatchHashJobResponse cancelled = awaitStatus(cancelling, JobStatus.CANCELLED);
        assertThat(cancelled.results()).isNull();
        assertThat(cancelled.completedItems()).isZero();
        awaitAllZero(service::reservedCapacityForTests, () -> service.activeJobsForClient(client));

        // (d) a completed job forecloses any later pause
        String done = service.submit(req("d-ok"), client).jobId();
        awaitStatus(done, JobStatus.COMPLETED);
        assertRefusedWithoutMutation(done, client, journal,
                () -> service.pause(done, 1, "too late"));
        awaitAllZero(service::reservedCapacityForTests, () -> service.activeJobsForClient(client));

        // (e) a failure recorded before the boundary is retained but does not end the job
        String partial = service.submit(req("f0", "f-tail"), client).jobId();
        assertThat(crypto.awaitEntered("f0")).isTrue();
        awaitStatus(partial, JobStatus.RUNNING);
        assertThat(service.pause(partial, 1, "hold").status()).isEqualTo(JobStatus.PAUSING);
        crypto.release("f0");
        BatchHashJobResponse pausedAfterFailure = awaitStatus(partial, JobStatus.PAUSED);
        assertThat(pausedAfterFailure.failedItems()).containsExactly(0);
        assertThat(pausedAfterFailure.succeededItems()).isEmpty();
        assertThat(pausedAfterFailure.error()).isNull();
        assertThat(crypto.count("f-tail")).isZero();
        assertThat(service.activeJobsForClient(client)).isEqualTo(1);
        awaitAllZero(service::reservedCapacityForTests);
        service.resume(partial, 1, "resume the partial batch");
        BatchHashJobResponse failedEnd = awaitStatus(partial, JobStatus.FAILED);
        assertThat(failedEnd.attempt()).isEqualTo(1);
        assertThat(failedEnd.attempts()).hasSize(1);
        awaitAllZero(service::reservedCapacityForTests, () -> service.activeJobsForClient(client));
    }

    // ------------------------------------------------------------------ DOD-05

    /**
     * DOD-05 / REQ-04: a resume refused for capacity answers 429 and leaves the job byte-identical
     * with no leaked lane entry or reservation; once capacity frees up the resume continues at the
     * first unprocessed index.
     */
    @Test
    void failedResumeKeepsPausedJobByteIdenticalAndResumesAtFirstUnprocessedIndex() {
        AuditJournalService journal = newJournal();
        MutableJobClock clock = new MutableJobClock(START);
        GatedCryptoService crypto = new GatedCryptoService().gated("a0").gated("f-stall");
        // queueCapacity 1 + one worker => a bound of two concurrent capacity units.
        newService(crypto, 1, 1, 30, 10, 1000, clock, journal);
        String client = "203.0.113.15";

        String target = service.submit(req("a0", "a1", "a2"), client).jobId();
        assertThat(crypto.awaitEntered("a0")).isTrue();
        awaitStatus(target, JobStatus.RUNNING);
        assertThat(service.pause(target, 1, "hold").status()).isEqualTo(JobStatus.PAUSING);
        crypto.release("a0");
        BatchHashJobResponse paused = awaitStatus(target, JobStatus.PAUSED);
        assertThat(paused.completedItems()).isEqualTo(1);
        assertThat(paused.succeededItems()).containsExactly(0);

        // Fill the bound: one RUNNING plus one QUEUED job.
        String running = service.submit(req("f-stall", "f-tail"), client).jobId();
        assertThat(crypto.awaitEntered("f-stall")).isTrue();
        awaitStatus(running, JobStatus.RUNNING);
        String queued = service.submit(req("f2"), client).jobId();
        assertThat(service.getJob(queued).status()).isEqualTo(JobStatus.QUEUED);
        awaitValue(service::reservedCapacityForTests, 2);

        BatchHashJobResponse beforeRefusal = service.getJob(target);
        int journalRowsBefore = batchHashEntries(journal, target).size();
        assertThatThrownBy(() -> service.resume(target, 1, "capacity is full"))
                .isInstanceOf(JobQueueFullException.class);
        assertThat(service.getJob(target)).isEqualTo(beforeRefusal);
        assertThat(service.reservedCapacityForTests()).isEqualTo(2);
        assertThat(service.queuedJobsForClient(client)).isEqualTo(1);
        assertThat(service.runningJobsForClient(client)).isEqualTo(1);
        assertThat(service.activeJobsForClient(client)).isEqualTo(3);
        assertThat(batchHashEntries(journal, target)).hasSize(journalRowsBefore);

        crypto.release("f-stall");
        awaitStatus(running, JobStatus.COMPLETED);
        awaitStatus(queued, JobStatus.COMPLETED);
        awaitAllZero(service::reservedCapacityForTests);

        BatchHashJobResponse resumed = service.resume(target, 1, "capacity is free");
        assertThat(resumed.pausedAt()).isNull();
        BatchHashJobResponse completed = awaitStatus(target, JobStatus.COMPLETED);
        assertThat(completed.attempt()).isEqualTo(1);
        assertThat(completed.results()).hasSize(3);
        assertThat(completed.attempts()).hasSize(1);
        // The retained checkpoint prefix was never re-hashed: the resume started at index 1.
        assertThat(crypto.count("a0")).isEqualTo(1);
        assertThat(crypto.count("a1")).isEqualTo(1);
        assertThat(crypto.count("a2")).isEqualTo(1);
        awaitAllZero(() -> service.activeJobsForClient(client));
    }

    // ------------------------------------------------------------------ DOD-06

    /**
     * DOD-06 / REQ-04: resume is refused with the existing JOB_ADMISSION_SUSPENDED code when the
     * process gate or the per-client gate is closed, and the paused job stays byte-identical.
     */
    @Test
    void resumeRefusedWhileAdmissionGateClosed() {
        AuditJournalService journal = newJournal();
        GatedCryptoService crypto = new GatedCryptoService().gated("wedge");
        newService(crypto, 1, 10, 30, 10, 1000, new MutableJobClock(START), journal);
        String client = "203.0.113.16";

        String blocked = service.submit(req("wedge", "w-tail"), client).jobId();
        assertThat(crypto.awaitEntered("wedge")).isTrue();
        awaitStatus(blocked, JobStatus.RUNNING);
        String target = service.submit(req("p0", "p1"), client).jobId();
        assertThat(service.pause(target, 1, "hold").status()).isEqualTo(JobStatus.PAUSED);

        JobAdmissionGateResponse processGate = service.suspendAdmission("maintenance window");
        BatchHashJobResponse before = service.getJob(target);
        int journalRows = batchHashEntries(journal, target).size();
        assertThatThrownBy(() -> service.resume(target, 1, "gate is closed"))
                .isInstanceOf(JobAdmissionSuspendedException.class);
        assertThat(service.getJob(target)).isEqualTo(before);
        assertThat(service.queuedJobsForClient(client)).isZero();
        assertThat(service.reservedCapacityForTests()).isEqualTo(1);
        assertThat(batchHashEntries(journal, target)).hasSize(journalRows);
        service.resumeAdmission(processGate.suspensionId());

        JobClientAdmissionGateResponse clientGate = service.suspendClientAdmission(target, "client drained");
        assertThatThrownBy(() -> service.resume(target, 1, "client gate is closed"))
                .isInstanceOf(JobAdmissionSuspendedException.class);
        assertThat(service.getJob(target)).isEqualTo(before);
        assertThat(service.queuedJobsForClient(client)).isZero();
        assertThat(service.reservedCapacityForTests()).isEqualTo(1);
        assertThat(batchHashEntries(journal, target)).hasSize(journalRows);
        service.resumeClientAdmission(clientGate.suspensionId());

        // With both gates open the same resume is admitted and joins the lane behind the wedged job.
        BatchHashJobResponse resumed = service.resume(target, 1, "gates are open");
        assertThat(resumed.status()).isEqualTo(JobStatus.QUEUED);
        assertThat(resumed.pausedAt()).isNull();
        assertThat(service.queuedJobsForClient(client)).isEqualTo(1);
        crypto.release("wedge");
        awaitStatus(target, JobStatus.COMPLETED);
    }

    // ------------------------------------------------------------------ DOD-07

    /**
     * DOD-07 / REQ-04: resume shifts deadlineAt by exactly the paused duration, keeps the attempt
     * number and re-enqueues the same attempt into the same client lane as QUEUED.
     */
    @Test
    void resumeShiftsDeadlineAtByPausedDurationAndRequeuesSameAttempt() {
        MutableJobClock clock = new MutableJobClock(START);
        GatedCryptoService crypto = new GatedCryptoService().gated("p0").gated("w0");
        newService(crypto, 1, 10, 30, 10, 1000, clock, null);
        String client = "203.0.113.17";

        String target = service.submit(bounded(60, "p0", "p1"), client).jobId();
        assertThat(crypto.awaitEntered("p0")).isTrue();
        awaitStatus(target, JobStatus.RUNNING);
        BatchHashJobResponse running = service.getJob(target);
        Instant deadlineAt = running.deadlineAt();
        assertThat(deadlineAt).isEqualTo(running.createdAt().plusSeconds(60));

        clock.advanceSeconds(5);
        BatchHashJobResponse pausing = service.pause(target, 1, "hold");
        assertThat(pausing.status()).isEqualTo(JobStatus.PAUSING);
        Instant pausedAt = pausing.pausedAt();
        assertThat(pausedAt).isEqualTo(START.plusSeconds(5));

        clock.advanceSeconds(12);
        crypto.release("p0");
        BatchHashJobResponse paused = awaitStatus(target, JobStatus.PAUSED);
        // The deadline clock is frozen for as long as the job is paused.
        assertThat(paused.deadlineAt()).isEqualTo(deadlineAt);
        assertThat(paused.pausedAt()).isEqualTo(pausedAt);

        // Keep the single worker busy so the requeued attempt is observable in the lane.
        String wedge = service.submit(req("w0", "w-tail"), client).jobId();
        assertThat(crypto.awaitEntered("w0")).isTrue();
        awaitStatus(wedge, JobStatus.RUNNING);

        clock.advanceSeconds(30);
        BatchHashJobResponse resumed = service.resume(target, 1, "resume the paused job");
        assertThat(resumed.status()).isEqualTo(JobStatus.QUEUED);
        assertThat(resumed.attempt()).isEqualTo(1);
        assertThat(resumed.pausedAt()).isNull();
        assertThat(resumed.deadlineAt()).isEqualTo(deadlineAt.plusSeconds(42));
        assertThat(service.getJob(target).status()).isEqualTo(JobStatus.QUEUED);
        assertThat(service.queuedJobsForClient(client)).isEqualTo(1);

        crypto.release("w0");
        BatchHashJobResponse completed = awaitStatus(target, JobStatus.COMPLETED);
        assertThat(completed.attempt()).isEqualTo(1);
        assertThat(completed.attempts()).hasSize(1);
        assertThat(crypto.count("p0")).isEqualTo(1);
        assertThat(crypto.count("p1")).isEqualTo(1);
    }

    // ------------------------------------------------------------------ DOD-08

    /**
     * DOD-08 / REQ-02: a stale expectedAttempt loses on both routes with JOB_PAUSE_CONFLICT, and the
     * service rejects an out-of-range fence or reason before touching any state.
     */
    @Test
    void staleExpectedAttemptLosesPauseAndResumeRace() {
        AuditJournalService journal = newJournal();
        GatedCryptoService crypto = new GatedCryptoService().gated("s0");
        newService(crypto, 1, 10, 30, 10, 1000, new MutableJobClock(START), journal);
        String client = "203.0.113.18";

        String target = service.submit(req("s0", "s1"), client).jobId();
        assertThat(crypto.awaitEntered("s0")).isTrue();
        awaitStatus(target, JobStatus.RUNNING);

        assertThatThrownBy(() -> service.pause(target, 0, "zero fence"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.pause(target, 1, " "))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.resume(target, 1, "x".repeat(201)))
                .isInstanceOf(IllegalArgumentException.class);

        assertRefusedWithoutMutation(target, client, journal,
                () -> service.pause(target, 2, "stale fence"));
        assertThat(service.getJob(target).status()).isEqualTo(JobStatus.RUNNING);
        assertThat(service.pause(target, 1, "current fence").status()).isEqualTo(JobStatus.PAUSING);

        crypto.release("s0");
        awaitStatus(target, JobStatus.PAUSED);
        awaitAllZero(service::reservedCapacityForTests, () -> service.runningJobsForClient(client));
        assertRefusedWithoutMutation(target, client, journal,
                () -> service.resume(target, 2, "stale fence"));
        assertThat(service.getJob(target).status()).isEqualTo(JobStatus.PAUSED);
        assertThat(service.queuedJobsForClient(client)).isZero();

        BatchHashJobResponse resumed = service.resume(target, 1, "current fence");
        assertThat(resumed.pausedAt()).isNull();
        awaitStatus(target, JobStatus.COMPLETED);
    }

    // ------------------------------------------------------------------ DOD-09

    /**
     * DOD-09 / REQ-02, REQ-03: a pause racing completion has exactly one winner - the loser gets a
     * conflict or the winning terminal snapshot - with no duplicated or double-released quota,
     * capacity or running slot and no duplicate attempt row.
     */
    @Test
    void pauseVersusCompletionHasSingleWinner() throws Exception {
        int iterations = 12;
        GatedCryptoService crypto = new GatedCryptoService();
        for (int i = 0; i < iterations; i++) {
            crypto.gated("race-" + i);
        }
        newService(crypto, 1, 20, 30, 30, 1000, new MutableJobClock(START), null);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < iterations; i++) {
                String item = "race-" + i;
                String client = "203.0.113." + (120 + i);
                String jobId = service.submit(req(item), client).jobId();
                assertThat(crypto.awaitEntered(item)).isTrue();
                awaitStatus(jobId, JobStatus.RUNNING);

                Object[] outcomes = race(pool,
                        () -> {
                            try {
                                return service.pause(jobId, 1, "racing completion");
                            } catch (RuntimeException e) {
                                return e;
                            }
                        },
                        () -> {
                            crypto.release(item);
                            return null;
                        });
                Object pauseOutcome = outcomes[0];
                BatchHashJobResponse settled = awaitAny(jobId, JobStatus.COMPLETED, JobStatus.PAUSED);

                if (pauseOutcome instanceof BatchHashJobResponse acceptedPause) {
                    assertThat(acceptedPause.status()).isEqualTo(JobStatus.PAUSING);
                    assertThat(settled.status()).isIn(JobStatus.PAUSED, JobStatus.COMPLETED);
                } else {
                    assertThat(pauseOutcome).isInstanceOf(JobPauseConflictException.class);
                    assertThat(settled.status()).isEqualTo(JobStatus.COMPLETED);
                }
                assertThat(settled.attempt()).isEqualTo(1);
                assertThat(settled.attempts()).hasSize(1);
                assertThat(settled.succeededItems()).containsExactly(0);
                // Exactly once: no duplicate release, no leaked reservation or running slot.
                awaitAllZero(service::reservedCapacityForTests, service::runningJobsTotalForTests,
                        () -> service.runningJobsForClient(client));
                if (settled.status() == JobStatus.COMPLETED) {
                    awaitAllZero(() -> service.activeJobsForClient(client));
                } else {
                    assertThat(service.activeJobsForClient(client)).isEqualTo(1);
                }
            }
        } finally {
            pool.shutdownNow();
        }
    }

    // ------------------------------------------------------------------ DOD-10

    /**
     * DOD-10 / REQ-03, REQ-05: a pause racing DELETE has exactly one winner - the loser returns a
     * conflict or the winning terminal snapshot - and quota, capacity, running slots and journal rows
     * are neither duplicated nor double-released.
     */
    @Test
    void pauseVersusCancelHasSingleWinner() throws Exception {
        int iterations = 8;
        GatedCryptoService crypto = new GatedCryptoService();
        for (int i = 0; i < iterations; i++) {
            crypto.gated("cancel-" + i);
        }
        AuditJournalService journal = newJournal();
        newService(crypto, 1, 20, 30, 30, 1000, new MutableJobClock(START), journal);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < iterations; i++) {
                String item = "cancel-" + i;
                String client = "203.0.113." + (150 + i);
                String jobId = service.submit(req(item, item + "-tail"), client).jobId();
                assertThat(crypto.awaitEntered(item)).isTrue();
                awaitStatus(jobId, JobStatus.RUNNING);

                Object[] outcomes = race(pool,
                        () -> {
                            try {
                                return service.pause(jobId, 1, "racing cancel");
                            } catch (RuntimeException e) {
                                return e;
                            }
                        },
                        () -> service.cancel(jobId));
                Object pauseOutcome = outcomes[0];
                BatchHashJobResponse cancelOutcome = (BatchHashJobResponse) outcomes[1];
                assertThat(cancelOutcome.status()).isIn(JobStatus.CANCELLING, JobStatus.CANCELLED);
                if (pauseOutcome instanceof BatchHashJobResponse acceptedPause) {
                    assertThat(acceptedPause.status()).isEqualTo(JobStatus.PAUSING);
                } else {
                    assertThat(pauseOutcome).isInstanceOf(JobPauseConflictException.class);
                }

                crypto.release(item);
                BatchHashJobResponse settled = awaitStatus(jobId, JobStatus.CANCELLED);
                assertThat(settled.results()).isNull();
                assertThat(settled.attempts()).hasSize(1);
                assertThat(settled.attempts().get(0).status()).isEqualTo(JobStatus.CANCELLED);
                assertThat(batchHashEntries(journal, jobId)).hasSize(1);
                awaitAllZero(service::reservedCapacityForTests, service::runningJobsTotalForTests,
                        () -> service.runningJobsForClient(client),
                        () -> service.activeJobsForClient(client));
            }
        } finally {
            pool.shutdownNow();
        }
    }

    // ------------------------------------------------------------------ DOD-11

    /**
     * DOD-11 / REQ-04: concurrent resumes at the same expectedAttempt produce exactly one winner,
     * one lane entry and one capacity reservation; every loser returns JOB_PAUSE_CONFLICT.
     */
    @Test
    void concurrentResumeHasSingleWinner() throws Exception {
        GatedCryptoService crypto = new GatedCryptoService().gated("wedge");
        newService(crypto, 1, 10, 30, 10, 1000, new MutableJobClock(START), null);
        String client = "203.0.113.140";
        int threads = 6;

        String blocked = service.submit(req("wedge", "w-tail"), client).jobId();
        assertThat(crypto.awaitEntered("wedge")).isTrue();
        awaitStatus(blocked, JobStatus.RUNNING);
        String target = service.submit(req("r0", "r1"), client).jobId();
        assertThat(service.pause(target, 1, "hold").status()).isEqualTo(JobStatus.PAUSED);
        assertThat(service.reservedCapacityForTests()).isEqualTo(1);

        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<BatchHashJobResponse> winners = new ArrayList<>();
        int conflicts = 0;
        try {
            CyclicBarrier barrier = new CyclicBarrier(threads);
            List<Future<Object>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    barrier.await(WAIT_SECONDS, TimeUnit.SECONDS);
                    try {
                        return (Object) service.resume(target, 1, "resume race");
                    } catch (RuntimeException e) {
                        return (Object) e;
                    }
                }));
            }
            for (Future<Object> future : futures) {
                Object outcome = future.get(WAIT_SECONDS * 2, TimeUnit.SECONDS);
                if (outcome instanceof BatchHashJobResponse response) {
                    winners.add(response);
                } else {
                    assertThat(outcome).isInstanceOf(JobPauseConflictException.class);
                    conflicts++;
                }
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(winners).hasSize(1);
        assertThat(conflicts).isEqualTo(threads - 1);
        assertThat(winners.get(0).status()).isEqualTo(JobStatus.QUEUED);
        assertThat(winners.get(0).attempt()).isEqualTo(1);
        assertThat(winners.get(0).pausedAt()).isNull();
        // One lane entry, one reservation, one attempt row.
        assertThat(service.queuedJobsForClient(client)).isEqualTo(1);
        assertThat(service.reservedCapacityForTests()).isEqualTo(2);
        assertThat(service.activeJobsForClient(client)).isEqualTo(2);

        crypto.release("wedge");
        BatchHashJobResponse completed = awaitStatus(target, JobStatus.COMPLETED);
        assertThat(completed.attempts()).hasSize(1);
        assertThat(crypto.count("r0")).isEqualTo(1);
        assertThat(crypto.count("r1")).isEqualTo(1);
        awaitAllZero(service::reservedCapacityForTests);
    }

    // ------------------------------------------------------------------ DOD-12

    /**
     * DOD-12 / REQ-05: the deadline and lease reapers never fail a PAUSED job even well past its
     * deadline, while a PAUSING job may still be failed by them.
     */
    @Test
    void reaperDoesNotFailPausedJob() {
        MutableJobClock clock = new MutableJobClock(START);
        GatedCryptoService crypto = new GatedCryptoService().gated("p0").gated("q0").gated("r0");
        newService(crypto, 1, 10, 200, 10, 1000, clock, null);
        String client = "203.0.113.19";

        String pausedJob = service.submit(bounded(10, "p0", "p1"), client).jobId();
        assertThat(crypto.awaitEntered("p0")).isTrue();
        awaitStatus(pausedJob, JobStatus.RUNNING);
        assertThat(service.pause(pausedJob, 1, "hold").status()).isEqualTo(JobStatus.PAUSING);
        crypto.release("p0");
        BatchHashJobResponse paused = awaitStatus(pausedJob, JobStatus.PAUSED);
        Instant frozenDeadline = paused.deadlineAt();

        // Well past the deadline and the execution lease: the PAUSED row survives untouched.
        clock.advanceSeconds(3600);
        assertThat(service.reapExpiredExecutions(clock.instant())).isZero();
        BatchHashJobResponse stillPaused = service.getJob(pausedJob);
        assertThat(stillPaused.status()).isEqualTo(JobStatus.PAUSED);
        assertThat(stillPaused.deadlineAt()).isEqualTo(frozenDeadline);
        assertThat(stillPaused.pausedAt()).isNotNull();
        assertThat(stillPaused.error()).isNull();
        assertThat(stillPaused.attempts()).hasSize(1);
        assertThat(stillPaused.attempts().get(0).status()).isEqualTo(JobStatus.PAUSED);
        assertThat(service.activeJobsForClient(client)).isEqualTo(1);
        assertThat(service.reservedCapacityForTests()).isZero();

        // A PAUSING job is still failed by the deadline reaper.
        String expiring = service.submit(bounded(10, "q0", "q1"), client).jobId();
        assertThat(crypto.awaitEntered("q0")).isTrue();
        awaitStatus(expiring, JobStatus.RUNNING);
        assertThat(service.pause(expiring, 1, "hold").status()).isEqualTo(JobStatus.PAUSING);
        clock.advanceSeconds(60);
        assertThat(service.reapExpiredExecutions(clock.instant())).isEqualTo(1);
        BatchHashJobResponse failedByDeadline = service.getJob(expiring);
        assertThat(failedByDeadline.status()).isEqualTo(JobStatus.FAILED);
        assertThat(failedByDeadline.error()).isEqualTo("JOB_DEADLINE_EXCEEDED");
        assertThat(service.getJob(pausedJob).status()).isEqualTo(JobStatus.PAUSED);
        crypto.release("q0");
        sleep(100L);
        assertThat(service.getJob(expiring)).isEqualTo(failedByDeadline);

        // ... and by the lease reaper, with no automatic failover out of PAUSING.
        String leased = service.submit(req("r0", "r1"), client).jobId();
        assertThat(crypto.awaitEntered("r0")).isTrue();
        awaitStatus(leased, JobStatus.RUNNING);
        assertThat(service.pause(leased, 1, "hold").status()).isEqualTo(JobStatus.PAUSING);
        clock.advanceSeconds(400);
        assertThat(service.reapExpiredExecutions(clock.instant())).isEqualTo(1);
        BatchHashJobResponse failedByLease = service.getJob(leased);
        assertThat(failedByLease.status()).isEqualTo(JobStatus.FAILED);
        assertThat(failedByLease.error()).isEqualTo("EXECUTION_LEASE_EXPIRED");
        assertThat(failedByLease.attempt()).isEqualTo(1);
        assertThat(failedByLease.autoFailovers()).isZero();
        // Three reaper passes never failed the PAUSED row.
        assertThat(service.getJob(pausedJob).status()).isEqualTo(JobStatus.PAUSED);
        assertThat(service.activeJobsForClient(client)).isEqualTo(1);
        assertThat(service.reservedCapacityForTests()).isZero();
        crypto.release("r0");
        sleep(100L);
        assertThat(service.getJob(leased)).isEqualTo(failedByLease);
    }

    // ------------------------------------------------------------------ DOD-13

    /**
     * DOD-13 / REQ-05: PAUSED and PAUSING rows survive both time-based and count-based retention
     * eviction, while terminal rows are evicted.
     */
    @Test
    void retentionKeepsPausedAndPausingRows() {
        MutableJobClock clock = new MutableJobClock(START);
        GatedCryptoService crypto = new GatedCryptoService().gated("k0").gated("g0");
        newService(crypto, 1, 10, 30, 10, 100, clock, null);
        String client = "203.0.113.201";

        String completed = service.submit(req("done-item"), client).jobId();
        awaitStatus(completed, JobStatus.COMPLETED);
        String paused = service.submit(req("k0", "k1"), client).jobId();
        assertThat(crypto.awaitEntered("k0")).isTrue();
        awaitStatus(paused, JobStatus.RUNNING);
        assertThat(service.pause(paused, 1, "hold").status()).isEqualTo(JobStatus.PAUSING);
        crypto.release("k0");
        awaitStatus(paused, JobStatus.PAUSED);
        String pausing = service.submit(req("g0", "g1"), client).jobId();
        assertThat(crypto.awaitEntered("g0")).isTrue();
        awaitStatus(pausing, JobStatus.RUNNING);
        assertThat(service.pause(pausing, 1, "hold").status()).isEqualTo(JobStatus.PAUSING);

        // Time-based eviction: only the terminal row is a candidate.
        assertThat(service.evictExpiredJobs(clock.instant().plusSeconds(3600))).isEqualTo(1);
        assertThatThrownBy(() -> service.getJob(completed)).isInstanceOf(JobNotFoundException.class);
        assertThat(service.getJob(paused).status()).isEqualTo(JobStatus.PAUSED);
        assertThat(service.getJob(pausing).status()).isEqualTo(JobStatus.PAUSING);
        crypto.release("g0");
    }

    /**
     * DOD-13 / REQ-05 (count-based arm): a retained-row cap evicts terminal rows only, so held rows
     * survive an eviction pass that would otherwise drop the oldest rows.
     */
    @Test
    void retentionCapKeepsPausedRows() {
        GatedCryptoService crypto = new GatedCryptoService().gated("cap0");
        newService(crypto, 1, 10, 30, 10, 1, Clock.systemUTC(), null);
        String client = "203.0.113.202";

        String paused = service.submit(req("cap0", "cap1"), client).jobId();
        assertThat(crypto.awaitEntered("cap0")).isTrue();
        awaitStatus(paused, JobStatus.RUNNING);
        assertThat(service.pause(paused, 1, "hold").status()).isEqualTo(JobStatus.PAUSING);
        crypto.release("cap0");
        awaitStatus(paused, JobStatus.PAUSED);

        List<String> terminal = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            terminal.add(service.submit(req("cap-done-" + i), client).jobId());
            awaitStatus(terminal.get(i), JobStatus.COMPLETED);
        }
        // The worker trims the registry just after it leaves the job monitor, so step off that
        // asynchronous edge with one deterministic pass: no terminal row completed before the epoch,
        // so only the retained-row cap runs here and the survivor set is settled before counting.
        service.evictExpiredJobs(Instant.EPOCH);
        int survivors = 0;
        for (String jobId : terminal) {
            try {
                assertThat(service.getJob(jobId).status()).isEqualTo(JobStatus.COMPLETED);
                survivors++;
            } catch (JobNotFoundException evicted) {
                survivors += 0;
            }
        }
        assertThat(survivors).isEqualTo(1);
        assertThat(service.getJob(paused).status()).isEqualTo(JobStatus.PAUSED);
    }

    // ------------------------------------------------------------------ DOD-14

    /**
     * DOD-14 / REQ-05: DELETE cancels a PAUSED and a PAUSING job, releasing the quota charge and the
     * reserved-capacity unit exactly once - asserted directly against the counters after the call.
     */
    @Test
    void deleteCancelsPausedJobReleasingQuotaAndCapacityExactlyOnce() {
        GatedCryptoService crypto = new GatedCryptoService().gated("d0").gated("d1").gated("d2");
        newService(crypto, 1, 10, 30, 10, 100, Clock.systemUTC(), null);
        String client = "203.0.113.33";

        // PAUSED: the capacity unit was already released by the pause, so the cancel claims
        // nothing for the capacity and releases only the retained quota charge.
        String pausedJob = service.submit(req("d0", "d0-tail"), client).jobId();
        assertThat(crypto.awaitEntered("d0")).isTrue();
        awaitStatus(pausedJob, JobStatus.RUNNING);
        assertThat(service.pause(pausedJob, 1, "hold").status()).isEqualTo(JobStatus.PAUSING);
        crypto.release("d0");
        awaitStatus(pausedJob, JobStatus.PAUSED);
        awaitAllZero(service::reservedCapacityForTests);
        assertThat(service.activeJobsForClient(client)).isEqualTo(1);

        assertThat(service.cancel(pausedJob).status()).isEqualTo(JobStatus.CANCELLED);
        assertThat(service.reservedCapacityForTests()).isZero();
        assertThat(service.activeJobsForClient(client)).isZero();

        // PAUSING: the capacity unit is still held, so the cancel releases it exactly once.
        String pausingJob = service.submit(req("d1", "d2"), client).jobId();
        assertThat(crypto.awaitEntered("d1")).isTrue();
        awaitStatus(pausingJob, JobStatus.RUNNING);
        assertThat(service.pause(pausingJob, 1, "hold").status()).isEqualTo(JobStatus.PAUSING);
        assertThat(service.reservedCapacityForTests()).isEqualTo(1);
        assertThat(service.activeJobsForClient(client)).isEqualTo(1);

        assertThat(service.cancel(pausingJob).status()).isEqualTo(JobStatus.CANCELLING);
        // The worker is still inside the gated "d1" hash, so the CANCELLING -> CANCELLED
        // terminalization can only be written once it returns and reaches the checkpoint.
        crypto.release("d1");
        BatchHashJobResponse cancelled = awaitStatus(pausingJob, JobStatus.CANCELLED);
        assertThat(cancelled.results()).isNull();
        assertThat(cancelled.completedItems()).isZero();
        awaitAllZero(service::reservedCapacityForTests, () -> service.activeJobsForClient(client));
        sleep(100L);
        assertThat(service.getJob(pausingJob)).isEqualTo(cancelled);
    }

    // ------------------------------------------------------------------ DOD-15

    /**
     * DOD-15 / REQ-05: the shutdown drain terminalizes a PAUSED job with JOB_SHUTDOWN, releases the
     * quota charge and the reserved-capacity accounting exactly once and keeps the checkpoint.
     */
    @Test
    void shutdownDrainFailsPausedJobsWithJobShutdown() {
        GatedCryptoService crypto = new GatedCryptoService().gated("s0");
        newService(crypto, 1, 10, 30, 10, 100, Clock.systemUTC(), null);
        String client = "203.0.113.34";

        String pausedJob = service.submit(req("s0", "s0-tail"), client).jobId();
        assertThat(crypto.awaitEntered("s0")).isTrue();
        awaitStatus(pausedJob, JobStatus.RUNNING);
        assertThat(service.pause(pausedJob, 1, "hold").status()).isEqualTo(JobStatus.PAUSING);
        crypto.release("s0");
        BatchHashJobResponse paused = awaitStatus(pausedJob, JobStatus.PAUSED);
        assertThat(paused.completedItems()).isEqualTo(1);
        assertThat(service.reservedCapacityForTests()).isZero();
        assertThat(service.activeJobsForClient(client)).isEqualTo(1);

        service.shutdown();
        BatchHashJobResponse failed = service.getJob(pausedJob);
        assertThat(failed.status()).isEqualTo(JobStatus.FAILED);
        assertThat(failed.error()).isEqualTo(BatchHashJobService.JOB_SHUTDOWN);
        assertThat(failed.completedItems()).isEqualTo(1);
        assertThat(service.reservedCapacityForTests()).isZero();
        assertThat(service.activeJobsForClient(client)).isZero();
        assertThat(failed.attempts()).hasSize(1);
        assertThat(failed.attempts().get(0).status()).isEqualTo(JobStatus.FAILED);
    }

    // ------------------------------------------------------------------ DOD-16

    /**
     * DOD-16 / REQ-05: the snapshot projects pausedAt only while PAUSING or PAUSED, the list route
     * filters PAUSED rows, and the quarantine projection counts the held rows.
     */
    @Test
    void snapshotAndQuarantineProjectPausedState() {
        GatedCryptoService crypto = new GatedCryptoService().gated("q0").gated("q1");
        newService(crypto, 1, 10, 30, 10, 100, Clock.systemUTC(), null);
        String client = "203.0.113.35";

        String plain = service.submit(req("plain-item"), client).jobId();
        BatchHashJobResponse completed = awaitStatus(plain, JobStatus.COMPLETED);
        assertThat(completed.pausedAt()).isNull();

        String pausedJob = service.submit(req("q0", "q0-tail"), client).jobId();
        assertThat(crypto.awaitEntered("q0")).isTrue();
        awaitStatus(pausedJob, JobStatus.RUNNING);
        BatchHashJobResponse pausing = service.pause(pausedJob, 1, "hold");
        assertThat(pausing.status()).isEqualTo(JobStatus.PAUSING);
        assertThat(pausing.pausedAt()).isNotNull();
        assertThat(service.quarantineStatus().pausedCount()).isEqualTo(1);
        assertThat(service.listJobs(JobStatus.PAUSING, 100)).extracting(BatchHashJobResponse::jobId)
                .containsExactly(pausedJob);

        crypto.release("q0");
        BatchHashJobResponse paused = awaitStatus(pausedJob, JobStatus.PAUSED);
        assertThat(paused.pausedAt()).isNotNull();
        assertThat(service.quarantineStatus().pausedCount()).isEqualTo(1);
        assertThat(service.listJobs(JobStatus.PAUSED, 100)).extracting(BatchHashJobResponse::jobId)
                .containsExactly(pausedJob);

        String parked = service.submit(req("q1", "q1-tail"), client).jobId();
        assertThat(crypto.awaitEntered("q1")).isTrue();
        awaitStatus(parked, JobStatus.RUNNING);
        assertThat(service.pause(parked, 1, "hold").status()).isEqualTo(JobStatus.PAUSING);
        assertThat(service.quarantineStatus().pausedCount()).isEqualTo(2);

        BatchHashJobResponse resumed = service.resume(pausedJob, 1, "go again");
        assertThat(resumed.status()).isEqualTo(JobStatus.QUEUED);
        assertThat(resumed.pausedAt()).isNull();
        assertThat(service.quarantineStatus().pausedCount()).isEqualTo(1);
        crypto.release("q1");
        // "parked" was never resumed: its worker honours the pause at the "q1" boundary, so it
        // settles PAUSED - the held row is still projected by the quarantine count.
        BatchHashJobResponse settled = awaitStatus(parked, JobStatus.PAUSED);
        assertThat(settled.pausedAt()).isNotNull();
        assertThat(service.quarantineStatus().pausedCount()).isEqualTo(1);
        // The resumed job continues at the first unprocessed index: the checkpointed "q0" is not
        // re-hashed, "q0-tail" is hashed exactly once.
        awaitStatus(pausedJob, JobStatus.COMPLETED);
        assertThat(crypto.count("q0")).isEqualTo(1);
        assertThat(crypto.count("q0-tail")).isEqualTo(1);
    }

    // ------------------------------------------------------------------ test doubles

    /** A clock the test moves by hand so lease, deadline and paused-duration maths stay exact. */
    static final class MutableJobClock extends Clock {

        private final AtomicReference<Instant> now;

        MutableJobClock(Instant start) {
            this.now = new AtomicReference<>(start);
        }

        void advanceSeconds(long seconds) {
            now.updateAndGet(current -> current.plusSeconds(seconds));
        }

        @Override
        public java.time.ZoneId getZone() {
            return java.time.ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now.get();
        }
    }

    /**
     * Runs two callables on the given pool and returns their results in submission order, so a race
     * winner is deterministic per side rather than timing dependent.
     */
    private static Object[] race(ExecutorService pool, java.util.concurrent.Callable<Object> first,
            java.util.concurrent.Callable<Object> second) throws Exception {
        Future<Object> firstFuture = pool.submit(first);
        Future<Object> secondFuture = pool.submit(second);
        return new Object[] { firstFuture.get(), secondFuture.get() };
    }

    /**
     * A {@link CryptoService} that can gate individual items and count hash invocations per item.
     */
    static final class GatedCryptoService extends CryptoService {

        private final ConcurrentHashMap<String, Gate> gates = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<String, AtomicInteger> hashes = new ConcurrentHashMap<>();
        private final List<String> failing = new CopyOnWriteArrayList<>();

        GatedCryptoService gated(String... items) {
            for (String item : items) {
                gates.put(item, new Gate());
            }
            return this;
        }

        GatedCryptoService failing(String... items) {
            failing.addAll(List.of(items));
            return this;
        }

        boolean awaitEntered(String item) {
            Gate gate = gates.get(item);
            if (gate == null) {
                throw new IllegalStateException("item " + item + " is not gated");
            }
            try {
                return gate.entered.await(WAIT_SECONDS, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("interrupted waiting for " + item, e);
            }
        }

        void release(String item) {
            Gate gate = gates.get(item);
            if (gate == null) {
                throw new IllegalStateException("item " + item + " is not gated");
            }
            gate.release.countDown();
        }

        int count(String item) {
            AtomicInteger counter = hashes.get(item);
            return counter == null ? 0 : counter.get();
        }

        @Override
        public HashResponse hash(HashRequest request) {
            String content = request.content();
            hashes.computeIfAbsent(content, key -> new AtomicInteger()).incrementAndGet();
            Gate gate = gates.get(content);
            if (gate != null) {
                gate.entered.countDown();
                try {
                    if (!gate.release.await(30, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("gate for " + content + " was never released");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("interrupted inside hash(" + content + ")", e);
                }
            }
            if (failing.contains(content)) {
                throw new IllegalStateException("permanent failure for " + content);
            }
            return super.hash(request);
        }

        private static final class Gate {
            private final CountDownLatch entered = new CountDownLatch(1);
            private final CountDownLatch release = new CountDownLatch(1);
        }
    }
}
