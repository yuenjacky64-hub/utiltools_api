package com.example.utiltools.jobs;

import com.example.utiltools.audit.model.AuditEntry;
import com.example.utiltools.audit.model.JournalState;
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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Reaper behaviour while the job admission gate is closed (REQ-04, REQ-05, DOD-07, DOD-08).
 *
 * <p>An active gate suppresses only the <em>failover</em> arm of the lapsed-lease path: the lapsed
 * attempt is still settled exactly once as {@code FAILED / EXECUTION_LEASE_EXPIRED}, with no
 * attempt increment, no {@code autoFailovers} increment, no requeue and exactly one quota,
 * capacity and running-slot release. After resume the same reaper path auto-fails-over again, the
 * gated {@code FAILED} job is retryable, and resume never resurrects a terminalized job.</p>
 */
class JobAdmissionGateReaperTest {

    private static final long TIMEOUT_SECONDS = 10;
    private static final Instant START = Instant.parse("2026-01-01T00:00:00Z");
    private static final long LEASE_SECONDS = 30;
    private static final long RETENTION_SECONDS = 300;
    private static final int MAX_ATTEMPTS = 3;
    private static final int MAX_AUTO_FAILOVERS = 2;
    private static final String CLIENT = "203.0.113.9";
    private static final String REASON = "hash worker fleet restart";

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
     * DOD-07 (REQ-04): with the gate closed a lapsed {@code RUNNING} lease is terminalized
     * {@code FAILED / EXECUTION_LEASE_EXPIRED} exactly once, the auto-failover arm is skipped, and
     * the client's quota, {@code reservedCapacity} and running slot all come back exactly once. A
     * second pass reaps nothing and the stalled worker cannot overwrite the terminal row.
     */
    @Test
    @DisplayName("REQ-04/DOD-07: a reaper pass under an active gate terminalizes the lapsed lease without failover")
    void reaperTerminalizesLapsedLeaseWithoutFailoverWhileSuspended() throws Exception {
        crypto = new LeaseCryptoService();
        crypto.armGate("wedge", 1);
        AuditJournalService journal = journal();
        MutableJobClock clock = new MutableJobClock(START);
        service = newService(crypto, clock, journal);

        BatchHashJobResponse submitted = service.submit(request(List.of("wedge", "tail")), CLIENT);
        assertThat(crypto.awaitEntered("wedge")).isTrue();
        BatchHashJobResponse running = service.getJob(submitted.jobId());
        assertThat(running.status()).isEqualTo(JobStatus.RUNNING);
        assertThat(running.attempt()).isEqualTo(1);
        assertThat(running.autoFailovers()).isZero();
        assertThat(running.executionLeaseExpiresAt()).isEqualTo(START.plusSeconds(LEASE_SECONDS));
        assertThat(service.runningJobsTotalForTests()).isEqualTo(1);
        assertThat(service.activeJobsForClient(CLIENT)).isEqualTo(1);
        assertThat(service.reservedCapacityForTests()).isEqualTo(1);

        // The lease lapses while the gate is closed.
        clock.advanceSeconds(LEASE_SECONDS + 1);
        JobAdmissionGateResponse closed = service.suspendAdmission(REASON);
        Instant reapedAt = clock.instant();

        assertThat(service.reapExpiredExecutions(reapedAt)).isEqualTo(1);

        BatchHashJobResponse terminal = service.getJob(submitted.jobId());
        assertThat(terminal.status()).isEqualTo(JobStatus.FAILED);
        assertThat(terminal.error())
                .isEqualTo(BatchHashJobService.EXECUTION_LEASE_EXPIRED);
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
        assertThat(service.listJobs(JobStatus.RUNNING, 100)).isEmpty();
        assertThat(service.activeJobsForClient(CLIENT)).isZero();
        assertThat(service.reservedCapacityForTests()).isZero();
        assertThat(service.runningJobsForClient(CLIENT)).isZero();
        assertThat(service.runningJobsTotalForTests()).isZero();
        assertThat(service.quarantineStatus().failedLeaseExpiredCount()).isEqualTo(1);
        assertThat(service.quarantineStatus().autoFailoverExhaustedCount()).isZero();

        // Exactly once: a second pass (still gated, still lapsed) finds nothing to do, and the
        // journal holds the single closed entry for the lapsed attempt.
        assertThat(service.reapExpiredExecutions(reapedAt)).isZero();
        assertThat(service.reapExpiredExecutions(reapedAt.plusSeconds(60))).isZero();
        List<AuditEntry> entries = journal.list(500, null);
        assertThat(entries).hasSize(1);
        assertThat(entries.get(0).state()).isEqualTo(JournalState.FAILED);
        assertThat(entries.get(0).errorCode())
                .isEqualTo(BatchHashJobService.EXECUTION_LEASE_EXPIRED);
        assertThat(service.getJob(submitted.jobId())).isEqualTo(terminal);

        // The stalled worker leaves hash(), sees the status+attempt fence and aborts the batch, so
        // its late outcome can never overwrite the terminal row or re-charge the counters.
        crypto.unblock("wedge");
        awaitReturned("wedge", 1);
        Thread.sleep(250);
        assertThat(service.getJob(submitted.jobId())).isEqualTo(terminal);
        assertThat(service.activeJobsForClient(CLIENT)).isZero();
        assertThat(service.reservedCapacityForTests()).isZero();
        assertThat(service.runningJobsTotalForTests()).isZero();
        assertThat(service.admissionGate()).isEqualTo(closed);
    }

