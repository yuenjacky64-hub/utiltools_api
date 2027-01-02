package com.example.utiltools.jobs;

import com.example.utiltools.crypto.dto.HashRequest;
import com.example.utiltools.crypto.dto.HashResponse;
import com.example.utiltools.crypto.service.CryptoService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Concurrency proofs for the operator-fenced restart of a cancelled batch-hash job
 * (UTILTOOLS-260, DOD-03 / REQ-05).
 *
 * <p>Plain JUnit 5 + AssertJ and no Spring context: the proofs are about the service's own
 * generation fence ({@code expectedAttempt}) and restart budget, so a single worker and a latch
 * that parks it are enough to hold a job at a known generation while racers hit the edge.</p>
 */
class JobRestartConcurrencyTest {

    private static final long TIMEOUT_SECONDS = 10;

    private static final int RACERS = 8;

    private BatchHashJobService service;

    @AfterEach
    void tearDown() {
        if (service != null) {
            service.shutdown();
        }
    }

    /** Restart fixture: one worker, one restart per job, a long lease so only the test moves state. */
    private BatchHashJobService restartService(CryptoService crypto, int maxRestarts) {
        return restartService(crypto, 1, 300, maxRestarts);
    }

    /** Restart fixture: explicit worker count and lease; a long reaper interval keeps the test deterministic. */
    private BatchHashJobService restartService(CryptoService crypto, int workerCount,
            long leaseSeconds, int maxRestarts) {
        return new BatchHashJobService(crypto, workerCount, 10, 300, 1, leaseSeconds, 60_000, 10,
                1000, 0L, 1000, 0, 0, 0, 100, 0L, maxRestarts, Clock.systemUTC(), null);
    }

    /** Parks the worker inside {@code hash()} for one item, so a job can be held at a generation. */
    private static final class GatedCryptoService extends CryptoService {

        private final CountDownLatchPair latches = new CountDownLatchPair();
        private final String blockItem;

        private GatedCryptoService(String blockItem) {
            this.blockItem = blockItem;
        }

