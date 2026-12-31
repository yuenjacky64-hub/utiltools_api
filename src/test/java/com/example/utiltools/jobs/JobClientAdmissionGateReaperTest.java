package com.example.utiltools.jobs;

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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Reaper behaviour while one <em>per-client</em> job admission gate is closed (REQ-04, REQ-05,
 * DOD-04).
 *
 * <p>A closed per-client gate suppresses only the <em>failover</em> arm of the lapsed-lease path for
 * that client: the lapsed attempt is still settled exactly once as {@code FAILED /
 * EXECUTION_LEASE_EXPIRED}, with no attempt increment, no {@code autoFailovers} increment, no
 * requeue and exactly one quota, capacity and running-slot release. Another client's lapsed lease
 * keeps failing over in the same pass, already-admitted jobs of the gated client keep hashing and
 * completing (drain, never drop), and resuming the gate re-enables failover for that client
 * alone.</p>
 */
class JobClientAdmissionGateReaperTest {

    private static final long TIMEOUT_SECONDS = 10;
    private static final Instant START = Instant.parse("2026-01-01T00:00:00Z");
    private static final long LEASE_SECONDS = 30;
    private static final long RETENTION_SECONDS = 300;
    private static final int MAX_ATTEMPTS = 3;
    private static final int MAX_AUTO_FAILOVERS = 2;
    private static final String CLIENT_A = "198.51.100.61";
    private static final String CLIENT_B = "203.0.113.62";
    private static final String REASON = "isolate noisy client hashing";

