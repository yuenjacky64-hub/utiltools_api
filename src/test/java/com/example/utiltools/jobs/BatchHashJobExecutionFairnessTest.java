package com.example.utiltools.jobs;

import com.example.utiltools.crypto.dto.HashRequest;
import com.example.utiltools.crypto.dto.HashResponse;
import com.example.utiltools.crypto.service.CryptoService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.lang.reflect.Field;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Execution-fairness coverage for {@code utiltools.jobs.max-running-jobs-per-client} (REQ-01..REQ-06):
 * the per-client ceiling on counted {@code RUNNING} attempts, the park-until-released dispatcher
 * behaviour, every slot release path, the requeue paths that must <em>not</em> consume a slot, and
 * startup validation of the new property.
 *
 * <p>Every test drives a real service with a hand-held {@link MutableJobClock} and a crypto stub whose
 * items can be gated (blocked inside {@code hash}) or faulted, so the dispatcher's decisions are
 * observed deterministically instead of by timing races.</p>
 */
class BatchHashJobExecutionFairnessTest {

    private static final String CLIENT_A = "198.51.100.1";
    private static final String CLIENT_B = "198.51.100.2";
    private static final String CLIENT_C = "198.51.100.3";

    private static final long LEASE_SECONDS = 30L;
    /** No background reaping: every lease/deadline expiry is triggered by an explicit reap call. */
    private static final long IDLE_REAPER_INTERVAL_MS = 600_000L;
    private static final long RETENTION_SECONDS = 300L;
    private static final int MAX_RETAINED_JOBS = 1000;
    private static final long DEFAULT_DEADLINE_SECONDS = 0L;
    /** A settled service must reach the expected counter value well inside this window. */
    private static final long WAIT_MILLIS = TimeUnit.SECONDS.toMillis(10);
    private static final Instant LEASE_START = Instant.parse("2026-01-01T00:00:00Z");

    private BatchHashJobService service;

    @AfterEach
    void tearDown() {
        if (service != null) {
            service.shutdown();
        }
    }

    // ------------------------------------------------------------------------------------------
    // DOD-01: one client cannot occupy more than one lane
    // ------------------------------------------------------------------------------------------

    @Test
    @DisplayName("cap 1: a long job from client A leaves the second worker to client B")
    void shouldCapOneClientToOneRunningJobWhileAnotherClientCompletes() {
        GatedCryptoService crypto = new GatedCryptoService();
        List<Gate> hold = crypto.gate("hold-a", 1);
        service = newService(crypto, 2, 10, 3, LEASE_SECONDS, 30L, 10, 0, 3, 1);

        BatchHashJobResponse a1 = service.submit(request("hold-a"), CLIENT_A);
        assertThat(hold.get(0).awaitEntered()).isTrue();
        BatchHashJobResponse a2 = service.submit(request("second-a"), CLIENT_A);
        BatchHashJobResponse b1 = service.submit(request("work-b"), CLIENT_B);

        // Client B completes on the second worker while client A is held at its ceiling.
        assertThat(awaitCondition(() -> service.getJob(b1.jobId()).status() == JobStatus.COMPLETED))
                .as("client B completes while client A is capped")
                .isTrue();
        assertThat(service.getJob(a1.jobId()).status()).isEqualTo(JobStatus.RUNNING);
        assertThat(service.getJob(a2.jobId()).status()).isEqualTo(JobStatus.QUEUED);
        assertThat(service.runningJobsForClient(CLIENT_A)).isEqualTo(1);
        // Client B's slot is released just after its terminal write, outside the job monitor.
        assertThat(awaitCondition(() -> service.runningJobsForClient(CLIENT_B) == 0)).isTrue();
        assertThat(service.runningJobsTotalForTests()).isLessThanOrEqualTo(2);
        assertThat(service.queuedJobsForClient(CLIENT_A)).isEqualTo(1);

        hold.get(0).release();
        assertThat(awaitStatus(a1.jobId(), JobStatus.COMPLETED)).isTrue();
        assertThat(awaitStatus(a2.jobId(), JobStatus.COMPLETED)).isTrue();
        assertThat(awaitCondition(() -> service.runningJobsTotalForTests() == 0)).isTrue();
        assertThat(service.runningJobsForClient(CLIENT_A)).isZero();
    }

    // ------------------------------------------------------------------------------------------
    // DOD-02: the ceiling holds under concurrent submissions from several clients
    // ------------------------------------------------------------------------------------------