    /**
     * DOD-08 (REQ-03, REQ-04): resume restores the failover arm of the reaper - a fresh lapsed
     * lease is requeued as the next attempt again - while the job the gate terminalized stays
     * exactly as it was failed: resume never resurrects it and never requeues it.
     */
    @Test
    @DisplayName("REQ-04/DOD-08: the reaper resumes normal automatic failover after the gate is resumed")
    void reaperResumesNormalFailoverAfterResume() throws Exception {
        crypto = new LeaseCryptoService();
        crypto.armGate("wedge", 1);
        crypto.armGate("wedge-2", 1);
        AuditJournalService journal = journal();
        MutableJobClock clock = new MutableJobClock(START);
        service = newService(crypto, clock, journal);

        // -- While the gate is closed: lapsed lease -> FAILED, no failover (DOD-07).
        BatchHashJobResponse gated = service.submit(request(List.of("wedge", "tail")), CLIENT);
        assertThat(crypto.awaitEntered("wedge")).isTrue();
        clock.advanceSeconds(LEASE_SECONDS + 1);
        JobAdmissionGateResponse closed = service.suspendAdmission(REASON);
        assertThat(service.reapExpiredExecutions(clock.instant())).isEqualTo(1);
        BatchHashJobResponse terminalized = service.getJob(gated.jobId());
        assertThat(terminalized.status()).isEqualTo(JobStatus.FAILED);
        assertThat(terminalized.error()).isEqualTo(BatchHashJobService.EXECUTION_LEASE_EXPIRED);
        assertThat(terminalized.attempt()).isEqualTo(1);
        assertThat(terminalized.autoFailovers()).isZero();

        // The stalled attempt-1 worker is released; it leaves hash(), sees the fence and aborts.
        crypto.unblock("wedge");
        awaitReturned("wedge", 1);
        Thread.sleep(250);
        assertThat(service.getJob(gated.jobId())).isEqualTo(terminalized);

        // -- Resume: the terminalized row is untouched and no attempt is resurrected.
        assertThat(service.resumeAdmission(closed.suspensionId()).suspended()).isFalse();
        assertThat(service.reapExpiredExecutions(clock.instant())).isZero();
        assertThat(service.getJob(gated.jobId())).isEqualTo(terminalized);
        assertThat(service.listJobs(JobStatus.QUEUED, 100)).isEmpty();

        // -- Automatic failover works again: a fresh lapsed lease is requeued as attempt 2.
        BatchHashJobResponse failoverCandidate =
                service.submit(request(List.of("wedge-2", "tail-2")), CLIENT);
        assertThat(crypto.awaitEntered("wedge-2")).isTrue();
        clock.advanceSeconds(LEASE_SECONDS + 1);
        assertThat(service.reapExpiredExecutions(clock.instant())).isEqualTo(1);
        BatchHashJobResponse failedOver = service.getJob(failoverCandidate.jobId());
        assertThat(failedOver.autoFailovers()).isEqualTo(1);
        assertThat(failedOver.attempt()).isEqualTo(2);
        assertThat(failedOver.status()).isIn(JobStatus.QUEUED, JobStatus.RUNNING);
        assertThat(failedOver.attempts()).hasSize(1);

        crypto.unblock("wedge-2");
        BatchHashJobResponse completed = awaitStatus(failoverCandidate.jobId(),
                JobStatus.COMPLETED);
        assertThat(completed.attempt()).isEqualTo(2);
        assertThat(completed.results()).hasSize(2);
        assertThat(journal.list(500, null)).isNotEmpty();
    }