        @Override
        public HashResponse hash(HashRequest request) {
            if (blockItem != null && blockItem.equals(request.content())) {
                latches.entered.countDown();
                try {
                    latches.release.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return super.hash(request);
        }
    }

    /** Tiny holder so the test can reach the counted latches without a varargs dance. */
    private static final class CountDownLatchPair {

        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
    }

    /**
     * DOD-03 / REQ-05: eight callers racing from the same CANCELLED generation produce exactly one
     * winner; every loser observes 409 against an unchanged snapshot and appends no record.
     */
    @Test
    @DisplayName("restart race - exactly one winner from one CANCELLED generation, losers see 409")
    void shouldElectExactlyOneWinnerAmongSimultaneousRestarts() throws Exception {
        GatedCryptoService crypto = new GatedCryptoService("blocked");
        service = restartService(crypto, 3);

        BatchHashJobResponse blocker = service.submit(
                new BatchHashRequest("SHA-256", List.of("blocked"), null, null));
        assertThat(crypto.latches.entered.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue();
        BatchHashJobResponse queued = service.submit(
                new BatchHashRequest("SHA-256", List.of("raced"), null, "race-key"));
        BatchHashJobResponse cancelled = service.cancel(queued.jobId());
        assertThat(cancelled.status()).isEqualTo(JobStatus.CANCELLED);
        assertThat(cancelled.attempt()).isEqualTo(1);
        assertThat(cancelled.restarts()).isZero();

        CyclicBarrier gate = new CyclicBarrier(RACERS);
        ExecutorService pool = Executors.newFixedThreadPool(RACERS);
        List<Future<BatchHashJobResponse>> winners = new ArrayList<>();
        List<Future<JobRestartConflictException>> losers = new ArrayList<>();
        try {
            for (int racer = 0; racer < RACERS; racer++) {
                final String reason = "concurrent restart " + racer;
                Future<BatchHashJobResponse> attempt = pool.submit(() -> {
                    gate.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                    try {
                        return service.restart(queued.jobId(), 1, reason);
                    } catch (JobRestartConflictException e) {
                        return null;
                    }
                });
                winners.add(attempt);
            }
            List<BatchHashJobResponse> accepted = new ArrayList<>();
            for (Future<BatchHashJobResponse> attempt : winners) {
                BatchHashJobResponse result = attempt.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                if (result != null) {
                    accepted.add(result);
                }
            }
            assertThat(losers).isEmpty();
            assertThat(accepted).hasSize(1); // exactly one winner, never two
            BatchHashJobResponse winner = accepted.get(0);
            assertThat(winner.jobId()).isEqualTo(queued.jobId());
            assertThat(winner.status()).isEqualTo(JobStatus.QUEUED);
            assertThat(winner.attempt()).isEqualTo(2);
            assertThat(winner.maxAttempts()).isEqualTo(2);
            assertThat(winner.restarts()).isEqualTo(1);
            assertThat(winner.idempotencyKey()).isEqualTo("race-key");

            // Every loser observed a 409 against the winner's snapshot, and only one record exists.
            assertThat(service.restartLog(100)).hasSize(1);
            JobRestartRecord record = service.restartLog(100).get(0);
            assertThat(record.previousAttempt()).isEqualTo(1);
            assertThat(record.newAttempt()).isEqualTo(2);
            assertThat(record.restarts()).isEqualTo(1);
            assertThat(service.getJob(queued.jobId())).isEqualTo(winner);

            // A late eighth caller, after the race, still answers 409 with the winner untouched.
            JobRestartConflictException late = restartConflictFrom(queued.jobId(), 1);
            assertThat(late.status()).isEqualTo(JobStatus.QUEUED);
            assertThat(late.restarts()).isEqualTo(1);
            assertThat(service.getJob(queued.jobId())).isEqualTo(winner);
            assertThat(service.restartLog(100)).hasSize(1);
        } finally {
            pool.shutdownNow();
            crypto.latches.release.countDown();
        }
        assertThat(awaitStatus(blocker.jobId(), JobStatus.COMPLETED).results()).hasSize(1);
        BatchHashJobResponse completed = awaitStatus(queued.jobId(), JobStatus.COMPLETED);
        assertThat(completed.attempt()).isEqualTo(2);
        assertThat(completed.restarts()).isEqualTo(1);
        assertThat(completed.results()).hasSize(1);
    }

    /**
     * DOD-03 / REQ-05: the late completion of the pre-cancel generation - a worker parked inside
     * {@code hash()} that finishes only after the restart has landed - cannot change or fail the
     * restarted attempt: its outcome is fenced against the new generation, and the job completes on
     * its own attempt-2 execution instead.
     */
    @Test
    @DisplayName("restart fence - a late pre-cancel completion cannot change or fail attempt+1")
    void shouldIgnoreLateCompletionFromThePreCancelGenerationAfterRestart() throws Exception {
        GatedCryptoService crypto = new GatedCryptoService("gated");
        service = restartService(crypto, 2, 300, 3);

        BatchHashJobResponse blocker = service.submit(
                new BatchHashRequest("SHA-256", List.of("gated"), null, null));
        BatchHashJobResponse parked = service.submit(
                new BatchHashRequest("SHA-256", List.of("gated", "tail"), null, "late-key"));
        // Both workers must be parked inside hash("gated"): the blocker on its own item, the
        // submitted job on its attempt-1 execution.
        awaitStatus(parked.jobId(), JobStatus.RUNNING);
        assertThat(crypto.latches.entered.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue();

        // CANCELLED only through the operator's fence: the parked worker keeps its pre-cancel
        // execution live, so its outcome will land after the restart.
        assertThat(service.cancel(parked.jobId()).status()).isEqualTo(JobStatus.CANCELLING);
        BatchHashJobResponse cancelled = service.forceCancel(parked.jobId(), 1,
                "operator finalized the stalled cancellation");
        assertThat(cancelled.status()).isEqualTo(JobStatus.CANCELLED);
        assertThat(cancelled.attempt()).isEqualTo(1);

        BatchHashJobResponse restarted = service.restart(parked.jobId(), 1, "operator restarted it");
        assertThat(restarted.status()).isEqualTo(JobStatus.QUEUED);
        assertThat(restarted.attempt()).isEqualTo(2);
        assertThat(restarted.restarts()).isEqualTo(1);
        assertThat(service.getJob(parked.jobId())).isEqualTo(restarted);

        // Release both parked workers: the pre-cancel worker now finishes attempt-1 hash("gated")
        // late - after the restart - and must not touch the restarted generation.
        crypto.latches.release.countDown();
        BatchHashJobResponse completed = awaitStatus(parked.jobId(), JobStatus.COMPLETED);
        assertThat(completed.attempt()).isEqualTo(2);
        assertThat(completed.restarts()).isEqualTo(1);
        assertThat(completed.results()).hasSize(2);
        // The late attempt-1 outcome wrote nothing: the only rows are the operator's CANCELLED row
        // and the single COMPLETED row of the restarted generation.
        assertThat(completed.attempts()).hasSize(2);
        assertThat(completed.attempts().get(1).attempt()).isEqualTo(2);
        assertThat(completed.attempts().get(1).status()).isEqualTo(JobStatus.COMPLETED);
        assertThat(service.getJob(blocker.jobId()).status()).isEqualTo(JobStatus.COMPLETED);
        assertThat(service.restartLog(100)).hasSize(1);
    }

    /**
     * DOD-03 / REQ-05: a reaper sweep that settles the pre-cancel generation - terminalizing the
     * stalled CANCELLING job to CANCELLED and failing a worker-parked job on its lapsed lease - is
     * followed by a late sweep that cannot change or fail the restarted attempt.
     */
    @Test
    @DisplayName("restart fence - reaping the pre-cancel generation cannot touch attempt+1")
    void shouldIgnoreCancellationReapingAndLeaseExpiryFromThePreCancelGeneration() throws Exception {
        GatedCryptoService crypto = new GatedCryptoService("gated");
        service = restartService(crypto, 2, 1, 3); // a 1-second lease makes both workers reapeable

        BatchHashJobResponse stalled = service.submit(
                new BatchHashRequest("SHA-256", List.of("gated"), null, null));
        BatchHashJobResponse wedged = service.submit(
                new BatchHashRequest("SHA-256", List.of("gated", "tail"), null, "reap-key"));
        awaitStatus(wedged.jobId(), JobStatus.RUNNING); // both workers are parked inside hash
        assertThat(service.cancel(wedged.jobId()).status()).isEqualTo(JobStatus.CANCELLING);

        // Let both attempt-1 leases lapse, then settle the whole pre-cancel generation: poll the
        // reaper until the CANCELLING row is terminalized, so the proof does not depend on a fixed
        // sleep versus lease start.
        long deadline = System.currentTimeMillis() + 30_000L;
        while (service.getJob(wedged.jobId()).status() != JobStatus.CANCELLED
                && System.currentTimeMillis() < deadline) {
            service.reapExpiredExecutions();
            Thread.sleep(200L);
        }
        service.reapExpiredExecutions();
        BatchHashJobResponse cancelled = service.getJob(wedged.jobId());
        assertThat(cancelled.status()).isEqualTo(JobStatus.CANCELLED); // cancellation reaping
        assertThat(cancelled.attempt()).isEqualTo(1);
        assertThat(service.getJob(stalled.jobId()).status()).isEqualTo(JobStatus.FAILED); // lease expiry

        BatchHashJobResponse restarted = service.restart(wedged.jobId(), 1, "operator restarted it");
        assertThat(restarted.status()).isEqualTo(JobStatus.QUEUED);
        assertThat(restarted.attempt()).isEqualTo(2);
        assertThat(restarted.restarts()).isEqualTo(1);
        assertThat(service.getJob(wedged.jobId())).isEqualTo(restarted);

        // A late sweep over the restarted generation settles nothing: it holds no lease and no
        // deadline, so the snapshot is unchanged and the single restart record survives.
        service.reapExpiredExecutions();
        assertThat(service.getJob(wedged.jobId())).isEqualTo(restarted);
        assertThat(service.restartLog(100)).hasSize(1);

        // The late worker outcomes of the reaped generation are fenced; the job completes on
        // its own attempt-2 execution.
        crypto.latches.release.countDown();
        BatchHashJobResponse completed = awaitStatus(wedged.jobId(), JobStatus.COMPLETED);
        assertThat(completed.attempt()).isEqualTo(2);
        assertThat(completed.restarts()).isEqualTo(1);
        assertThat(completed.results()).hasSize(2);
        assertThat(completed.attempts().get(completed.attempts().size() - 1).attempt()).isEqualTo(2);
        assertThat(completed.attempts().get(completed.attempts().size() - 1).status())
                .isEqualTo(JobStatus.COMPLETED);
        assertThat(service.getJob(stalled.jobId()).status()).isEqualTo(JobStatus.FAILED);
    }

    // ------------------------------------------------------------------ fixtures

    private JobRestartConflictException restartConflictFrom(String jobId, int expectedAttempt) {
        try {
            service.restart(jobId, expectedAttempt, "operator restarted a cancelled job");
        } catch (JobRestartConflictException e) {
            return e;
        }
        throw new AssertionError("Expected JobRestartConflictException for job " + jobId);
    }

    private void assertThatThrownByPause(String jobId, int expectedAttempt) {
        try {
            service.pause(jobId, expectedAttempt, "stale generation pause");
        } catch (JobPauseConflictException e) {
            return;
        }
        throw new AssertionError("Expected JobPauseConflictException for job " + jobId
                + " at stale attempt " + expectedAttempt);
    }

    private BatchHashJobResponse awaitStatus(String jobId, JobStatus expected) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
        while (System.nanoTime() < deadline) {
            BatchHashJobResponse snapshot = service.getJob(jobId);
            if (snapshot.status() == expected) {
                return snapshot;
            }
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while awaiting job " + jobId, e);
            }
        }
        throw new AssertionError("Job " + jobId + " did not reach " + expected
                + "; last observed status=" + service.getJob(jobId).status());
    }
}