    @Test
    @DisplayName("three clients submitting concurrently never exceed the cap or the worker count")
    void shouldNeverExceedTheCapOrWorkerCount() throws Exception {
        GatedCryptoService crypto = new GatedCryptoService();
        crypto.setHashDelayMillis(2L); // keep attempts RUNNING long enough to be sampled
        service = newService(crypto, 2, 60, 3, LEASE_SECONDS, 30L, 20, 0, 3, 1);

        String[] clients = {CLIENT_A, CLIENT_B, CLIENT_C};
        List<String> jobIds = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger maxPerClient = new AtomicInteger();
        AtomicInteger maxTotal = new AtomicInteger();
        AtomicBoolean sampling = new AtomicBoolean(true);
        Thread sampler = new Thread(() -> {
            while (sampling.get()) {
                int total = service.runningJobsTotalForTests();
                maxTotal.accumulateAndGet(total, Math::max);
                for (String client : clients) {
                    maxPerClient.accumulateAndGet(service.runningJobsForClient(client), Math::max);
                }
            }
        }, "running-slot-sampler");
        sampler.setDaemon(true);
        sampler.start();
        try {
            CyclicBarrier start = new CyclicBarrier(clients.length);
            ExecutorService submitters = Executors.newFixedThreadPool(clients.length);
            try {
                List<Future<?>> futures = new ArrayList<>();
                for (String client : clients) {
                    futures.add(submitters.submit(() -> {
                        start.await(WAIT_MILLIS, TimeUnit.MILLISECONDS);
                        for (int i = 0; i < 5; i++) {
                            jobIds.add(service.submit(request("alpha", "bravo", "charlie"), client).jobId());
                        }
                        return null;
                    }));
                }
                for (Future<?> future : futures) {
                    future.get(WAIT_MILLIS, TimeUnit.MILLISECONDS);
                }
            } finally {
                submitters.shutdownNow();
            }
            for (String jobId : new ArrayList<>(jobIds)) {
                assertThat(awaitStatus(jobId, JobStatus.COMPLETED)).isTrue();
            }
        } finally {
            sampling.set(false);
            sampler.join(WAIT_MILLIS);
        }

        assertThat(jobIds).hasSize(15);
        assertThat(maxPerClient.get()).as("no client ever owns more than its ceiling").isEqualTo(1);
        assertThat(maxTotal.get()).as("RUNNING attempts never exceed worker-count").isLessThanOrEqualTo(2);
        assertThat(maxTotal.get()).isPositive();
        assertThat(awaitCondition(() -> service.runningJobsTotalForTests() == 0)).isTrue();
        for (String client : clients) {
            assertThat(service.runningJobsForClient(client)).isZero();
        }
    }

    // ------------------------------------------------------------------------------------------
    // DOD-03: a capped lane is parked intact and the dispatcher waits, it does not spin
    // ------------------------------------------------------------------------------------------

    @Test
    @DisplayName("a capped client's lane is parked in order and the dispatcher waits for a release")
    void shouldParkACappedClientWithoutDroppingOrReorderingItsLane() throws Exception {
        GatedCryptoService crypto = new GatedCryptoService();
        List<Gate> hold = crypto.gate("hold-a", 1);
        service = newService(crypto, 2, 10, 3, LEASE_SECONDS, 30L, 10, 0, 3, 1);

        BatchHashJobResponse first = service.submit(request("hold-a"), CLIENT_A);
        assertThat(hold.get(0).awaitEntered()).isTrue();
        BatchHashJobResponse second = service.submit(request("second-a"), CLIENT_A);
        BatchHashJobResponse third = service.submit(request("third-a"), CLIENT_A);

        // Client A is the only client with queued work and it is at its ceiling, while one worker is
        // idle: the lane must be parked untouched and the dispatcher must sleep on the release
        // notification rather than spinning.
        assertThat(awaitCondition(() -> service.queuedJobsForClient(CLIENT_A) == 2)).isTrue();
        Thread dispatcher = dispatcherThread(service);
        long cpuBefore = dispatcherCpuNanos(service);
        long windowStart = System.nanoTime();
        boolean observedWaiting = false;
        while (System.nanoTime() - windowStart < TimeUnit.MILLISECONDS.toNanos(300)) {
            observedWaiting |= dispatcher.getState() == Thread.State.WAITING;
            Thread.sleep(5L);
        }
        long windowNanos = System.nanoTime() - windowStart;
        long cpuAfter = dispatcherCpuNanos(service);

        assertThat(service.getJob(first.jobId()).status()).isEqualTo(JobStatus.RUNNING);
        assertThat(service.getJob(second.jobId()).status()).isEqualTo(JobStatus.QUEUED);
        assertThat(service.getJob(third.jobId()).status()).isEqualTo(JobStatus.QUEUED);
        assertThat(service.queuedJobsForClient(CLIENT_A)).as("parked entries are kept, not dropped")
                .isEqualTo(2);
        assertThat(service.runningJobsForClient(CLIENT_A)).isEqualTo(1);
        assertThat(observedWaiting).as("dispatcher parked on the release notification").isTrue();
        if (cpuBefore >= 0 && cpuAfter >= 0) {
            // A spinning dispatcher would burn roughly the whole window; a parked one burns none.
            assertThat(cpuAfter - cpuBefore)
                    .as("dispatcher burns no CPU while every queued client is capped")
                    .isLessThan(Math.min(TimeUnit.MILLISECONDS.toNanos(100L), windowNanos / 2));
        }

        hold.get(0).release();
        assertThat(awaitStatus(first.jobId(), JobStatus.COMPLETED)).isTrue();
        assertThat(awaitStatus(second.jobId(), JobStatus.COMPLETED)).isTrue();
        assertThat(awaitStatus(third.jobId(), JobStatus.COMPLETED)).isTrue();

        // FIFO order inside the lane: nothing was reordered while it was parked, and no entry was
        // marked served without being dispatched (both still ran as their own first attempt).
        Instant secondStart = service.getJob(second.jobId()).startedAt();
        Instant thirdStart = service.getJob(third.jobId()).startedAt();
        assertThat(secondStart).isNotNull();
        assertThat(thirdStart).isNotNull();
        assertThat(secondStart).isBeforeOrEqualTo(thirdStart);
        assertThat(service.getJob(second.jobId()).attempt()).isEqualTo(1);
        assertThat(service.getJob(third.jobId()).attempt()).isEqualTo(1);
        assertThat(awaitCondition(() -> service.runningJobsTotalForTests() == 0)).isTrue();
        assertThat(service.queuedJobsForClient(CLIENT_A)).isZero();
    }

    // ------------------------------------------------------------------------------------------
    // DOD-04: the disabled default is behaviourally identical to the uncapped dispatcher
    // ------------------------------------------------------------------------------------------

