package com.example.utiltools.jobs;

import com.example.utiltools.audit.model.AuditEntry;
import com.example.utiltools.audit.model.JournalState;
import com.example.utiltools.audit.model.OperationType;
import com.example.utiltools.audit.service.AuditJournalService;
import com.example.utiltools.common.ApiResponse;
import com.example.utiltools.common.GlobalExceptionHandler;
import com.example.utiltools.crypto.dto.HashRequest;
import com.example.utiltools.crypto.dto.HashResponse;
import com.example.utiltools.crypto.service.CryptoService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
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
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Acceptance coverage for the bounded pause expiry (REQ-01 .. REQ-05, DOD-01 .. DOD-09).
 *
 * <p>Every assertion goes through the public service surface: the paused job is created by the
 * same {@code submit}/{@code pause} calls a production caller uses, the bound is swept through
 * {@code reapExpiredExecutions(Instant)} and the outcome is read back from the snapshot, the
 * per-client counters and the audit journal - never from an internal field. Time is a hand-moved
 * {@link MutableJobClock}, so the inclusive {@code pausedAt + maxPauseSeconds <= now} boundary is
 * asserted exactly rather than slept past.</p>
 */
class JobPauseExpiryReaperTest {

    private static final Instant START = Instant.parse("2026-06-01T00:00:00Z");
    private static final long WAIT_SECONDS = 10L;
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private BatchHashJobService service;
    private final List<BatchHashJobService> extraServices = new ArrayList<>();

    @AfterEach
    void tearDown() {
        if (service != null) {
            service.shutdown();
            service = null;
        }
        for (BatchHashJobService extra : extraServices) {
            extra.shutdown();
        }
        extraServices.clear();
    }

    // ------------------------------------------------------------------ helpers

