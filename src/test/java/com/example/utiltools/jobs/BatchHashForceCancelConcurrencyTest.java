package com.example.utiltools.jobs;

import com.example.utiltools.audit.model.AuditEntry;
import com.example.utiltools.audit.model.JournalState;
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
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * DOD-07 / REQ-02, REQ-05: the operator force-cancel route, the lease reaper and the wedged worker's
 * own checkpoint all reach the same single-winner {@code CANCELLING -> CANCELLED} writer
 * ({@code finalizeCancelledLocked}). This test races all three of them onto one attempt, repeated over
 * several rounds so the winner varies, and asserts the observable outcome is identical whichever
 * writer got there first: one {@code CANCELLED} attempt, one closed {@code BATCH_HASH} journal entry,
 * at most one force-cancel log row, and the quota / reserved-capacity / running-slot counters released
 * exactly once - never below the baseline they had before the attempt.
 */
class BatchHashForceCancelConcurrencyTest {

    private static final Instant LEASE_START = Instant.parse("2026-01-01T00:00:00Z");
    private static final long LEASE_SECONDS = 30;
    private static final long TIMEOUT_SECONDS = 10;
    private static final int ROUNDS = 12;
    private static final String CLIENT = "203.0.113.77";
    private static final String REASON = "operator force-cancel of a wedged worker";

    private BatchHashJobService service;
    private ExecutorService racers;

    @AfterEach
    void tearDown() {
        if (racers != null) {
            racers.shutdownNow();
        }
        if (service != null) {
            service.shutdown();
        }
    }

    @Test
    @DisplayName("force-cancel race - operator, reaper and returning worker terminalize once and release once")
    void shouldTerminalizeOnceAndReleaseOnceWhenForceCancelRacesWorkerAndReaper() throws Exception {
        AuditJournalService journal = newJournal();
        MutableJobClock clock = new MutableJobClock(LEASE_START);
        List<String> gated = new ArrayList<>();
        for (int round = 1; round <= ROUNDS; round++) {
            gated.add("stall-" + round);
        }
        GatedCryptoService crypto = new GatedCryptoService(gated);
        // One worker thread: the racing attempt owns it until the gate opens, so the marker job can
        // only run after that attempt's worker has run past every one of its checkpoints.
        service = new BatchHashJobService(crypto, 1, 10, 300, 3, LEASE_SECONDS, 5000, 2, clock, journal);
        racers = Executors.newFixedThreadPool(3);

        // The pre-attempt floor: a racing terminal write must hand every counter back to these values
        // and a duplicated release would push one of them below it.
        assertThat(counters()).containsExactly(0, 0, 0, 0);

        for (int round = 1; round <= ROUNDS; round++) {
            String item = "stall-" + round;
            BatchHashJobResponse accepted = service.submit(
                    new BatchHashRequest("SHA-256", List.of(item, "tail-" + round), null, null), CLIENT);
            assertThat(crypto.awaitEntered(item)).isTrue(); // the worker is wedged inside hash(item)
            assertThat(awaitStatus(accepted.jobId(), JobStatus.RUNNING).attempt()).isEqualTo(1);
            assertThat(service.cancel(accepted.jobId()).status()).isEqualTo(JobStatus.CANCELLING);
            // The lease the wedged worker left behind lapses, which is what puts the reaper into the
            // same race as the operator route and the worker's own checkpoint.
            clock.advanceSeconds(LEASE_SECONDS);

            CyclicBarrier gate = new CyclicBarrier(3);
            AtomicReference<Throwable> operatorFailure = new AtomicReference<>();
            AtomicInteger reaped = new AtomicInteger();
            Future<?> operator = racers.submit(() -> {
                gate.await();
                try {
                    service.forceCancel(accepted.jobId(), 1, REASON);
                } catch (Throwable t) {
                    operatorFailure.set(t);
                }
                return null;
            });
            Future<?> reaper = racers.submit(() -> {
                gate.await();
                reaped.set(service.reapExpiredExecutions(clock.instant()));
                return null;
            });
            Future<?> worker = racers.submit(() -> {
                gate.await();
                crypto.unblock(item); // the wedged worker resumes on the service's own pool thread
                return null;
            });
            for (Future<?> racer : List.of(operator, reaper, worker)) {
                racer.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            }

            BatchHashJobResponse settled = awaitStatus(accepted.jobId(), JobStatus.CANCELLED);
            assertThat(operatorFailure.get()).isNull(); // the route never fails, it either wins or sees CANCELLED
            assertThat(reaped.get()).isBetween(0, 1); // the reaper either won or found nothing left to settle

            // A marker job flushes the single worker thread: once the marker completes, the racing
            // attempt's worker has taken its late outcome as far as it will ever get.
            BatchHashJobResponse marker = service.submit(
                    new BatchHashRequest("SHA-256", List.of("marker-" + round), null, null), CLIENT);
            assertThat(awaitStatus(marker.jobId(), JobStatus.COMPLETED).results()).hasSize(1);
            awaitCountersBaseline();

            BatchHashJobResponse finalSnapshot = service.getJob(accepted.jobId());
            assertThat(finalSnapshot).isEqualTo(settled); // the late worker published nothing
            assertThat(finalSnapshot.status()).isEqualTo(JobStatus.CANCELLED);
            assertThat(finalSnapshot.attempt()).isEqualTo(1);
            assertThat(finalSnapshot.error()).isNull();
            assertThat(finalSnapshot.results()).isNull();
            assertThat(finalSnapshot.completedItems()).isZero();
            assertThat(finalSnapshot.executionLeaseExpiresAt()).isNull();
            // One CANCELLED attempt hit, and no second attempt of either colour.
            assertThat(finalSnapshot.attempts()).hasSize(1);
            assertThat(finalSnapshot.attempts().get(0).status()).isEqualTo(JobStatus.CANCELLED);
            assertThat(finalSnapshot.attempts().get(0).error()).isNull();

            // One closed BATCH_HASH journal entry, whatever the winner was.
            List<AuditEntry> entries = batchHashEntries(journal, accepted.jobId());
            assertThat(entries).hasSize(1);
            assertThat(entries.get(0).state()).isEqualTo(JournalState.SUCCEEDED);
            assertThat(entries.get(0).result().path("outcome").asText()).isEqualTo("CANCELLED");

            // At most one force-cancel row: the route appends only when it performed the transition.
            List<JobForceCancelRecord> rows = service.forceCancelLog(100).stream()
                    .filter(row -> row.jobId().equals(accepted.jobId()))
                    .toList();
            assertThat(rows).hasSizeLessThanOrEqualTo(1);
            if (rows.size() == 1) {
                JobForceCancelRecord row = rows.get(0);
                assertThat(row.attempt()).isEqualTo(1);
                assertThat(row.previousStatus()).isEqualTo(JobStatus.CANCELLING);
                assertThat(row.status()).isEqualTo(JobStatus.CANCELLED);
                assertThat(row.reason()).isEqualTo(REASON);
                assertThat(row.forcedAt()).isEqualTo(finalSnapshot.completedAt());
            }
            // One row per round at most, so the log can never hold more rows than rounds run.
            assertThat(service.forceCancelLog(100)).hasSizeLessThanOrEqualTo(round);

            // Nothing is left to settle, and the counters are still exactly at the pre-attempt floor.
            assertThat(service.reapExpiredExecutions(clock.instant())).isZero();
            assertThat(counters()).containsExactly(0, 0, 0, 0);
        }
    }