    @Test
    @DisplayName("cap 0 (and the default constructor value) lets one client fill every worker")
    void shouldUseAllWorkersForOneClientWhenTheCapIsDisabled() {
        GatedCryptoService crypto = new GatedCryptoService();

        // The pre-existing constructor overloads keep the cap disabled: 0 is the default value.
        BatchHashJobService defaults = new BatchHashJobService(crypto, 2, 10, RETENTION_SECONDS, 3);
        try {
            assertThat(maxRunningJobsPerClient(defaults)).isZero();
        } finally {
            defaults.shutdown();
        }

        List<Gate> gates = crypto.gate("hold-a", 2);
        service = newService(crypto, 2, 10, 3, LEASE_SECONDS, 30L, 10, 0, 3, 0);
        assertThat(maxRunningJobsPerClient(service)).isZero();

        BatchHashJobResponse one = service.submit(request("hold-a"), CLIENT_A);
        BatchHashJobResponse two = service.submit(request("hold-a"), CLIENT_A);
        assertThat(gates.get(0).awaitEntered()).isTrue();
        assertThat(gates.get(1).awaitEntered()).isTrue();

        int runningJobs = (int) List.of(one, two).stream()
                .filter(job -> service.getJob(job.jobId()).status() == JobStatus.RUNNING)
                .count();
        assertThat(runningJobs).isEqualTo(2);
        assertThat(service.runningJobsForClient(CLIENT_A)).isEqualTo(runningJobs);
        assertThat(service.runningJobsTotalForTests()).isEqualTo(runningJobs);
        assertThat(service.getJob(one.jobId()).attempt()).isEqualTo(1);
        assertThat(service.getJob(two.jobId()).attempt()).isEqualTo(1);

        gates.forEach(Gate::release);
        assertThat(awaitStatus(one.jobId(), JobStatus.COMPLETED)).isTrue();
        assertThat(awaitStatus(two.jobId(), JobStatus.COMPLETED)).isTrue();
        assertThat(awaitCondition(() -> service.runningJobsTotalForTests() == 0)).isTrue();
        assertThat(service.runningJobsForClient(CLIENT_A)).isZero();
    }

    // ------------------------------------------------------------------------------------------
    // DOD-06: deadline expiry returns the client's running count to zero
    // ------------------------------------------------------------------------------------------

    @Test
    @DisplayName("deadline expiry releases the running slot and lets another client run")
    void shouldReleaseRunningSlotOnDeadlineExpiry() {
        MutableJobClock clock = new MutableJobClock(LEASE_START);
        GatedCryptoService crypto = new GatedCryptoService();
        List<Gate> hold = crypto.gate("hold-a", 1);
        service = newService(crypto, 1, 10, 3, LEASE_SECONDS, 30L, 10, 0, 3, 1, clock);

        BatchHashJobResponse expired = service.submit(request(60, "hold-a"), CLIENT_A);
        assertThat(hold.get(0).awaitEntered()).isTrue();
        BatchHashJobResponse waiting = service.submit(request("work-b"), CLIENT_B);
        assertThat(service.runningJobsForClient(CLIENT_A)).isEqualTo(1);

        clock.advanceSeconds(120L);
        assertThat(service.reapExpiredExecutions(clock.instant())).isEqualTo(1);

        assertThat(service.getJob(expired.jobId()).status()).isEqualTo(JobStatus.FAILED);
        assertThat(service.runningJobsForClient(CLIENT_A)).isZero();
        assertThat(service.runningJobsTotalForTests()).isZero();

        // The stalled worker's late exit must not release the already-released slot a second time.
        hold.get(0).release();
        assertThat(hold.get(0).awaitExited()).isTrue();
        assertThat(awaitStatus(waiting.jobId(), JobStatus.COMPLETED)).isTrue();
        assertThat(awaitCondition(() -> service.runningJobsTotalForTests() == 0)).isTrue();
        assertThat(service.runningJobsForClient(CLIENT_A)).isZero();
    }

    // ------------------------------------------------------------------------------------------
    // DOD-07: lease expiry and automatic failover
    // ------------------------------------------------------------------------------------------

    @Test
    @DisplayName("lease expiry releases the lapsed slot and the requeued attempt holds none until admitted")
    void shouldReleaseRunningSlotOnLeaseExpiryAndFailover() {
        MutableJobClock clock = new MutableJobClock(LEASE_START);
        GatedCryptoService crypto = new GatedCryptoService();
        List<Gate> hold = crypto.gate("hold-a", 1);
        service = newService(crypto, 1, 10, 3, LEASE_SECONDS, 30L, 10, 1, 3, 1, clock);

        BatchHashJobResponse job = service.submit(request("hold-a", "tail-a"), CLIENT_A);
        assertThat(hold.get(0).awaitEntered()).isTrue();
        assertThat(service.runningJobsForClient(CLIENT_A)).isEqualTo(1);

        clock.advanceSeconds(LEASE_SECONDS + 5L);
        assertThat(service.reapExpiredExecutions(clock.instant())).isEqualTo(1);

        BatchHashJobResponse requeued = service.getJob(job.jobId());
        assertThat(requeued.status()).isEqualTo(JobStatus.QUEUED);
        assertThat(requeued.attempt()).isEqualTo(2);
        assertThat(requeued.autoFailovers()).isEqualTo(1);
        assertThat(service.queuedJobsForClient(CLIENT_A)).isEqualTo(1);
        // The lapsed attempt's slot is back and the requeued attempt holds no slot of its own.
        assertThat(service.runningJobsForClient(CLIENT_A)).isZero();
        assertThat(service.runningJobsTotalForTests()).isZero();

        hold.get(0).release();
        assertThat(awaitStatus(job.jobId(), JobStatus.COMPLETED)).isTrue();
        assertThat(service.getJob(job.jobId()).attempt()).isEqualTo(2);
        assertThat(awaitCondition(() -> service.runningJobsTotalForTests() == 0)).isTrue();
        assertThat(service.runningJobsForClient(CLIENT_A)).isZero();
    }