    private BatchHashJobService service;
    private LeaseCryptoService crypto;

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
     * DOD-04 (REQ-05): a lapsed execution lease on a gated client's job becomes {@code FAILED /
     * EXECUTION_LEASE_EXPIRED} exactly once with no auto-failover, no attempt increment and exactly
     * one quota/capacity/running-slot release; a second pass reaps nothing and the stalled worker
     * cannot overwrite the terminal row.
     */
    @Test
    @DisplayName("REQ-05/DOD-04: a lapsed lease of a gated client terminalizes without failover exactly once")
    void lapsedLeaseOfGatedClientTerminalizesWithoutFailover() throws Exception {
        crypto = new LeaseCryptoService();
        crypto.armGate("wedge", 1);
        MutableJobClock clock = new MutableJobClock(START);
        service = newService(crypto, clock, journal());

        // The selector job the operator names: a finished row of the client to be gated.
        String selector = awaitStatus(
                service.submit(request(List.of("selector")), CLIENT_A).jobId(),
                JobStatus.COMPLETED).jobId();
        awaitActiveJobs(CLIENT_A, 0);

        BatchHashJobResponse submitted = service.submit(request(List.of("wedge", "tail")), CLIENT_A);
        assertThat(crypto.awaitEntered("wedge")).isTrue();
        BatchHashJobResponse running = service.getJob(submitted.jobId());
        assertThat(running.status()).isEqualTo(JobStatus.RUNNING);
        assertThat(running.attempt()).isEqualTo(1);
        assertThat(running.autoFailovers()).isZero();
        assertThat(running.executionLeaseExpiresAt()).isEqualTo(START.plusSeconds(LEASE_SECONDS));
        assertThat(service.runningJobsTotalForTests()).isEqualTo(1);
        assertThat(service.activeJobsForClient(CLIENT_A)).isEqualTo(1);
        assertThat(service.reservedCapacityForTests()).isEqualTo(1);

        // The lease lapses while this client's own gate is closed.
        clock.advanceSeconds(LEASE_SECONDS + 1);
        JobClientAdmissionGateResponse gate =
                service.suspendClientAdmission(selector, REASON);
        assertThat(gate.suspended()).isTrue();
        assertThat(gate.jobId()).isEqualTo(selector);
        Instant reapedAt = clock.instant();

        assertThat(service.reapExpiredExecutions(reapedAt)).isEqualTo(1);

        BatchHashJobResponse terminal = service.getJob(submitted.jobId());
        assertThat(terminal.status()).isEqualTo(JobStatus.FAILED);
        assertThat(terminal.error()).isEqualTo(BatchHashJobService.EXECUTION_LEASE_EXPIRED);
        assertThat(terminal.attempt()).isEqualTo(1); // no failover attempt was started
        assertThat(terminal.attempts()).hasSize(1);
        assertThat(terminal.attempts().get(0).status()).isEqualTo(JobStatus.FAILED);
        assertThat(terminal.autoFailovers()).isZero(); // the failover budget was not spent
        assertThat(terminal.completedAt()).isEqualTo(reapedAt);
        assertThat(terminal.results()).isNull();
        assertThat(terminal.executionLeaseExpiresAt()).isNull();
        assertThat(terminal.lastHeartbeatAt()).isNull();

        // No requeue, and exactly one release of quota, capacity and running slot.
        assertThat(service.listJobs(JobStatus.QUEUED, 100)).isEmpty();
        awaitNoReservations();
        awaitActiveJobs(CLIENT_A, 0);

        // A second pass reaps nothing and every counter stays at zero: no double release.
        clock.advanceSeconds(LEASE_SECONDS + 1);
        assertThat(service.reapExpiredExecutions(clock.instant())).isZero();
        assertThat(service.getJob(submitted.jobId())).isEqualTo(terminal);
        awaitActiveJobs(CLIENT_A, 0);
        assertThat(service.reservedCapacityForTests()).isZero();
        assertThat(service.runningJobsTotalForTests()).isZero();

        // The stalled worker returns after the terminalization and cannot overwrite the row.
        crypto.unblock("wedge");
        awaitReturned("wedge", 1);
        BatchHashJobResponse afterLateWorker = service.getJob(submitted.jobId());
        assertThat(afterLateWorker.status()).isEqualTo(JobStatus.FAILED);
        assertThat(afterLateWorker.error()).isEqualTo(BatchHashJobService.EXECUTION_LEASE_EXPIRED);
        assertThat(afterLateWorker.attempt()).isEqualTo(1);
        assertThat(afterLateWorker.autoFailovers()).isZero();
        awaitActiveJobs(CLIENT_A, 0);
        assertThat(service.reservedCapacityForTests()).isZero();
        assertThat(service.runningJobsTotalForTests()).isZero();
        assertThat(service.listJobs(JobStatus.QUEUED, 100)).isEmpty();

        // Resume re-enables failover for this client only.
        mockResume(gate.suspensionId());
        crypto.armGate("wedge2", 2); // the second attempt re-enters the same gate
        BatchHashJobResponse resumed = service.submit(request(List.of("wedge2")), CLIENT_A);
        assertThat(crypto.awaitEntered("wedge2")).isTrue();
        clock.advanceSeconds(LEASE_SECONDS + 1);
        assertThat(service.reapExpiredExecutions(clock.instant())).isEqualTo(1);
        BatchHashJobResponse failedOver = awaitAttempt(resumed.jobId(), 2);
        assertThat(failedOver.status()).isEqualTo(JobStatus.RUNNING);
        assertThat(failedOver.attempt()).isEqualTo(2);
        assertThat(failedOver.autoFailovers()).isEqualTo(1);
        assertThat(failedOver.error()).isNull();
        crypto.unblock("wedge2");
        assertThat(awaitStatus(resumed.jobId(), JobStatus.COMPLETED).attempt()).isEqualTo(2);
    }

    /**
     * DOD-04 (REQ-04, REQ-05): in one reaper pass a gated client's lapsed attempt terminalizes
     * without failover while an ungated client's lapsed attempt still fails over, and an
     * already-admitted job of the gated client keeps hashing and completes (drain, never drop).
     */
    @Test
    @DisplayName("REQ-04/REQ-05/DOD-04: one reaper pass terminalizes the gated client only and lets its admitted job drain")
    void gatedClientLeaseTerminalizesWhileAnotherClientFailsOverAndAdmittedJobDrains()
            throws Exception {
        crypto = new LeaseCryptoService();
        MutableJobClock clock = new MutableJobClock(START);
        service = newService(crypto, clock, journal());

        String selector = awaitStatus(
                service.submit(request(List.of("selector")), CLIENT_A).jobId(),
                JobStatus.COMPLETED).jobId();

        // Two attempts that will lapse, one per client, held inside hash() by both wedges.
        crypto.armGate("wedge-gated", 1);
        crypto.armGate("wedge-other", 2); // the failover attempt re-enters the same gate
        BatchHashJobResponse gatedJob =
                service.submit(request(List.of("wedge-gated")), CLIENT_A);
        assertThat(crypto.awaitEntered("wedge-gated")).isTrue();
        BatchHashJobResponse otherJob = service.submit(request(List.of("wedge-other")), CLIENT_B);
        assertThat(crypto.awaitEntered("wedge-other")).isTrue();

        // The two leases lapse; a third, freshly admitted job of the gated client is still inside
        // its own lease window when the gate closes and the pass runs.
        clock.advanceSeconds(LEASE_SECONDS + 1);
        crypto.armGate("drain", 1);
        BatchHashJobResponse drainingJob = service.submit(request(List.of("drain")), CLIENT_A);
        assertThat(crypto.awaitEntered("drain")).isTrue();
        assertThat(service.getJob(drainingJob.jobId()).executionLeaseExpiresAt())
                .isEqualTo(clock.instant().plusSeconds(LEASE_SECONDS));
        assertThat(service.runningJobsTotalForTests()).isEqualTo(3);
        assertThat(service.activeJobsForClient(CLIENT_A)).isEqualTo(2);
        assertThat(service.activeJobsForClient(CLIENT_B)).isEqualTo(1);

        // Only CLIENT_A is gated.
        service.suspendClientAdmission(selector, REASON);

        assertThat(service.reapExpiredExecutions(clock.instant())).isEqualTo(2);

        // The gated client's lapsed attempt is terminal, with no failover and no attempt bump.
        BatchHashJobResponse gatedTerminal = service.getJob(gatedJob.jobId());
        assertThat(gatedTerminal.status()).isEqualTo(JobStatus.FAILED);
        assertThat(gatedTerminal.error()).isEqualTo(BatchHashJobService.EXECUTION_LEASE_EXPIRED);
        assertThat(gatedTerminal.attempt()).isEqualTo(1);
        assertThat(gatedTerminal.autoFailovers()).isZero();

        // The already-admitted job of the gated client is untouched by the gate: it still drains.
        assertThat(service.getJob(drainingJob.jobId()).status()).isEqualTo(JobStatus.RUNNING);
        crypto.unblock("drain");
        assertThat(awaitStatus(drainingJob.jobId(), JobStatus.COMPLETED).status())
                .isEqualTo(JobStatus.COMPLETED);

        // The other client's lapsed attempt failed over into a second attempt, which a freed
        // worker now runs.
        BatchHashJobResponse other = awaitAttempt(otherJob.jobId(), 2);
        assertThat(other.status()).isEqualTo(JobStatus.RUNNING);
        assertThat(other.attempt()).isEqualTo(2);
        assertThat(other.autoFailovers()).isEqualTo(1);

        // The other client's re-run attempt completes once its gate opens.
        crypto.unblock("wedge-gated");
        crypto.unblock("wedge-other");
        assertThat(awaitStatus(otherJob.jobId(), JobStatus.COMPLETED).attempt()).isEqualTo(2);

        // One job row released twice would show up here: only the gated terminal row was dropped.
        awaitActiveJobs(CLIENT_A, 0);
        awaitActiveJobs(CLIENT_B, 0);
        awaitNoReservations();
        assertThat(service.getJob(gatedJob.jobId()).status()).isEqualTo(JobStatus.FAILED);
    }

    // ---------------------------------------------------------------------------------------------
    // Fixtures
    // ---------------------------------------------------------------------------------------------

    /** Three workers, a 30 s lease and an auto-failover budget of {@value #MAX_AUTO_FAILOVERS}. */
    private BatchHashJobService newService(CryptoService cryptoService, MutableJobClock clock,
            AuditJournalService journal) {
        return new BatchHashJobService(cryptoService, 3, 10, RETENTION_SECONDS, MAX_ATTEMPTS,
                LEASE_SECONDS, 5000, 2, 10, 0L, BatchHashJobService.DEFAULT_MAX_RETAINED_JOBS,
                MAX_AUTO_FAILOVERS, BatchHashJobService.DEFAULT_MAX_REDRIVES, clock, journal);
    }

    private void mockResume(String suspensionId) {
        JobClientAdmissionGateResponse released = service.resumeClientAdmission(suspensionId);
        assertThat(released.suspended()).isFalse();
        assertThat(released.suspensionId()).isEqualTo(suspensionId);
    }

    private static BatchHashRequest request(List<String> items) {
        return new BatchHashRequest("SHA-256", items, null, null);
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

    /** Waits until the reaper's requeue has been picked up as {@code attempt}. */
    private BatchHashJobResponse awaitAttempt(String jobId, int attempt)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
        while (System.nanoTime() < deadline) {
            BatchHashJobResponse snapshot = service.getJob(jobId);
            if (snapshot.attempt() == attempt && snapshot.status() == JobStatus.RUNNING) {
                return snapshot;
            }
            Thread.sleep(10);
        }
        throw new AssertionError("job " + jobId + " did not reach attempt " + attempt
                + " RUNNING; last=" + service.getJob(jobId));
    }

    /** Waits until a client's active job counter settles at {@code expected}. */
    private void awaitActiveJobs(String clientKey, int expected) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
        while (System.nanoTime() < deadline) {
            if (service.activeJobsForClient(clientKey) == expected) {
                return;
            }
            Thread.sleep(10);
        }
        throw new AssertionError("client active jobs settled at "
                + service.activeJobsForClient(clientKey) + ", expected " + expected);
    }

    /** Waits until the running-slot and reserved-capacity counters settle back at zero. */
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

    /** Waits until the stalled worker has returned from {@code hash(item)} {@code times} times. */
    private void awaitReturned(String item, int times) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
        while (System.nanoTime() < deadline) {
            if (crypto.returnedCount(item) >= times) {
                return;
            }
            Thread.sleep(10);
        }
        throw new AssertionError("hash(" + item + ") returned " + crypto.returnedCount(item)
                + " times, expected " + times);
    }

    /**
     * Hashing stub that can hold a worker inside {@code hash()} on a latch, so an attempt can be
     * held mid-batch until its lease lapses, and count how often each item was hashed.
     */
    private static final class LeaseCryptoService extends CryptoService {

        private final Map<String, Gate> gates = new ConcurrentHashMap<>();
        private final Map<String, AtomicInteger> invocations = new ConcurrentHashMap<>();
        private final Map<String, AtomicInteger> returned = new ConcurrentHashMap<>();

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

        /** How often {@code hash(item)} has <em>returned</em>, i.e. the worker got past the gate. */
        private int returnedCount(String item) {
            AtomicInteger counter = returned.get(item);
            return counter == null ? 0 : counter.get();
        }

        @Override
        public HashResponse hash(HashRequest request) {
            String content = request.content();
            invocations.computeIfAbsent(content, key -> new AtomicInteger()).incrementAndGet();
            Gate gate = gates.get(content);
            if (gate != null && gate.remaining.getAndUpdate(n -> n > 0 ? n - 1 : 0) > 0) {
                gate.entered.countDown();
                try {
                    gate.released.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            HashResponse response = super.hash(request);
            returned.computeIfAbsent(content, key -> new AtomicInteger()).incrementAndGet();
            return response;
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