    /**
     * DOD-08 (REQ-03, REQ-04): the job the gate terminalized {@code FAILED /
     * EXECUTION_LEASE_EXPIRED} is refused while the gate is still closed and is retryable again
     * once the gate is resumed - the retry then runs to completion.
     */
    @Test
    @DisplayName("REQ-04/DOD-08: retry of the gate-terminalized job succeeds after the gate resumes")
    void retrySucceedsAfterGateResumes() throws Exception {
        crypto = new LeaseCryptoService();
        crypto.armGate("wedge", 1);
        AuditJournalService journal = journal();
        MutableJobClock clock = new MutableJobClock(START);
        service = newService(crypto, clock, journal);

        BatchHashJobResponse gated = service.submit(request(List.of("wedge", "tail")), CLIENT);
        assertThat(crypto.awaitEntered("wedge")).isTrue();
        clock.advanceSeconds(LEASE_SECONDS + 1);
        JobAdmissionGateResponse closed = service.suspendAdmission(REASON);
        assertThat(service.reapExpiredExecutions(clock.instant())).isEqualTo(1);
        BatchHashJobResponse terminalized = service.getJob(gated.jobId());
        assertThat(terminalized.status()).isEqualTo(JobStatus.FAILED);
        assertThat(terminalized.error()).isEqualTo(BatchHashJobService.EXECUTION_LEASE_EXPIRED);
        assertThat(terminalized.attempt()).isEqualTo(1);

        // While the gate is still closed the retry of that FAILED row is refused and mutates
        // nothing: the terminal snapshot stays exactly as it was reaped.
        assertThatThrownBy(() -> service.retry(gated.jobId()))
                .isInstanceOf(JobAdmissionSuspendedException.class);
        assertThat(service.getJob(gated.jobId())).isEqualTo(terminalized);

        crypto.unblock("wedge");
        awaitReturned("wedge", 1);
        Thread.sleep(250);
        assertThat(service.getJob(gated.jobId())).isEqualTo(terminalized);

        // -- Resume: the gated FAILED job is retryable again and now runs to completion.
        assertThat(service.resumeAdmission(closed.suspensionId()).suspended()).isFalse();
        assertThat(service.retry(gated.jobId()).status()).isEqualTo(JobStatus.QUEUED);
        BatchHashJobResponse retried = awaitStatus(gated.jobId(), JobStatus.COMPLETED);
        assertThat(retried.attempt()).isEqualTo(2);
        assertThat(retried.results()).hasSize(2);
        assertThat(retried.autoFailovers()).isZero();
        assertThat(journal.list(500, null)).isNotEmpty();
    }

    // ---------------------------------------------------------------------------------------------
    // Fixtures
    // ---------------------------------------------------------------------------------------------

    /** One worker, a 30 s lease and an auto-failover budget of {@value #MAX_AUTO_FAILOVERS}. */
    private BatchHashJobService newService(CryptoService cryptoService, MutableJobClock clock,
            AuditJournalService journal) {
        return new BatchHashJobService(cryptoService, 1, 10, RETENTION_SECONDS, MAX_ATTEMPTS,
                LEASE_SECONDS, 5000, 2, 10, 0L, BatchHashJobService.DEFAULT_MAX_RETAINED_JOBS,
                MAX_AUTO_FAILOVERS, BatchHashJobService.DEFAULT_MAX_REDRIVES, clock, journal);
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