    // ------------------------------------------------------------------------------------------
    // DOD-08: cooperative cancellation and forced shutdown
    // ------------------------------------------------------------------------------------------

    @Test
    @DisplayName("cooperative cancel and forced shutdown each release the slot exactly once")
    void shouldReleaseRunningSlotOnCooperativeCancellationAndForcedShutdown() {
        GatedCryptoService cancelCrypto = new GatedCryptoService();
        List<Gate> hold = cancelCrypto.gate("hold-a", 1);
        BatchHashJobService cancelling = newService(cancelCrypto, 1, 10, 3, LEASE_SECONDS, 30L, 10, 0, 3, 1);
        try {
            BatchHashJobResponse job = cancelling.submit(request("hold-a"), CLIENT_A);
            assertThat(hold.get(0).awaitEntered()).isTrue();

            assertThat(cancelling.cancel(job.jobId()).status()).isEqualTo(JobStatus.CANCELLING);
            // RUNNING -> CANCELLING alone releases nothing: the attempt still owns its worker.
            assertThat(cancelling.runningJobsForClient(CLIENT_A)).isEqualTo(1);
            assertThat(cancelling.runningJobsTotalForTests()).isEqualTo(1);

            hold.get(0).release();
            assertThat(awaitStatus(cancelling, job.jobId(), JobStatus.CANCELLED)).isTrue();
            assertThat(awaitCondition(() -> cancelling.runningJobsForClient(CLIENT_A) == 0)).isTrue();
            assertThat(cancelling.runningJobsTotalForTests()).isZero();
        } finally {
            cancelling.shutdown();
        }

        GatedCryptoService drainCrypto = new GatedCryptoService();
        List<Gate> stalled = drainCrypto.gate("hold-a", 1);
        BatchHashJobService draining = newService(drainCrypto, 1, 10, 3, LEASE_SECONDS, 0L, 10, 0, 3, 1);
        try {
            BatchHashJobResponse job = draining.submit(request("hold-a"), CLIENT_A);
            assertThat(stalled.get(0).awaitEntered()).isTrue();
            assertThat(draining.runningJobsForClient(CLIENT_A)).isEqualTo(1);

            draining.shutdown(); // grace 0: the worker is interrupted and the row swept
            assertThat(draining.getJob(job.jobId()).status()).isEqualTo(JobStatus.FAILED);
            assertThat(draining.runningJobsForClient(CLIENT_A)).isZero();
            assertThat(draining.runningJobsTotalForTests()).isZero();

            // The forced worker's late exit must not release the swept slot a second time.
            stalled.get(0).release();
            assertThat(stalled.get(0).awaitExited()).isTrue();
            assertThat(awaitStable(() -> draining.runningJobsForClient(CLIENT_A), 0, 150L))
                    .as("no second release from the forced worker").isTrue();
            assertThat(draining.runningJobsTotalForTests()).isZero();
        } finally {
            stalled.forEach(Gate::release);
            draining.shutdown();
        }
    }

    // ------------------------------------------------------------------------------------------
    // DOD-09: a rejected executor hand-off releases the acquired slot and restores the lane
    // ------------------------------------------------------------------------------------------

    @Test
    @DisplayName("a rejected hand-off releases its slot and the entry is dispatched again")
    void shouldReleaseRunningSlotWhenTheHandOffIsRejected() {
        GatedCryptoService crypto = new GatedCryptoService();
        service = newService(crypto, 1, 10, 3, LEASE_SECONDS, 30L, 10, 0, 3, 1);

        service.rejectNextHandOffForTest();
        BatchHashJobResponse first = service.submit(request("work-a"), CLIENT_A);
        assertThat(awaitStatus(first.jobId(), JobStatus.COMPLETED)).isTrue();
        assertThat(awaitCondition(() -> service.runningJobsTotalForTests() == 0)).isTrue();
        assertThat(service.runningJobsForClient(CLIENT_A)).isZero();
        assertThat(service.queuedJobsForClient(CLIENT_A)).isZero();

        // The cap is 1: a leaked slot would park client A forever, so a second job for the same
        // client completing is the proof that the rollback returned the slot.
        BatchHashJobResponse second = service.submit(request("work-a-2"), CLIENT_A);
        assertThat(awaitStatus(second.jobId(), JobStatus.COMPLETED)).isTrue();
        assertThat(awaitCondition(() -> service.runningJobsTotalForTests() == 0)).isTrue();
        assertThat(service.runningJobsForClient(CLIENT_A)).isZero();
    }

    // ------------------------------------------------------------------------------------------
    // DOD-10: a superseded worker's late exit cannot double-release
    // ------------------------------------------------------------------------------------------