    /** The four observable counters that a duplicated or lost release would move: active, reserved, running, total. */
    private List<Integer> counters() {
        return List.of(
                service.activeJobsForClient(CLIENT),
                service.reservedCapacityForTests(),
                service.runningJobsForClient(CLIENT),
                service.runningJobsTotalForTests());
    }

    /** Waits for the counters to be handed back: the terminal write releases them after its monitor block. */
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

    private BatchHashJobResponse awaitStatus(String jobId, JobStatus expected) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
        while (System.nanoTime() < deadline) {
            BatchHashJobResponse snapshot = service.getJob(jobId);
            if (snapshot.status() == expected) {
                return snapshot;
            }
            Thread.sleep(10);
        }
        throw new AssertionError("job " + jobId + " did not reach " + expected + "; last=" + service.getJob(jobId));
    }

    private static AuditJournalService newJournal() {
        return new AuditJournalService(new ObjectMapper(), 200, 65536, 300L);
    }

    private static List<AuditEntry> batchHashEntries(AuditJournalService journal, String jobId) {
        return new ArrayList<>(journal.list(500, null).stream()
                .filter(entry -> entry.operation() == OperationType.BATCH_HASH)
                .filter(entry -> entry.request() != null && jobId.equals(entry.request().path("jobId").asText()))
                .toList());
    }

    /**
     * A {@link CryptoService} whose gated items block inside {@code hash} until released, so a worker
     * can be held mid-batch while the operator route and the reaper race it.
     */
    private static final class GatedCryptoService extends CryptoService {

        private final Map<String, Gate> gates = new ConcurrentHashMap<>();

        /** Gates are armed up front: the worker may reach {@code hash} before the test observes it. */
        private GatedCryptoService(List<String> gatedItems) {
            for (String item : gatedItems) {
                gates.put(item, new Gate());
            }
        }

        private Gate gate(String item) {
            return gates.computeIfAbsent(item, key -> new Gate());
        }

        private boolean awaitEntered(String item) throws InterruptedException {
            return gate(item).entered.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        }

        private void unblock(String item) {
            gate(item).released.countDown();
        }

        @Override
        public HashResponse hash(HashRequest request) {
            Gate gate = gates.get(request.content());
            if (gate != null) {
                gate.entered.countDown();
                try {
                    gate.released.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return super.hash(request);
        }

        private static final class Gate {
            private final CountDownLatch entered = new CountDownLatch(1);
            private final CountDownLatch released = new CountDownLatch(1);
        }
    }
}