    private static BatchHashRequest req(String... items) {
        return new BatchHashRequest("SHA-256", List.of(items), null, null);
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
     * Service wired for pause-expiry coverage through the widest constructor, so
     * {@code maxPauseSeconds} is injectable: one worker (a second submission stays QUEUED), no
     * automatic failover (an expired attempt is terminal) and a hand-moved clock.
     */
    private BatchHashJobService newService(CryptoService crypto, int workers, int maxAttempts,
                                           long maxPauseSeconds, Clock clock, AuditJournalService journal) {
        return newService(crypto, workers, maxAttempts, maxPauseSeconds, 30L, clock, journal);
    }

    /**
     * Same wiring with an explicit execution lease, so a test that jumps the clock far past the
     * pause bound cannot lapse the lease of a still-RUNNING ({@code PAUSING}) attempt by accident.
     */
    private BatchHashJobService newService(CryptoService crypto, int workers, int maxAttempts,
                                           long maxPauseSeconds, long leaseSeconds, Clock clock,
                                           AuditJournalService journal) {
        this.service = new BatchHashJobService(crypto, workers, 10, 300, maxAttempts, leaseSeconds,
                5000, 0, 10, 0, 1000, 0, 3, 0, 100, maxPauseSeconds, clock, journal);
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

    /**
     * The terminal release runs on the owning thread AFTER its job-monitor section, so the
     * quota/capacity counters may briefly lag the published status. Poll until every counter
     * settles to zero; a genuine leak still fails, at the deadline.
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

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted", e);
        }
    }

    /** Runs {@code call}, returning the runtime exception it threw (or null when it returned). */
    private static RuntimeException capture(ThrowingCallable call) {
        try {
            call.call();
            return null;
        } catch (RuntimeException e) {
            return e;
        } catch (Throwable t) {
            throw new AssertionError("unexpected checked throwable", t);
        }
    }

    /**
     * The wire identity of a conflict refusal: status code plus the serialised body the mapped
     * {@link GlobalExceptionHandler} produces. {@code timestamp} and {@code requestId} are the only
     * per-call fields, so they are nulled before the comparison - everything else (code, message,
     * details) must be byte-identical between a refusal that raced the reaper and one that arrived
     * after it.
     */
    private static String renderedConflict(RuntimeException thrown) {
        GlobalExceptionHandler handler = new GlobalExceptionHandler();
        ResponseEntity<ApiResponse<Void>> response;
        if (thrown instanceof JobPauseConflictException pause) {
            response = handler.handleJobPauseConflict(pause);
        } else if (thrown instanceof JobCancellationConflictException cancel) {
            response = handler.handleJobCancellationConflict(cancel);
        } else if (thrown instanceof JobRetryConflictException retry) {
            response = handler.handleJobRetryConflict(retry);
        } else {
            throw new IllegalArgumentException("not a mapped conflict: " + thrown);
        }
        ApiResponse<Void> body = response.getBody();
        ApiResponse<Void> stable = new ApiResponse<>(body.success(), body.message(), body.data(),
                body.error(), body.details(), null, null);
        try {
            return response.getStatusCode().value() + "|" + MAPPER.writeValueAsString(stable);
        } catch (JsonProcessingException e) {
            throw new AssertionError("could not serialise the refusal body", e);
        }
    }

    /** Pauses a job from RUNNING while its worker is parked inside {@code gateItem}. */
    private BatchHashJobResponse pauseFromRunning(GatedCryptoService crypto, String gateItem,
                                                  String jobId, MutableJobClock clock) {
        assertThat(crypto.awaitEntered(gateItem)).isTrue();
        awaitStatus(jobId, JobStatus.RUNNING);
        BatchHashJobResponse pausing = service.pause(jobId, 1, "operator hold");
        assertThat(pausing.status()).isEqualTo(JobStatus.PAUSING);
        assertThat(pausing.pausedAt()).isEqualTo(clock.instant());
        crypto.release(gateItem);
        return awaitStatus(jobId, JobStatus.PAUSED);
    }

    /** Runs two callables on the given pool behind a barrier, so each side races the other. */
    private static Object[] race(Callable<Object> first, Callable<Object> second) throws Exception {
        CyclicBarrier barrier = new CyclicBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Object> firstFuture = pool.submit(() -> {
                barrier.await(WAIT_SECONDS, TimeUnit.SECONDS);
                return first.call();
            });
            Future<Object> secondFuture = pool.submit(() -> {
                barrier.await(WAIT_SECONDS, TimeUnit.SECONDS);
                return second.call();
            });
            return new Object[] { firstFuture.get(), secondFuture.get() };
        } finally {
            pool.shutdownNow();
        }
    }

    // ------------------------------------------------------------------ DOD-01

    /**
     * DOD-01 / REQ-02: the bound is inclusive and computed from {@code pausedAt}. One second before
     * {@code pausedAt + maxPauseSeconds} nothing moves; at the exact boundary the RUNNING-paused job
     * becomes FAILED / JOB_PAUSE_EXPIRED; a second sweep at the same instant is a complete no-op.
     */
    @Test
    void pauseExpiryBoundaryIsInclusiveAndSecondSweepIsNoOp() {
        MutableJobClock clock = new MutableJobClock(START);
        AuditJournalService journal = newJournal();
        GatedCryptoService crypto = new GatedCryptoService().gated("bravo");
        newService(crypto, 1, 3, 60, clock, journal);
        String client = "203.0.113.21";

        String jobId = service.submit(req("alpha", "bravo", "charlie", "delta"), client).jobId();
        BatchHashJobResponse paused = pauseFromRunning(crypto, "bravo", jobId, clock);
        assertThat(paused.completedItems()).isEqualTo(2);
        assertThat(paused.attempt()).isEqualTo(1);

        // The pause released the capacity unit and the running slot but kept the quota charge and
        // left the attempt's BATCH_HASH entry open.
        awaitAllZero(service::reservedCapacityForTests, () -> service.runningJobsForClient(client));
        assertThat(service.activeJobsForClient(client)).isEqualTo(1);
        List<AuditEntry> openEntries = batchHashEntries(journal, jobId);
        assertThat(openEntries).hasSize(1);
        String entryId = openEntries.get(0).id();
        assertThat(openEntries.get(0).state()).isEqualTo(JournalState.PENDING);

        // One second before the boundary: nothing moves.
        clock.advanceSeconds(59);
        assertThat(service.reapExpiredExecutions(clock.instant())).isZero();
        BatchHashJobResponse beforeBoundary = service.getJob(jobId);
        assertThat(beforeBoundary.status()).isEqualTo(JobStatus.PAUSED);
        assertThat(beforeBoundary.pausedAt()).isEqualTo(START);
        assertThat(beforeBoundary.attempts()).hasSize(1);
        assertThat(service.activeJobsForClient(client)).isEqualTo(1);
        assertThat(batchHashEntries(journal, jobId)).hasSize(1);
        assertThat(batchHashEntries(journal, jobId).get(0).state()).isEqualTo(JournalState.PENDING);

        // pausedAt + maxPauseSeconds == now: the boundary is inclusive.
        clock.advanceSeconds(1);
        Instant boundary = START.plusSeconds(60);
        assertThat(clock.instant()).isEqualTo(boundary);
        assertThat(service.reapExpiredExecutions(boundary)).isEqualTo(1);

        BatchHashJobResponse expired = service.getJob(jobId);
        assertThat(expired.status()).isEqualTo(JobStatus.FAILED);
        assertThat(expired.error()).isEqualTo(BatchHashJobService.JOB_PAUSE_EXPIRED);
        assertThat(expired.completedAt()).isEqualTo(boundary);
        assertThat(expired.pausedAt()).isNull();
        assertThat(expired.attempt()).isEqualTo(1);
        assertThat(expired.attempts()).hasSize(1);
        awaitAllZero(service::reservedCapacityForTests, () -> service.runningJobsForClient(client),
                () -> service.activeJobsForClient(client));
        List<AuditEntry> closed = batchHashEntries(journal, jobId);
        assertThat(closed).hasSize(1);
        assertThat(closed.get(0).id()).isEqualTo(entryId);
        assertThat(closed.get(0).state()).isEqualTo(JournalState.FAILED);

        // A second sweep at the same instant releases nothing, writes no row and hashes nothing.
        assertThat(service.reapExpiredExecutions(boundary)).isZero();
        assertThat(service.getJob(jobId)).isEqualTo(expired);
        assertThat(service.activeJobsForClient(client)).isZero();
        assertThat(service.reservedCapacityForTests()).isZero();
        assertThat(batchHashEntries(journal, jobId)).hasSize(1);
        assertThat(expired.attempts()).hasSize(1);
        sleep(100L);
        assertThat(service.getJob(jobId)).isEqualTo(expired);
        assertThat(crypto.count("charlie")).isZero();
        assertThat(crypto.count("delta")).isZero();
    }

    // ------------------------------------------------------------------ DOD-02

    /**
     * DOD-02 / REQ-01, REQ-02: with the bound disabled ({@code 0}) a PAUSED job is untouched by a
     * sweep at any age, and with a positive bound a {@code PAUSING} job is never expired by pause
     * age - only an actual {@code PAUSED} row can expire.
     */
    @Test
    void disabledBoundAndPausingStatusAreNeverExpired() {
        // Part A: max-pause-seconds=0 leaves PAUSED unchanged at any age.
        MutableJobClock clock = new MutableJobClock(START);
        AuditJournalService journal = newJournal();
        GatedCryptoService crypto = new GatedCryptoService().gated("bravo");
        BatchHashJobService disabled = newService(crypto, 1, 3, 0, clock, journal);
        String client = "203.0.113.22";

        String jobId = disabled.submit(req("alpha", "bravo", "charlie"), client).jobId();
        BatchHashJobResponse paused = pauseFromRunning(crypto, "bravo", jobId, clock);
        assertThat(paused.status()).isEqualTo(JobStatus.PAUSED);

        clock.advanceSeconds(86_400);
        assertThat(disabled.reapExpiredExecutions(clock.instant())).isZero();
        BatchHashJobResponse stillPaused = disabled.getJob(jobId);
        assertThat(stillPaused).isEqualTo(paused);
        assertThat(stillPaused.status()).isEqualTo(JobStatus.PAUSED);
        assertThat(stillPaused.pausedAt()).isEqualTo(START);
        assertThat(stillPaused.error()).isNull();
        assertThat(stillPaused.attempts()).hasSize(1);
        assertThat(stillPaused.attempts().get(0).status()).isEqualTo(JobStatus.PAUSED);
        assertThat(disabled.activeJobsForClient(client)).isEqualTo(1);
        assertThat(batchHashEntries(journal, jobId)).hasSize(1);
        assertThat(batchHashEntries(journal, jobId).get(0).state()).isEqualTo(JournalState.PENDING);
        disabled.shutdown();
        this.service = null;

        // Part B: with a positive bound a PAUSING job is never expired by pause age, even when the
        // pause request is far past the bound while the worker is still inside its item.
        MutableJobClock clock2 = new MutableJobClock(START);
        GatedCryptoService crypto2 = new GatedCryptoService().gated("bravo");
        // A lease far longer than the jump, so the only thing that could expire this job is the
        // pause bound - and a PAUSING job must not expire on that either.
        BatchHashJobService bounded = newService(crypto2, 1, 3, 60, 100_000L, clock2, null);
        String client2 = "203.0.113.23";

        String pausingJob = bounded.submit(req("alpha", "bravo", "charlie"), client2).jobId();
        assertThat(crypto2.awaitEntered("bravo")).isTrue();
        awaitStatus(pausingJob, JobStatus.RUNNING);
        BatchHashJobResponse pausing = bounded.pause(pausingJob, 1, "hold mid-item");
        assertThat(pausing.status()).isEqualTo(JobStatus.PAUSING);
        assertThat(pausing.pausedAt()).isEqualTo(START);

        clock2.advanceSeconds(3_600);
        assertThat(bounded.reapExpiredExecutions(clock2.instant())).isZero();
        BatchHashJobResponse stillPausing = bounded.getJob(pausingJob);
        assertThat(stillPausing.status()).isEqualTo(JobStatus.PAUSING);
        assertThat(stillPausing.error()).isNull();
        assertThat(stillPausing.attempts().get(0).status()).isEqualTo(JobStatus.RUNNING);

        // The worker reaches its item boundary and settles PAUSED with the ORIGINAL pausedAt, so the
        // very next sweep - and only then - expires it.
        crypto2.release("bravo");
        BatchHashJobResponse settled = awaitStatus(pausingJob, JobStatus.PAUSED);
        assertThat(settled.pausedAt()).isEqualTo(START);
        assertThat(settled.completedItems()).isEqualTo(2);
        assertThat(bounded.reapExpiredExecutions(clock2.instant())).isEqualTo(1);
        BatchHashJobResponse expired = bounded.getJob(pausingJob);
        assertThat(expired.status()).isEqualTo(JobStatus.FAILED);
        assertThat(expired.error()).isEqualTo(BatchHashJobService.JOB_PAUSE_EXPIRED);
        assertThat(expired.completedItems()).isEqualTo(2);
    }

    // ------------------------------------------------------------------ DOD-03

    /**
     * DOD-03 / REQ-01: a negative bound fails startup loudly, with a message that names the
     * property, while the disabled default stays legal.
     */
    @Test
    void negativeMaxPauseSecondsFailsStartup() {
        CryptoService crypto = new GatedCryptoService();
        MutableJobClock clock = new MutableJobClock(START);

        assertThatThrownBy(() -> new BatchHashJobService(crypto, 1, 10, 300, 3, 30, 5000, 0, 10, 0,
                1000, 0, 3, 0, 100, -1, clock))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("utiltools.jobs.max-pause-seconds must not be negative");

        assertThatThrownBy(() -> new BatchHashJobService(crypto, 1, 10, 300, 3, 30, 5000, 0, 10, 0,
                1000, 0, 3, 0, 100, -60, clock))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("utiltools.jobs.max-pause-seconds must not be negative");

        // 0 is the documented default and must construct cleanly.
        assertThatCode(() -> {
            BatchHashJobService disabled = new BatchHashJobService(crypto, 1, 10, 300, 3, 30, 5000, 0,
                    10, 0, 1000, 0, 3, 0, 100, 0, clock);
            extraServices.add(disabled);
        }).doesNotThrowAnyException();
    }

    // ------------------------------------------------------------------ DOD-04

    /**
     * DOD-04 / REQ-03: expiry of a job paused from RUNNING keeps the checkpoint, the per-item
     * indices and the attempt number, leaves {@code results} null, clears the pause and lease
     * projections, upserts the attempt-history row from PAUSED to FAILED without adding a row,
     * closes the open BATCH_HASH entry exactly once and releases the quota charge exactly once.
     */
    @Test
    void expiryFromRunningPausePreservesCheckpointAndClosesJournalOnce() {
        MutableJobClock clock = new MutableJobClock(START);
        AuditJournalService journal = newJournal();
        GatedCryptoService crypto = new GatedCryptoService().gated("bravo");
        newService(crypto, 1, 3, 60, clock, journal);
        String client = "203.0.113.24";

        String jobId = service.submit(req("alpha", "bravo", "charlie", "delta"), client).jobId();
        BatchHashJobResponse paused = pauseFromRunning(crypto, "bravo", jobId, clock);
        assertThat(paused.status()).isEqualTo(JobStatus.PAUSED);
        assertThat(paused.completedItems()).isEqualTo(2);
        assertThat(paused.succeededItems()).containsExactly(0, 1);
        assertThat(paused.executionLeaseExpiresAt()).isNull();
        assertThat(paused.lastHeartbeatAt()).isNull();
        List<AuditEntry> openEntries = batchHashEntries(journal, jobId);
        assertThat(openEntries).hasSize(1);
        String entryId = openEntries.get(0).id();
        assertThat(openEntries.get(0).state()).isEqualTo(JournalState.PENDING);

        clock.advanceSeconds(60);
        Instant boundary = clock.instant();
        assertThat(service.reapExpiredExecutions(boundary)).isEqualTo(1);

        BatchHashJobResponse expired = service.getJob(jobId);
        assertThat(expired.status()).isEqualTo(JobStatus.FAILED);
        assertThat(expired.error()).isEqualTo(BatchHashJobService.JOB_PAUSE_EXPIRED);
        // Checkpoint and attempt number preserved, no partial digest published.
        assertThat(expired.completedItems()).isEqualTo(2);
        assertThat(expired.succeededItems()).containsExactly(0, 1);
        assertThat(expired.failedItems()).isEmpty();
        assertThat(expired.itemCount()).isEqualTo(4);
        assertThat(expired.results()).isNull();
        assertThat(expired.attempt()).isEqualTo(1);
        // Pause and lease projections cleared.
        assertThat(expired.pausedAt()).isNull();
        assertThat(expired.executionLeaseExpiresAt()).isNull();
        assertThat(expired.lastHeartbeatAt()).isNull();
        assertThat(expired.completedAt()).isEqualTo(boundary);

        // The one history row is upserted in place: same attempt, PAUSED -> FAILED.
        assertThat(expired.attempts()).hasSize(1);
        JobAttempt row = expired.attempts().get(0);
        assertThat(row.attempt()).isEqualTo(1);
        assertThat(row.status()).isEqualTo(JobStatus.FAILED);
        assertThat(row.error()).isEqualTo(BatchHashJobService.JOB_PAUSE_EXPIRED);
        assertThat(row.completedAt()).isEqualTo(boundary);
        assertThat(row.startedAt()).isNotNull();
        assertThat(row.auditEntryId()).isEqualTo(entryId);
        assertThat(row.succeededItems()).containsExactly(0, 1);

        // The open entry is closed once, in place: still one row, same id.
        List<AuditEntry> closed = batchHashEntries(journal, jobId);
        assertThat(closed).hasSize(1);
        assertThat(closed.get(0).id()).isEqualTo(entryId);
        assertThat(closed.get(0).state()).isEqualTo(JournalState.FAILED);

        // Quota released exactly once; no capacity unit or running slot was released (both were
        // already back at pause time, so both counters stay at zero and cannot go negative).
        awaitAllZero(service::reservedCapacityForTests, () -> service.runningJobsForClient(client),
                () -> service.activeJobsForClient(client));
        assertThat(service.reservedCapacityForTests()).isZero();
        assertThat(crypto.count("charlie")).isZero();

        // A further sweep at the same instant changes nothing at all.
        assertThat(service.reapExpiredExecutions(boundary)).isZero();
        assertThat(service.getJob(jobId)).isEqualTo(expired);
        assertThat(batchHashEntries(journal, jobId)).hasSize(1);

        // The retained checkpoint is still a valid retry point: attempt 2 resumes at index 2.
        clock.advanceSeconds(5);
        BatchHashJobResponse retried = service.retry(jobId);
        assertThat(retried.status()).isEqualTo(JobStatus.QUEUED);
        assertThat(retried.attempt()).isEqualTo(2);
        assertThat(retried.completedItems()).isEqualTo(2);
        BatchHashJobResponse completed = awaitStatus(jobId, JobStatus.COMPLETED);
        assertThat(completed.results()).hasSize(4);
        assertThat(completed.attempts()).hasSize(2);
        assertThat(completed.attempts().get(0).status()).isEqualTo(JobStatus.FAILED);
        assertThat(completed.attempts().get(1).status()).isEqualTo(JobStatus.COMPLETED);
        assertThat(crypto.count("alpha")).isEqualTo(1);
        assertThat(crypto.count("bravo")).isEqualTo(1);
        assertThat(crypto.count("charlie")).isEqualTo(1);
        assertThat(crypto.count("delta")).isEqualTo(1);
    }

    // ------------------------------------------------------------------ DOD-05

    /**
     * DOD-05 / REQ-03: a job paused from QUEUED never opened a BATCH_HASH entry, so its expiry
     * produces no orphan journal row, releases the retained quota charge once and touches neither
     * the reserved-capacity nor the running-slot counters (the same holds for the RUNNING case).
     */
    @Test
    void expiryFromQueuedPauseReleasesQuotaOnceAndKeepsCapacity() {
        MutableJobClock clock = new MutableJobClock(START);
        AuditJournalService journal = newJournal();
        GatedCryptoService crypto = new GatedCryptoService().gated("wedge");
        newService(crypto, 1, 3, 60, clock, journal);
        String client = "203.0.113.25";

        // One worker, so the second submission stays QUEUED behind the gated first job.
        String blocking = service.submit(req("wedge", "wedge-tail"), client).jobId();
        assertThat(crypto.awaitEntered("wedge")).isTrue();
        awaitStatus(blocking, JobStatus.RUNNING);

        BatchHashJobResponse accepted = service.submit(req("b0", "b1"), client);
        assertThat(accepted.status()).isEqualTo(JobStatus.QUEUED);
        assertThat(service.queuedJobsForClient(client)).isEqualTo(1);
        assertThat(service.reservedCapacityForTests()).isEqualTo(2);
        assertThat(service.activeJobsForClient(client)).isEqualTo(2);

        BatchHashJobResponse paused = service.pause(accepted.jobId(), 1, "hold this one");
        assertThat(paused.status()).isEqualTo(JobStatus.PAUSED);
        assertThat(paused.completedItems()).isZero();
        // No worker ever admitted this attempt, so it has no history row and no journal entry to
        // orphan later.
        assertThat(paused.attempts()).isEmpty();
        assertThat(batchHashEntries(journal, accepted.jobId())).isEmpty();
        // The pause returned its capacity unit and withdrew its lane entry, but kept the quota.
        assertThat(service.reservedCapacityForTests()).isEqualTo(1);
        assertThat(service.queuedJobsForClient(client)).isZero();
        assertThat(service.activeJobsForClient(client)).isEqualTo(2);

        // Let the blocking job finish so the counters are settled before the expiry sweep.
        crypto.release("wedge");
        awaitStatus(blocking, JobStatus.COMPLETED);
        awaitAllZero(service::reservedCapacityForTests, () -> service.runningJobsForClient(client));
        assertThat(service.activeJobsForClient(client)).isEqualTo(1);

        clock.advanceSeconds(60);
        Instant boundary = clock.instant();
        int reservedBefore = service.reservedCapacityForTests();
        int runningBefore = service.runningJobsForClient(client);
        assertThat(service.reapExpiredExecutions(boundary)).isEqualTo(1);

        BatchHashJobResponse expired = service.getJob(accepted.jobId());
        assertThat(expired.status()).isEqualTo(JobStatus.FAILED);
        assertThat(expired.error()).isEqualTo(BatchHashJobService.JOB_PAUSE_EXPIRED);
        assertThat(expired.pausedAt()).isNull();
        assertThat(expired.completedItems()).isZero();
        assertThat(expired.results()).isNull();
        assertThat(expired.completedAt()).isEqualTo(boundary);
        assertThat(expired.attempts()).hasSize(1);
        assertThat(expired.attempts().get(0).status()).isEqualTo(JobStatus.FAILED);
        assertThat(expired.attempts().get(0).error()).isEqualTo(BatchHashJobService.JOB_PAUSE_EXPIRED);
        assertThat(expired.attempts().get(0).auditEntryId()).isNull();
        assertThat(expired.attempts().get(0).completedAt()).isEqualTo(boundary);

        // No journal row was opened by the expiry (no orphan), the quota charge went back once and
        // the capacity / running-slot counters are exactly where they were before the sweep.
        assertThat(batchHashEntries(journal, accepted.jobId())).isEmpty();
        awaitAllZero(() -> service.activeJobsForClient(client));
        assertThat(service.reservedCapacityForTests()).isEqualTo(reservedBefore).isZero();
        assertThat(service.runningJobsForClient(client)).isEqualTo(runningBefore).isZero();

        // A second sweep is a no-op and cannot double-release the quota.
        assertThat(service.reapExpiredExecutions(boundary)).isZero();
        assertThat(service.activeJobsForClient(client)).isZero();
        assertThat(service.getJob(accepted.jobId())).isEqualTo(expired);
    }

    // ------------------------------------------------------------------ DOD-06

    /**
     * DOD-06 / REQ-04: at the exact boundary expiry wins over resume. Racing the reaper and
     * arriving after it must produce the same {@code 409 JOB_PAUSE_CONFLICT} body, one terminal
     * transition, one journal close and one quota release.
     */
    @Test
    void expiryVersusResumeRaceHasSingleWinner() throws Exception {
        MutableJobClock clock = new MutableJobClock(START);
        AuditJournalService journal = newJournal();
        GatedCryptoService crypto = new GatedCryptoService().gated("bravo");
        newService(crypto, 1, 3, 60, clock, journal);
        String client = "203.0.113.26";

        String jobId = service.submit(req("alpha", "bravo", "charlie", "delta"), client).jobId();
        pauseFromRunning(crypto, "bravo", jobId, clock);
        List<AuditEntry> openEntries = batchHashEntries(journal, jobId);
        assertThat(openEntries).hasSize(1);
        String entryId = openEntries.get(0).id();

        clock.advanceSeconds(60);
        Instant boundary = clock.instant();

        Object[] outcome = race(
                () -> capture(() -> service.resume(jobId, 1, "capacity is free again")),
                () -> service.reapExpiredExecutions(boundary));
        RuntimeException resumeFailure = (RuntimeException) outcome[0];
        int reaped = (int) outcome[1];

        // Expiry wins the boundary: the resume always loses, and the sweep claims at most the one
        // terminal write the loser may have performed on its own side.
        assertThat(reaped).isBetween(0, 1);
        assertThat(resumeFailure).isInstanceOf(JobPauseConflictException.class);
        JobPauseConflictException conflict = (JobPauseConflictException) resumeFailure;
        assertThat(conflict.status()).isEqualTo(JobStatus.FAILED);
        assertThat(conflict.attempt()).isEqualTo(1);

        BatchHashJobResponse expired = service.getJob(jobId);
        assertThat(expired.status()).isEqualTo(JobStatus.FAILED);
        assertThat(expired.error()).isEqualTo(BatchHashJobService.JOB_PAUSE_EXPIRED);
        assertThat(expired.pausedAt()).isNull();
        assertThat(expired.results()).isNull();
        assertThat(expired.attempt()).isEqualTo(1);
        assertThat(expired.attempts()).hasSize(1);
        assertThat(expired.attempts().get(0).status()).isEqualTo(JobStatus.FAILED);

        // Exactly one journal close and one quota release, no matter who wrote the terminal row.
        List<AuditEntry> closed = batchHashEntries(journal, jobId);
        assertThat(closed).hasSize(1);
        assertThat(closed.get(0).id()).isEqualTo(entryId);
        assertThat(closed.get(0).state()).isEqualTo(JournalState.FAILED);
        awaitAllZero(service::reservedCapacityForTests, () -> service.runningJobsForClient(client),
                () -> service.activeJobsForClient(client));
        assertThat(service.reapExpiredExecutions(boundary)).isZero();
        assertThat(service.getJob(jobId)).isEqualTo(expired);
        assertThat(service.activeJobsForClient(client)).isZero();
        assertThat(batchHashEntries(journal, jobId)).hasSize(1);

        // The same refusal that lost the race, delivered after the sweep, is byte-identical.
        RuntimeException arrivedAfter = capture(() -> service.resume(jobId, 1, "capacity is free again"));
        assertThat(arrivedAfter).isInstanceOf(JobPauseConflictException.class);
        assertThat(renderedConflict(arrivedAfter)).isEqualTo(renderedConflict(resumeFailure));
        assertThat(service.getJob(jobId)).isEqualTo(expired);
        assertThat(service.activeJobsForClient(client)).isZero();
        assertThat(batchHashEntries(journal, jobId)).hasSize(1);
    }

    // ------------------------------------------------------------------ DOD-07

    /**
     * DOD-07 / REQ-04: cancellation and expiry are serialized. Cancellation first wins and
     * suppresses the expiry; expiry first makes DELETE answer {@code 409
     * JOB_CANCELLATION_CONFLICT}; neither order produces two terminal rows or a double quota or
     * journal effect.
     */
    @Test
    void expiryVersusDeleteRaceHasSingleWinner() throws Exception {
        MutableJobClock clock = new MutableJobClock(START);
        AuditJournalService journal = newJournal();
        GatedCryptoService crypto = new GatedCryptoService().gated("bravo").gated("echo").gated("hotel");
        newService(crypto, 1, 3, 60, clock, journal);
        String client = "203.0.113.27";

        // ---- Order 1: cancellation first at the boundary wins and suppresses the expiry.
        String cancelledFirst = service.submit(req("alpha", "bravo", "charlie"), client).jobId();
        pauseFromRunning(crypto, "bravo", cancelledFirst, clock);
        List<AuditEntry> cancelEntries = batchHashEntries(journal, cancelledFirst);
        assertThat(cancelEntries).hasSize(1);
        String cancelEntryId = cancelEntries.get(0).id();

        clock.advanceSeconds(60);
        Instant boundary = clock.instant();
        assertThat(service.cancel(cancelledFirst).status()).isEqualTo(JobStatus.CANCELLED);
        assertThat(service.reapExpiredExecutions(boundary)).isZero();
        BatchHashJobResponse cancelled = service.getJob(cancelledFirst);
        assertThat(cancelled.status()).isEqualTo(JobStatus.CANCELLED);
        assertThat(cancelled.error()).isNull();
        assertThat(cancelled.attempts()).hasSize(1);
        assertThat(cancelled.attempts().get(0).status()).isEqualTo(JobStatus.CANCELLED);
        assertThat(cancelled.results()).isNull();
        awaitAllZero(service::reservedCapacityForTests, () -> service.runningJobsForClient(client),
                () -> service.activeJobsForClient(client));
        // The suppressed expiry added no second journal row and closed nothing late.
        List<AuditEntry> cancelEntriesAfter = batchHashEntries(journal, cancelledFirst);
        assertThat(cancelEntriesAfter).hasSize(1);
        assertThat(cancelEntriesAfter.get(0).id()).isEqualTo(cancelEntryId);
        // A later sweep still refuses to touch the CANCELLED row.
        assertThat(service.reapExpiredExecutions(boundary.plusSeconds(600))).isZero();
        assertThat(service.getJob(cancelledFirst)).isEqualTo(cancelled);

        // ---- Order 2: expiry first makes DELETE answer its existing 409 conflict.
        String expiredFirst = service.submit(req("delta", "echo", "foxtrot"), client).jobId();
        pauseFromRunning(crypto, "echo", expiredFirst, clock);
        clock.advanceSeconds(60);
        Instant boundary2 = clock.instant();
        assertThat(service.reapExpiredExecutions(boundary2)).isEqualTo(1);
        BatchHashJobResponse expiredSnapshot = service.getJob(expiredFirst);
        assertThat(expiredSnapshot.status()).isEqualTo(JobStatus.FAILED);
        RuntimeException deleteFailure = capture(() -> service.cancel(expiredFirst));
        assertThat(deleteFailure).isInstanceOf(JobCancellationConflictException.class);
        assertThat(((JobCancellationConflictException) deleteFailure).status())
                .isEqualTo(JobStatus.FAILED);
        assertThat(service.getJob(expiredFirst)).isEqualTo(expiredSnapshot);
        assertThat(batchHashEntries(journal, expiredFirst)).hasSize(1);
        awaitAllZero(service::reservedCapacityForTests, () -> service.runningJobsForClient(client),
                () -> service.activeJobsForClient(client));

        // ---- Order 3: a genuine barrier race ends in exactly one of the two terminal outcomes.
        String raced = service.submit(req("golf", "hotel", "india"), client).jobId();
        pauseFromRunning(crypto, "hotel", raced, clock);
        List<AuditEntry> racedEntries = batchHashEntries(journal, raced);
        assertThat(racedEntries).hasSize(1);
        String racedEntryId = racedEntries.get(0).id();
        clock.advanceSeconds(60);
        Instant boundary3 = clock.instant();

        Object[] outcome = race(
                () -> capture(() -> service.cancel(raced)),
                () -> service.reapExpiredExecutions(boundary3));
        RuntimeException cancelFailure = (RuntimeException) outcome[0];
        int reaped = (int) outcome[1];

        BatchHashJobResponse racedSnapshot = service.getJob(raced);
        assertThat(racedSnapshot.attempts()).hasSize(1);
        assertThat(racedSnapshot.results()).isNull();
        if (cancelFailure == null) {
            // Cancellation won: CANCELLED, and the expiry was suppressed.
            assertThat(racedSnapshot.status()).isEqualTo(JobStatus.CANCELLED);
            assertThat(racedSnapshot.error()).isNull();
            assertThat(racedSnapshot.attempts().get(0).status()).isEqualTo(JobStatus.CANCELLED);
            assertThat(reaped).isZero();
        } else {
            // Expiry won: FAILED / JOB_PAUSE_EXPIRED, and DELETE was refused.
            assertThat(cancelFailure).isInstanceOf(JobCancellationConflictException.class);
            assertThat(((JobCancellationConflictException) cancelFailure).status())
                    .isEqualTo(JobStatus.FAILED);
            assertThat(racedSnapshot.status()).isEqualTo(JobStatus.FAILED);
            assertThat(racedSnapshot.error()).isEqualTo(BatchHashJobService.JOB_PAUSE_EXPIRED);
            assertThat(racedSnapshot.attempts().get(0).status()).isEqualTo(JobStatus.FAILED);
            assertThat(reaped).isEqualTo(1);
        }
        // Either order: one journal row (no double close), one quota release, one terminal row.
        List<AuditEntry> racedEntriesAfter = batchHashEntries(journal, raced);
        assertThat(racedEntriesAfter).hasSize(1);
        assertThat(racedEntriesAfter.get(0).id()).isEqualTo(racedEntryId);
        awaitAllZero(service::reservedCapacityForTests, () -> service.runningJobsForClient(client),
                () -> service.activeJobsForClient(client));
        assertThat(service.reapExpiredExecutions(boundary3)).isZero();
        assertThat(service.getJob(raced)).isEqualTo(racedSnapshot);
        assertThat(service.activeJobsForClient(client)).isZero();
    }

    // ------------------------------------------------------------------ DOD-08

    /**
     * DOD-08 / REQ-04: expiry and retry/redrive are serialized so exactly one terminal transition
     * survives; the loser gets its existing {@code 409}, and an expired job is never handed to a
     * worker unless a later, successful retry opens a new attempt.
     */
    @Test
    void expiryVersusRetryRaceHasSingleWinner() throws Exception {
        MutableJobClock clock = new MutableJobClock(START);
        AuditJournalService journal = newJournal();
        GatedCryptoService crypto = new GatedCryptoService().gated("bravo").gated("echo");
        newService(crypto, 1, 3, 60, clock, journal);
        String client = "203.0.113.28";

        // ---- Order 1: retry first while the job is still PAUSED -> its existing 409.
        String retryFirst = service.submit(req("alpha", "bravo", "charlie"), client).jobId();
        pauseFromRunning(crypto, "bravo", retryFirst, clock);
        clock.advanceSeconds(60);
        Instant boundary = clock.instant();

        BatchHashJobResponse pausedSnapshot = service.getJob(retryFirst);
        RuntimeException retryFailure = capture(() -> service.retry(retryFirst));
        assertThat(retryFailure).isInstanceOf(JobRetryConflictException.class);
        assertThat(service.getJob(retryFirst)).isEqualTo(pausedSnapshot);
        assertThat(service.reapExpiredExecutions(boundary)).isEqualTo(1);
        assertThat(service.getJob(retryFirst).status()).isEqualTo(JobStatus.FAILED);
        // The legitimate retry now succeeds as attempt 2 and resumes at the checkpoint.
        BatchHashJobResponse retried = service.retry(retryFirst);
        assertThat(retried.status()).isEqualTo(JobStatus.QUEUED);
        assertThat(retried.attempt()).isEqualTo(2);
        assertThat(retried.completedItems()).isEqualTo(2);
        BatchHashJobResponse completed = awaitStatus(retryFirst, JobStatus.COMPLETED);
        assertThat(completed.results()).hasSize(3);
        assertThat(crypto.count("alpha")).isEqualTo(1);
        assertThat(crypto.count("bravo")).isEqualTo(1);
        assertThat(crypto.count("charlie")).isEqualTo(1);
        awaitAllZero(service::reservedCapacityForTests, () -> service.runningJobsForClient(client),
                () -> service.activeJobsForClient(client));

        // ---- Order 2: a genuine barrier race between retry and the expiry sweep.
        String raced = service.submit(req("delta", "echo", "foxtrot"), client).jobId();
        pauseFromRunning(crypto, "echo", raced, clock);
        List<AuditEntry> racedEntries = batchHashEntries(journal, raced);
        assertThat(racedEntries).hasSize(1);
        String racedEntryId = racedEntries.get(0).id();
        clock.advanceSeconds(60);
        Instant boundary2 = clock.instant();

        Object[] outcome = race(
                () -> capture(() -> service.retry(raced)),
                () -> service.reapExpiredExecutions(boundary2));
        RuntimeException raceFailure = (RuntimeException) outcome[0];
        int reaped = (int) outcome[1];

        BatchHashJobResponse racedSnapshot = service.getJob(raced);
        if (raceFailure == null) {
            // Retry won: it could only have been accepted because the expiry had already written
            // FAILED, so the sweep definitely expired the paused attempt exactly once.
            assertThat(reaped).isEqualTo(1);
            assertThat(racedSnapshot.attempt()).isEqualTo(2);
            assertThat(racedSnapshot.status()).isIn(JobStatus.QUEUED, JobStatus.RUNNING,
                    JobStatus.COMPLETED);
            BatchHashJobResponse done = awaitStatus(raced, JobStatus.COMPLETED);
            assertThat(done.results()).hasSize(3);
            assertThat(done.attempts()).hasSize(2);
            assertThat(done.attempts().get(0).status()).isEqualTo(JobStatus.FAILED);
            assertThat(done.attempts().get(0).error())
                    .isEqualTo(BatchHashJobService.JOB_PAUSE_EXPIRED);
            assertThat(done.attempts().get(1).status()).isEqualTo(JobStatus.COMPLETED);
            // The expired attempt's entry was closed exactly once; the winning retry is attempt 2
            // and gets its own entry, so no attempt was ever closed twice.
            assertThat(batchHashEntries(journal, raced).stream()
                    .filter(entry -> entry.state() == JournalState.FAILED).count()).isEqualTo(1);
            awaitAllZero(service::reservedCapacityForTests, () -> service.runningJobsForClient(client),
                    () -> service.activeJobsForClient(client));
        } else {
            // Retry lost with its existing 409 and the expiry stands: nothing was dispatched, so
            // the remaining items are still unhashed and no lane entry exists for the worker.
            assertThat(raceFailure).isInstanceOf(JobRetryConflictException.class);
            assertThat(reaped).isEqualTo(1);
            assertThat(racedSnapshot.status()).isEqualTo(JobStatus.FAILED);
            assertThat(racedSnapshot.error()).isEqualTo(BatchHashJobService.JOB_PAUSE_EXPIRED);
            assertThat(racedSnapshot.attempt()).isEqualTo(1);
            assertThat(racedSnapshot.attempts()).hasSize(1);
            assertThat(racedSnapshot.results()).isNull();
            assertThat(crypto.count("foxtrot")).isZero();
            assertThat(service.queuedJobsForClient(client)).isZero();
            awaitAllZero(service::reservedCapacityForTests,
                    () -> service.runningJobsForClient(client),
                    () -> service.activeJobsForClient(client));
            List<AuditEntry> closed = batchHashEntries(journal, raced);
            assertThat(closed).hasSize(1);
            assertThat(closed.get(0).id()).isEqualTo(racedEntryId);
            assertThat(closed.get(0).state()).isEqualTo(JournalState.FAILED);
            assertThat(service.reapExpiredExecutions(boundary2.plusSeconds(600))).isZero();
            assertThat(service.getJob(raced)).isEqualTo(racedSnapshot);
            assertThat(crypto.count("foxtrot")).isZero();
        }

        // ---- Order 3: redrive is fenced the same way on an attempt budget that retry cannot use.
        MutableJobClock clock2 = new MutableJobClock(START);
        GatedCryptoService crypto2 = new GatedCryptoService().gated("sierra");
        BatchHashJobService singleShot = newService(crypto2, 1, 1, 60, clock2, null);
        String redriveJob = singleShot.submit(req("papa", "sierra", "tango"), client).jobId();
        assertThat(crypto2.awaitEntered("sierra")).isTrue();
        assertThat(singleShot.getJob(redriveJob).status()).isEqualTo(JobStatus.RUNNING);
        assertThat(singleShot.pause(redriveJob, 1, "hold").status()).isEqualTo(JobStatus.PAUSING);
        crypto2.release("sierra");
        awaitStatus(redriveJob, JobStatus.PAUSED);

        clock2.advanceSeconds(60);
        // A redrive while the pause stands is refused by the existing predicate.
        assertThatThrownBy(() -> singleShot.redrive(redriveJob, 1))
                .isInstanceOf(JobRetryConflictException.class);
        assertThat(singleShot.reapExpiredExecutions(clock2.instant())).isEqualTo(1);
        assertThat(singleShot.getJob(redriveJob).status()).isEqualTo(JobStatus.FAILED);
        assertThat(singleShot.getJob(redriveJob).error())
                .isEqualTo(BatchHashJobService.JOB_PAUSE_EXPIRED);
        // The spent-budget FAILED snapshot is exactly what redrive exists for: it resumes at the
        // retained checkpoint without rehashing the paused prefix.
        BatchHashJobResponse redriven = singleShot.redrive(redriveJob, 1);
        assertThat(redriven.status()).isEqualTo(JobStatus.QUEUED);
        assertThat(redriven.attempt()).isEqualTo(2);
        assertThat(redriven.completedItems()).isEqualTo(2);
        awaitStatus(redriveJob, JobStatus.COMPLETED);
        awaitAllZero(singleShot::reservedCapacityForTests,
                () -> singleShot.runningJobsForClient(client),
                () -> singleShot.activeJobsForClient(client));
        assertThat(singleShot.getJob(redriveJob).results()).hasSize(3);
        assertThat(crypto2.count("papa")).isEqualTo(1);
        assertThat(crypto2.count("sierra")).isEqualTo(1);
        assertThat(crypto2.count("tango")).isEqualTo(1);
    }

    // ------------------------------------------------------------------ DOD-09

    /**
     * DOD-09 / REQ-04: two reapers sweeping the same PAUSED job at the boundary expire it exactly
     * once - the summed {@code reaped} count is one, the quota is claimed once, the journal closes
     * once and no lane entry is left behind for dispatch.
     */
    @Test
    void twoConcurrentReapersExpireOnceAndNeverDispatch() throws Exception {
        MutableJobClock clock = new MutableJobClock(START);
        AuditJournalService journal = newJournal();
        GatedCryptoService crypto = new GatedCryptoService().gated("bravo");
        newService(crypto, 1, 3, 60, clock, journal);
        String client = "203.0.113.29";

        String jobId = service.submit(req("alpha", "bravo", "charlie", "delta"), client).jobId();
        pauseFromRunning(crypto, "bravo", jobId, clock);
        List<AuditEntry> openEntries = batchHashEntries(journal, jobId);
        assertThat(openEntries).hasSize(1);
        String entryId = openEntries.get(0).id();

        clock.advanceSeconds(60);
        Instant boundary = clock.instant();

        Object[] outcome = race(() -> service.reapExpiredExecutions(boundary),
                () -> service.reapExpiredExecutions(boundary));
        int totalReaped = (int) outcome[0] + (int) outcome[1];
        assertThat(totalReaped).isEqualTo(1);

        BatchHashJobResponse expired = service.getJob(jobId);
        assertThat(expired.status()).isEqualTo(JobStatus.FAILED);
        assertThat(expired.error()).isEqualTo(BatchHashJobService.JOB_PAUSE_EXPIRED);
        assertThat(expired.pausedAt()).isNull();
        assertThat(expired.results()).isNull();
        assertThat(expired.attempt()).isEqualTo(1);
        assertThat(expired.attempts()).hasSize(1);
        assertThat(expired.attempts().get(0).status()).isEqualTo(JobStatus.FAILED);

        List<AuditEntry> closed = batchHashEntries(journal, jobId);
        assertThat(closed).hasSize(1);
        assertThat(closed.get(0).id()).isEqualTo(entryId);
        assertThat(closed.get(0).state()).isEqualTo(JournalState.FAILED);

        awaitAllZero(service::reservedCapacityForTests, () -> service.runningJobsForClient(client),
                () -> service.activeJobsForClient(client));
        assertThat(service.reservedCapacityForTests()).isZero();

        // Nothing is left in the lane and nothing is hashed: an expired job is never dispatched.
        sleep(150L);
        assertThat(service.queuedJobsForClient(client)).isZero();
        assertThat(crypto.count("charlie")).isZero();
        assertThat(crypto.count("delta")).isZero();
        assertThat(service.getJob(jobId)).isEqualTo(expired);

        // A third sweep is a no-op, so no double quota claim or journal close can ever happen.
        assertThat(service.reapExpiredExecutions(boundary)).isZero();
        assertThat(service.getJob(jobId)).isEqualTo(expired);
        assertThat(batchHashEntries(journal, jobId)).hasSize(1);
        assertThat(service.activeJobsForClient(client)).isZero();
    }

    // ------------------------------------------------------------------ test doubles

    /** A clock the test moves by hand so the pause-age maths stays exact. */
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