    @Test
    @DisplayName("a superseded worker exiting after terminalisation never decrements twice")
    void shouldNotDoubleReleaseWhenTheSupersededWorkerExitsLate() {
        MutableJobClock clock = new MutableJobClock(LEASE_START);
        GatedCryptoService crypto = new GatedCryptoService();
        List<Gate> gates = crypto.gate("hold-a", 2); // attempt 1 and the retry both park in the gate
        service = newService(crypto, 2, 10, 3, LEASE_SECONDS, 30L, 10, 0, 3, 1, clock);

        BatchHashJobResponse job = service.submit(request("hold-a"), CLIENT_A);
        assertThat(gates.get(0).awaitEntered()).isTrue();
        assertThat(service.runningJobsForClient(CLIENT_A)).isEqualTo(1);

        // Lease expiry terminalises attempt 1 and frees its slot.
        clock.advanceSeconds(LEASE_SECONDS + 5L);
        assertThat(service.reapExpiredExecutions(clock.instant())).isEqualTo(1);
        assertThat(service.getJob(job.jobId()).status()).isEqualTo(JobStatus.FAILED);
        assertThat(service.runningJobsForClient(CLIENT_A)).isZero();

        // The retry is admitted on the second worker and owns the client's one running slot.
        assertThat(service.retry(job.jobId()).status()).isEqualTo(JobStatus.QUEUED);
        assertThat(gates.get(1).awaitEntered()).isTrue();
        assertThat(service.runningJobsForClient(CLIENT_A)).isEqualTo(1);
        assertThat(service.runningJobsTotalForTests()).isEqualTo(1);

        // Attempt 1's stalled worker now exits. Its generation is stale, so it must not release the
        // slot attempt 2 owns, and the count must never go below zero.
        gates.get(0).release();
        assertThat(gates.get(0).awaitExited()).isTrue();
        assertThat(awaitStable(() -> service.runningJobsForClient(CLIENT_A), 1, 200L))
                .as("the superseded worker must not release the newer attempt's slot").isTrue();
        assertThat(service.runningJobsTotalForTests()).isEqualTo(1);

        gates.get(1).release();
        assertThat(awaitStatus(job.jobId(), JobStatus.COMPLETED)).isTrue();
        assertThat(awaitCondition(() -> service.runningJobsTotalForTests() == 0)).isTrue();
        assertThat(service.runningJobsForClient(CLIENT_A)).isZero();

        // Another client is still dispatchable afterwards.
        BatchHashJobResponse other = service.submit(request("work-b"), CLIENT_B);
        assertThat(awaitStatus(other.jobId(), JobStatus.COMPLETED)).isTrue();
        assertThat(awaitCondition(() -> service.runningJobsTotalForTests() == 0)).isTrue();
    }

    // ------------------------------------------------------------------------------------------
    // DOD-11: retry / retry-failed / redrive requeue without consuming a slot
    // ------------------------------------------------------------------------------------------

    @Test
    @DisplayName("retry, retry-failed and redrive requeue without consuming a running slot")
    void shouldNotConsumeARunningSlotOnRetryRetryFailedOrRedrive() {
        // --- retry: a whole-attempt failure requeued while another client holds the worker ------
        GatedCryptoService retryCrypto = new GatedCryptoService();
        retryCrypto.failWholeAttempts("boom", 1);
        List<Gate> retryHold = retryCrypto.gate("hold-b", 1);
        BatchHashJobService retryService = newService(retryCrypto, 1, 10, 3, LEASE_SECONDS, 30L, 10, 0, 3, 1);
        try {
            BatchHashJobResponse failed = retryService.submit(request("boom"), CLIENT_A);
            assertThat(awaitStatus(retryService, failed.jobId(), JobStatus.FAILED)).isTrue();
            // The slot is released just after the terminal write, outside the job monitor.
            assertThat(awaitCondition(() -> retryService.runningJobsForClient(CLIENT_A) == 0)).isTrue();

            BatchHashJobResponse holder = retryService.submit(request("hold-b"), CLIENT_B);
            assertThat(retryHold.get(0).awaitEntered()).isTrue();

            BatchHashJobResponse requeued = retryService.retry(failed.jobId());
            assertThat(requeued.status()).isEqualTo(JobStatus.QUEUED);
            assertThat(requeued.attempt()).isEqualTo(2);
            // The requeued attempt waits in the lane and holds no running slot while it waits.
            assertThat(retryService.runningJobsForClient(CLIENT_A)).isZero();
            assertThat(retryService.queuedJobsForClient(CLIENT_A)).isEqualTo(1);
            assertThat(retryService.runningJobsForClient(CLIENT_B)).isEqualTo(1);
            assertThat(retryService.runningJobsTotalForTests()).isEqualTo(1);

            retryHold.get(0).release();
            assertThat(awaitStatus(retryService, holder.jobId(), JobStatus.COMPLETED)).isTrue();
            assertThat(awaitStatus(retryService, failed.jobId(), JobStatus.COMPLETED)).isTrue();
            assertThat(retryService.getJob(failed.jobId()).attempt()).isEqualTo(2);
            assertThat(awaitCondition(() -> retryService.runningJobsTotalForTests() == 0)).isTrue();
            assertThat(retryService.runningJobsForClient(CLIENT_A)).isZero();
        } finally {
            retryHold.forEach(Gate::release);
            retryService.shutdown();
        }

        // --- retry-failed: a per-item failure requeued while another client holds the worker ----
        GatedCryptoService rehashCrypto = new GatedCryptoService();
        rehashCrypto.failItems("boom", 1);
        List<Gate> rehashHold = rehashCrypto.gate("hold-b", 1);
        BatchHashJobService rehashService = newService(rehashCrypto, 1, 10, 3, LEASE_SECONDS, 30L, 10, 0, 3, 1);
        try {
            BatchHashJobResponse failed = rehashService.submit(request("boom", "ok"), CLIENT_A);
            assertThat(awaitStatus(rehashService, failed.jobId(), JobStatus.FAILED)).isTrue();
            assertThat(rehashService.getJob(failed.jobId()).failedItems()).containsExactly(0);
            // The slot is released just after the terminal write, outside the job monitor.
            assertThat(awaitCondition(() -> rehashService.runningJobsForClient(CLIENT_A) == 0)).isTrue();

            BatchHashJobResponse holder = rehashService.submit(request("hold-b"), CLIENT_B);
            assertThat(rehashHold.get(0).awaitEntered()).isTrue();

            BatchHashJobResponse requeued = rehashService.retryFailedItems(failed.jobId(), 1);
            assertThat(requeued.status()).isEqualTo(JobStatus.QUEUED);
            assertThat(requeued.attempt()).isEqualTo(2);
            assertThat(rehashService.runningJobsForClient(CLIENT_A)).isZero();
            assertThat(rehashService.queuedJobsForClient(CLIENT_A)).isEqualTo(1);
            assertThat(rehashService.runningJobsTotalForTests()).isEqualTo(1);

            rehashHold.get(0).release();
            assertThat(awaitStatus(rehashService, holder.jobId(), JobStatus.COMPLETED)).isTrue();
            assertThat(awaitStatus(rehashService, failed.jobId(), JobStatus.COMPLETED)).isTrue();
            assertThat(rehashService.getJob(failed.jobId()).attempt()).isEqualTo(2);
            assertThat(awaitCondition(() -> rehashService.runningJobsTotalForTests() == 0)).isTrue();
            assertThat(rehashService.runningJobsForClient(CLIENT_A)).isZero();
        } finally {
            rehashHold.forEach(Gate::release);
            rehashService.shutdown();
        }

        // --- redrive: an exhausted generation requeued while another client holds the worker ----
        GatedCryptoService redriveCrypto = new GatedCryptoService();
        redriveCrypto.failItems("boom", 1);
        List<Gate> redriveHold = redriveCrypto.gate("hold-b", 1);
        BatchHashJobService redriveService = newService(redriveCrypto, 1, 10, 1, LEASE_SECONDS, 30L, 10, 0, 2, 1);
        try {
            BatchHashJobResponse exhausted = redriveService.submit(request("boom", "ok"), CLIENT_A);
            assertThat(awaitStatus(redriveService, exhausted.jobId(), JobStatus.FAILED)).isTrue();
            assertThat(redriveService.getJob(exhausted.jobId()).attempt()).isEqualTo(1);
            assertThat(redriveService.getJob(exhausted.jobId()).maxAttempts()).isEqualTo(1);
            // The slot is released just after the terminal write, outside the job monitor.
            assertThat(awaitCondition(() -> redriveService.runningJobsForClient(CLIENT_A) == 0)).isTrue();

            BatchHashJobResponse holder = redriveService.submit(request("hold-b"), CLIENT_B);
            assertThat(redriveHold.get(0).awaitEntered()).isTrue();

            BatchHashJobResponse requeued = redriveService.redrive(exhausted.jobId(), 1);
            assertThat(requeued.status()).isEqualTo(JobStatus.QUEUED);
            assertThat(requeued.attempt()).isEqualTo(2);
            assertThat(requeued.redrives()).isEqualTo(1);
            assertThat(redriveService.runningJobsForClient(CLIENT_A)).isZero();
            assertThat(redriveService.queuedJobsForClient(CLIENT_A)).isEqualTo(1);
            assertThat(redriveService.runningJobsTotalForTests()).isEqualTo(1);

            redriveHold.get(0).release();
            assertThat(awaitStatus(redriveService, holder.jobId(), JobStatus.COMPLETED)).isTrue();
            assertThat(awaitStatus(redriveService, exhausted.jobId(), JobStatus.COMPLETED)).isTrue();
            assertThat(redriveService.getJob(exhausted.jobId()).attempt()).isEqualTo(2);
            assertThat(awaitCondition(() -> redriveService.runningJobsTotalForTests() == 0)).isTrue();
            assertThat(redriveService.runningJobsForClient(CLIENT_A)).isZero();
        } finally {
            redriveHold.forEach(Gate::release);
            redriveService.shutdown();
        }
    }

    // ------------------------------------------------------------------------------------------
    // DOD-12: refused admissions leave every counter and snapshot untouched
    // ------------------------------------------------------------------------------------------

    @Test
    @DisplayName("quota and queue-full refusals leave counts, reservations and snapshots unchanged")
    void shouldLeaveRunningQuotaAndCapacityCountsUnchangedOnRefusedCall() {
        // --- quota refusal ----------------------------------------------------------------------
        GatedCryptoService quotaCrypto = new GatedCryptoService();
        List<Gate> quotaHold = quotaCrypto.gate("hold-a", 1);
        BatchHashJobService quotaService = newService(quotaCrypto, 1, 10, 3, LEASE_SECONDS, 30L, 1, 0, 3, 1);
        try {
            BatchHashJobResponse running = quotaService.submit(request("hold-a"), CLIENT_A);
            assertThat(quotaHold.get(0).awaitEntered()).isTrue();
            BatchHashJobResponse before = quotaService.getJob(running.jobId());
            int runningBefore = quotaService.runningJobsForClient(CLIENT_A);
            int capacityBefore = quotaService.reservedCapacityForTests();
            assertThat(runningBefore).isEqualTo(1);
            assertThat(capacityBefore).isEqualTo(1);

            assertThatThrownBy(() -> quotaService.submit(request("second-a"), CLIENT_A))
                    .isInstanceOf(JobQuotaExceededException.class);

            assertThat(quotaService.getJob(running.jobId())).isEqualTo(before);
            assertThat(quotaService.runningJobsForClient(CLIENT_A)).isEqualTo(runningBefore);
            assertThat(quotaService.runningJobsTotalForTests()).isEqualTo(runningBefore);
            assertThat(quotaService.reservedCapacityForTests()).isEqualTo(capacityBefore);
            assertThat(quotaService.queuedJobsForClient(CLIENT_A)).isZero();

            quotaHold.get(0).release();
            assertThat(awaitStatus(quotaService, running.jobId(), JobStatus.COMPLETED)).isTrue();
        } finally {
            quotaHold.forEach(Gate::release);
            quotaService.shutdown();
        }

        // --- queue-full refusal ----------------------------------------------------------------
        GatedCryptoService fullCrypto = new GatedCryptoService();
        List<Gate> fullHold = fullCrypto.gate("hold-a", 1);
        BatchHashJobService fullService = newService(fullCrypto, 1, 1, 3, LEASE_SECONDS, 30L, 10, 0, 3, 1);
        try {
            BatchHashJobResponse running = fullService.submit(request("hold-a"), CLIENT_A);
            assertThat(fullHold.get(0).awaitEntered()).isTrue();
            BatchHashJobResponse parked = fullService.submit(request("second-a"), CLIENT_A);

            int runningBefore = fullService.runningJobsForClient(CLIENT_A);
            int capacityBefore = fullService.reservedCapacityForTests();
            int queuedBefore = fullService.queuedJobsForClient(CLIENT_A);
            BatchHashJobResponse runningBefore1 = fullService.getJob(running.jobId());
            BatchHashJobResponse parkedBefore = fullService.getJob(parked.jobId());
            assertThat(runningBefore).isEqualTo(1);
            assertThat(capacityBefore).isEqualTo(2); // worker-count 1 + queue-capacity 1
            assertThat(queuedBefore).isEqualTo(1);

            assertThatThrownBy(() -> fullService.submit(request("third-a"), CLIENT_A))
                    .isInstanceOf(JobQueueFullException.class);

            assertThat(fullService.getJob(running.jobId())).isEqualTo(runningBefore1);
            assertThat(fullService.getJob(parked.jobId())).isEqualTo(parkedBefore);
            assertThat(fullService.runningJobsForClient(CLIENT_A)).isEqualTo(runningBefore);
            assertThat(fullService.runningJobsTotalForTests()).isEqualTo(runningBefore);
            assertThat(fullService.reservedCapacityForTests()).isEqualTo(capacityBefore);
            assertThat(fullService.queuedJobsForClient(CLIENT_A)).isEqualTo(queuedBefore);

            fullHold.get(0).release();
            assertThat(awaitStatus(fullService, running.jobId(), JobStatus.COMPLETED)).isTrue();
            assertThat(awaitStatus(fullService, parked.jobId(), JobStatus.COMPLETED)).isTrue();
            assertThat(awaitCondition(() -> fullService.runningJobsTotalForTests() == 0)).isTrue();
            assertThat(awaitCondition(() -> fullService.reservedCapacityForTests() == 0)).isTrue();
        } finally {
            fullHold.forEach(Gate::release);
            fullService.shutdown();
        }
    }

    // ------------------------------------------------------------------------------------------
    // DOD-13: startup validation of the new property
    // ------------------------------------------------------------------------------------------

    @Test
    @DisplayName("startup validation rejects -1 and an above-quota cap, and accepts 0 and valid caps")
    void shouldValidateMaxRunningJobsPerClientAtStartup() {
        GatedCryptoService crypto = new GatedCryptoService();

        assertThatThrownBy(() -> newService(crypto, 1, 10, 3, LEASE_SECONDS, 30L, 5, 0, 3, -1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("utiltools.jobs.max-running-jobs-per-client");
        assertThatThrownBy(() -> newService(crypto, 1, 10, 3, LEASE_SECONDS, 30L, 2, 0, 3, 3))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("utiltools.jobs.max-running-jobs-per-client");

        // 0 (disabled) and any cap within the per-client quota are accepted.
        for (int accepted : new int[]{0, 1, 2}) {
            BatchHashJobService acceptedService = newService(crypto, 1, 10, 3, LEASE_SECONDS, 30L, 2, 0, 3, accepted);
            try {
                assertThat(maxRunningJobsPerClient(acceptedService)).isEqualTo(accepted);
            } finally {
                acceptedService.shutdown();
            }
        }
    }

    // ------------------------------------------------------------------------------------------
    // Fixtures
    // ------------------------------------------------------------------------------------------

    private static BatchHashRequest request(String... items) {
        return new BatchHashRequest("SHA-256", List.of(items), null, null);
    }

    private static BatchHashRequest request(int deadlineSeconds, String... items) {
        return new BatchHashRequest("SHA-256", List.of(items), null, null, deadlineSeconds);
    }

    private static BatchHashJobService newService(CryptoService crypto, int workers, int queueCapacity,
            int maxAttempts, long leaseSeconds, long graceSeconds, int maxActiveJobsPerClient,
            int maxAutoFailovers, int maxRedrives, int maxRunningJobsPerClient) {
        return newService(crypto, workers, queueCapacity, maxAttempts, leaseSeconds, graceSeconds,
                maxActiveJobsPerClient, maxAutoFailovers, maxRedrives, maxRunningJobsPerClient,
                Clock.systemUTC());
    }

    private static BatchHashJobService newService(CryptoService crypto, int workers, int queueCapacity,
            int maxAttempts, long leaseSeconds, long graceSeconds, int maxActiveJobsPerClient,
            int maxAutoFailovers, int maxRedrives, int maxRunningJobsPerClient, Clock clock) {
        return new BatchHashJobService(crypto, workers, queueCapacity, RETENTION_SECONDS, maxAttempts,
                leaseSeconds, IDLE_REAPER_INTERVAL_MS, graceSeconds, maxActiveJobsPerClient,
                DEFAULT_DEADLINE_SECONDS, MAX_RETAINED_JOBS, maxAutoFailovers, maxRedrives,
                maxRunningJobsPerClient, clock);
    }

    private boolean awaitStatus(String jobId, JobStatus expected) {
        return awaitStatus(service, jobId, expected);
    }

    private static boolean awaitStatus(BatchHashJobService target, String jobId, JobStatus expected) {
        return awaitCondition(() -> target.getJob(jobId).status() == expected);
    }

    private static boolean awaitCondition(BooleanSupplier condition) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WAIT_MILLIS);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return true;
            }
            try {
                Thread.sleep(2L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return condition.getAsBoolean();
    }

    /** True when {@code sample} reports {@code expected} on every poll for the whole window. */
    private static boolean awaitStable(IntSupplier sample, int expected, long millis) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
        while (System.nanoTime() < deadline) {
            if (sample.getAsInt() != expected) {
                return false;
            }
            try {
                Thread.sleep(5L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return sample.getAsInt() == expected;
    }

    private static Thread dispatcherThread(BatchHashJobService target) {
        return (Thread) field(target, "dispatcher");
    }

    private static int maxRunningJobsPerClient(BatchHashJobService target) {
        return (Integer) field(target, "maxRunningJobsPerClient");
    }

    /** CPU time burned by the dispatcher thread, or -1 when the JVM does not measure it. */
    private static long dispatcherCpuNanos(BatchHashJobService target) {
        ThreadMXBean bean = ManagementFactory.getThreadMXBean();
        if (!bean.isThreadCpuTimeSupported() || !bean.isThreadCpuTimeEnabled()) {
            return -1L;
        }
        long cpu = bean.getThreadCpuTime(dispatcherThread(target).threadId());
        return cpu < 0 ? -1L : cpu;
    }

    private static Object field(Object target, String name) {
        try {
            Field field = target.getClass().getDeclaredField(name);
            field.setAccessible(true);
            return field.get(target);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("cannot read " + name, e);
        }
    }

    /** One blocking gate: the parked hash call enters it, waits, and reports when it has left. */
    private static final class Gate {

        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch released = new CountDownLatch(1);
        private final CountDownLatch exited = new CountDownLatch(1);

        boolean awaitEntered() {
            return await(entered);
        }

        boolean awaitExited() {
            return await(exited);
        }

        void release() {
            released.countDown();
        }

        private void awaitReleased() {
            // A drain's interrupt must not abandon the gate: the parked call stays parked until the
            // test releases it, which is what makes the forced-shutdown rollback observable.
            while (true) {
                try {
                    released.await();
                    return;
                } catch (InterruptedException ignored) {
                    // keep waiting: the test owns the release
                }
            }
        }

        private static boolean await(CountDownLatch latch) {
            try {
                return latch.await(WAIT_MILLIS, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
    }

    /**
     * Crypto stub whose per-item invocations can be gated (blocked inside {@code hash}), failed
     * individually (a per-item failure) or failed as a whole attempt (an {@link AssertionError},
     * which escapes the per-item catch and fails the attempt), so the dispatcher's slot accounting
     * is exercised on every path.
     */
    private static final class GatedCryptoService extends CryptoService {

        private final Map<String, Deque<Gate>> gates = new ConcurrentHashMap<>();
        private final Map<String, AtomicInteger> wholeAttemptFaults = new ConcurrentHashMap<>();
        private final Map<String, AtomicInteger> itemFaults = new ConcurrentHashMap<>();
        private final Map<String, AtomicInteger> invocations = new ConcurrentHashMap<>();
        private volatile long hashDelayMillis;

        /** Reserves the next {@code calls} invocations of {@code item} behind returned gates. */
        List<Gate> gate(String item, int calls) {
            Deque<Gate> queue = gates.computeIfAbsent(item, key -> new ConcurrentLinkedDeque<>());
            List<Gate> reserved = new ArrayList<>();
            for (int i = 0; i < calls; i++) {
                Gate gate = new Gate();
                queue.addLast(gate);
                reserved.add(gate);
            }
            return reserved;
        }

        void failWholeAttempts(String item, int calls) {
            wholeAttemptFaults.put(item, new AtomicInteger(calls));
        }

        void failItems(String item, int calls) {
            itemFaults.put(item, new AtomicInteger(calls));
        }

        void setHashDelayMillis(long millis) {
            this.hashDelayMillis = millis;
        }

        @Override
        public HashResponse hash(HashRequest request) {
            String content = request.content();
            invocations.computeIfAbsent(content, key -> new AtomicInteger()).incrementAndGet();
            Gate gate = pollGate(content);
            try {
                if (gate != null) {
                    gate.entered.countDown();
                    gate.awaitReleased();
                }
                if (consume(wholeAttemptFaults, content)) {
                    throw new AssertionError("injected whole-attempt fault for " + content);
                }
                if (consume(itemFaults, content)) {
                    throw new IllegalStateException("injected item failure for " + content);
                }
                long delay = hashDelayMillis;
                if (delay > 0) {
                    try {
                        Thread.sleep(delay);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                return super.hash(request);
            } finally {
                if (gate != null) {
                    gate.exited.countDown();
                }
            }
        }

        private Gate pollGate(String content) {
            Deque<Gate> queue = gates.get(content);
            return queue == null ? null : queue.pollFirst();
        }

        private static boolean consume(Map<String, AtomicInteger> budget, String content) {
            AtomicInteger remaining = budget.get(content);
            if (remaining == null) {
                return false;
            }
            return remaining.getAndUpdate(value -> value > 0 ? value - 1 : 0) > 0;
        }
    }
}
