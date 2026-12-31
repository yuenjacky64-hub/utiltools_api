package com.example.utiltools.jobs;

import com.example.utiltools.audit.model.AuditEntry;
import com.example.utiltools.audit.service.AuditJournalService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Barrier concurrency tests for the per-client batch-hash job admission gate (REQ-04, DOD-03).
 *
 * <p>Both tests assert the same linearization property: a per-client gate move and every admission
 * decision for that client share {@code registryLock}, so once
 * {@link BatchHashJobService#suspendClientAdmission(String, String)} returns no racing submit can
 * enrol work for that client, competing suspends per client admit exactly one gate, and gates for
 * two different clients never interfere. Every refusal is a
 * {@link JobAdmissionSuspendedException} / {@link JobAdmissionGateConflictException} and leaves the
 * registry, the idempotency index, the quota/capacity/running counters and the audit journal free
 * of partial state.</p>
 */
class JobClientAdmissionGateConcurrencyTest {

    private static final String REASON = "isolate one noisy hashing client";
    private static final Instant START = Instant.parse("2026-01-01T00:00:00Z");
    private static final long TIMEOUT_SECONDS = 10;
    private static final String CLIENT_A = "198.51.100.71";
    private static final String CLIENT_B = "203.0.113.72";

    private AuditJournalService journal;
    private BatchHashJobService service;

    @AfterEach
    void tearDown() {
        if (service != null) {
            service.shutdown();
        }
    }

    /**
     * DOD-03 / REQ-04: submit attempts queued on the registry monitor while one client's gate closes
     * are every one of them refused, and a caller hammering the admission path after the suspend
     * returned never admits anything for that client — while another client's admissions still
     * succeed and the gate is not sticky after resume.
     */
    @Test
    @DisplayName("REQ-04/DOD-03: no submit slips past a completed per-client suspend")
    void submitRacingClientSuspendCannotEntryAfterSuspendReturns() throws Exception {
        journal = journal();
        service = newService(journal);

        // -- The selector job the operator names, and an admission that committed for client B.
        String selector = awaitStatus(service.submit(
                new BatchHashRequest("SHA-256", List.of("selector"), null, "k-selector"),
                CLIENT_A).jobId(), JobStatus.COMPLETED).jobId();
        BatchHashJobResponse otherClient = awaitStatus(service.submit(
                new BatchHashRequest("SHA-256", List.of("other"), null, "k-other"),
                CLIENT_B).jobId(), JobStatus.COMPLETED);
        awaitCapacityReleased();
        List<BatchHashJobResponse> jobsBefore = service.listJobs(null, 100);
        List<AuditEntry> journalBefore = journal.list(500, null);
        assertThat(jobsBefore).hasSize(2);
        assertThat(journalBefore).hasSize(2);

        Object registryLock = registryLock();
        ExecutorService callers = Executors.newFixedThreadPool(8);
        try {
            List<Future<Throwable>> outcomes = new ArrayList<>();
            JobClientAdmissionGateResponse gate;
            synchronized (registryLock) {
                // Six submits for the gated client queue on the registry monitor. The gate closes
                // before the monitor is released, so not one of them can enrol work.
                for (int i = 0; i < 6; i++) {
                    final int n = i;
                    outcomes.add(callers.submit(() -> {
                        try {
                            service.submit(new BatchHashRequest("SHA-256",
                                    List.of("raced-" + n), null, "k-race-" + n), CLIENT_A);
                            return null;
                        } catch (Throwable thrown) {
                            return thrown;
                        }
                    }));
                }
                gate = service.suspendClientAdmission(selector, REASON);
            }

            for (Future<Throwable> outcome : outcomes) {
                Throwable thrown = outcome.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                assertThat(thrown).isInstanceOf(JobAdmissionSuspendedException.class);
                assertThat(((JobAdmissionSuspendedException) thrown).suspendedAt())
                        .isEqualTo(gate.suspendedAt());
            }

            // Nothing was admitted for the gated client: same rows, same journal, no quota or
            // capacity use.
            assertThat(service.listJobs(null, 100)).isEqualTo(jobsBefore);
            assertThat(journal.list(500, null)).isEqualTo(journalBefore);
            assertThat(service.activeJobsForClient(CLIENT_A)).isZero();
            awaitCapacityReleased();

            // After the suspend returned, a caller hammering submits never gets in for that client.
            Future<Integer> hammered = callers.submit(() -> {
                int refused = 0;
                for (int i = 0; i < 50; i++) {
                    try {
                        service.submit(new BatchHashRequest("SHA-256",
                                List.of("after-" + i), null, "k-after-" + i), CLIENT_A);
                    } catch (JobAdmissionSuspendedException e) {
                        refused++;
                    }
                }
                return refused;
            });
            assertThat(hammered.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isEqualTo(50);
            assertThat(service.listJobs(null, 100)).isEqualTo(jobsBefore);
            assertThat(journal.list(500, null)).isEqualTo(journalBefore);
            awaitCapacityReleased();

            // The other client's admissions are untouched by client A's gate.
            BatchHashJobResponse admittedOther = service.submit(new BatchHashRequest("SHA-256",
                    List.of("other-while-gated"), null, "k-other-gated"), CLIENT_B);
            assertThat(awaitStatus(admittedOther.jobId(), JobStatus.COMPLETED).attempt())
                    .isEqualTo(1);
            assertThat(service.listJobs(null, 100)).hasSize(3);
            assertThat(service.getJob(otherClient.jobId())).isEqualTo(otherClient);
            awaitCapacityReleased();

            // The gate is not sticky: after resume a new submit for client A is admitted.
            assertThat(service.resumeClientAdmission(gate.suspensionId()).suspended()).isFalse();
            BatchHashJobResponse admitted = service.submit(new BatchHashRequest("SHA-256",
                    List.of("admitted"), null, "k-admitted"), CLIENT_A);
            assertThat(awaitStatus(admitted.jobId(), JobStatus.COMPLETED).attempt()).isEqualTo(1);
            assertThat(service.listJobs(null, 100)).hasSize(4);
            assertThat(journal.list(500, null)).hasSize(4);
        } finally {
            callers.shutdownNow();
        }
    }

    /**
     * DOD-03 / REQ-02 / REQ-04: competing suspends behind a barrier admit exactly one gate per
     * client — one winner returns the snapshot and every loser is a
     * {@code 409 JOB_ADMISSION_GATE_CONFLICT} with {@code ALREADY_SUSPENDED} — the two clients'
     * gates stay isolated, and resuming one client's gate leaves the other's closed.
     */
    @Test
    @DisplayName("REQ-02/REQ-04/DOD-03: two clients' gates stay isolated under concurrent suspends")
    void concurrentClientGatesStayIsolated() throws Exception {
        journal = journal();
        service = newService(journal);

        String selectorA = awaitStatus(service.submit(
                new BatchHashRequest("SHA-256", List.of("selector-a"), null, "k-selector-a"),
                CLIENT_A).jobId(), JobStatus.COMPLETED).jobId();
        String selectorB = awaitStatus(service.submit(
                new BatchHashRequest("SHA-256", List.of("selector-b"), null, "k-selector-b"),
                CLIENT_B).jobId(), JobStatus.COMPLETED).jobId();
        awaitCapacityReleased();

        int perClient = 4;
        CyclicBarrier barrier = new CyclicBarrier(perClient * 2);
        ExecutorService pool = Executors.newFixedThreadPool(perClient * 2);
        try {
            List<Future<Object>> outcomesA = new ArrayList<>();
            List<Future<Object>> outcomesB = new ArrayList<>();
            for (int i = 0; i < perClient; i++) {
                outcomesA.add(pool.submit(() -> suspendBehind(barrier, selectorA)));
                outcomesB.add(pool.submit(() -> suspendBehind(barrier, selectorB)));
            }

            List<JobClientAdmissionGateResponse> winnersA = winners(outcomesA);
            List<JobClientAdmissionGateResponse> winnersB = winners(outcomesB);
            assertThat(winnersA).hasSize(1);
            assertThat(winnersB).hasSize(1);
            assertThat(winnersA.get(0).jobId()).isEqualTo(selectorA);
            assertThat(winnersB.get(0).jobId()).isEqualTo(selectorB);
            assertThat(winnersA.get(0).suspensionId())
                    .isNotEqualTo(winnersB.get(0).suspensionId());

            // One gate per client, each naming only its own selector.
            List<JobClientAdmissionGateResponse> gates = service.clientAdmissionGates();
            assertThat(gates).hasSize(2);
            assertThat(gates).extracting(JobClientAdmissionGateResponse::suspensionId)
                    .containsExactlyInAnyOrder(winnersA.get(0).suspensionId(),
                            winnersB.get(0).suspensionId());
            for (JobClientAdmissionGateResponse listed : gates) {
                assertThat(listed.jobId()).isIn(selectorA, selectorB);
                assertThat(listed.suspended()).isTrue();
                assertThat(listed.reason()).isEqualTo(REASON);
            }

            // Both clients are refused, each naming its own gate instant only.
            for (String client : List.of(CLIENT_A, CLIENT_B)) {
                try {
                    service.submit(new BatchHashRequest("SHA-256", List.of("refused-" + client),
                            null, null), client);
                    throw new AssertionError("submit for " + client + " should have been refused");
                } catch (JobAdmissionSuspendedException refused) {
                    assertThat(refused.suspendedAt()).isIn(winnersA.get(0).suspendedAt(),
                            winnersB.get(0).suspendedAt());
                }
            }
            assertThat(service.listJobs(null, 100)).hasSize(2);
            assertThat(journal.list(500, null)).hasSize(2);

            // Resuming client A's gate leaves client B's gate closed.
            assertThat(service.resumeClientAdmission(winnersA.get(0).suspensionId()).suspended())
                    .isFalse();
            assertThat(service.clientAdmissionGates()).hasSize(1);
            BatchHashJobResponse admittedA = service.submit(new BatchHashRequest("SHA-256",
                    List.of("admitted-a"), null, "k-admitted-a"), CLIENT_A);
            assertThat(awaitStatus(admittedA.jobId(), JobStatus.COMPLETED).attempt())
                    .isEqualTo(1);
            try {
                service.submit(new BatchHashRequest("SHA-256", List.of("refused-b"),
                        null, "k-refused-b"), CLIENT_B);
                throw new AssertionError("client B should still be gated");
            } catch (JobAdmissionSuspendedException stillGated) {
                assertThat(stillGated.suspendedAt()).isEqualTo(winnersB.get(0).suspendedAt());
            }
            assertThat(service.listJobs(null, 100)).hasSize(3);
            assertThat(journal.list(500, null)).hasSize(3);
            awaitCapacityReleased();
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * DOD-03 / REQ-01: a release token is single-use under concurrency — of eight callers racing
     * with the same live token exactly one retires the gate and every loser answers
     * {@code NOT_SUSPENDED} or {@code TOKEN_MISMATCH}, leaving the map empty and no job row or
     * journal entry touched.
     */
    @Test
    @DisplayName("REQ-01/DOD-03: concurrent resumes with one per-client token retire the gate exactly once")
    void concurrentResumesWithOneTokenRetireTheGateOnce() throws Exception {
        journal = journal();
        service = newService(journal);

        String selector = awaitStatus(service.submit(
                new BatchHashRequest("SHA-256", List.of("selector"), null, "k-selector"),
                CLIENT_A).jobId(), JobStatus.COMPLETED).jobId();
        awaitCapacityReleased();
        JobClientAdmissionGateResponse gate = service.suspendClientAdmission(selector, REASON);

        int callers = 8;
        CyclicBarrier barrier = new CyclicBarrier(callers);
        ExecutorService pool = Executors.newFixedThreadPool(callers);
        try {
            List<Future<Object>> outcomes = new ArrayList<>();
            for (int i = 0; i < callers; i++) {
                outcomes.add(pool.submit(() -> {
                    barrier.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                    try {
                        return service.resumeClientAdmission(gate.suspensionId());
                    } catch (Throwable thrown) {
                        return thrown;
                    }
                }));
            }

            int retired = 0;
            int conflicts = 0;
            for (Future<Object> outcome : outcomes) {
                Object result = outcome.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                if (result instanceof JobClientAdmissionGateResponse response) {
                    assertThat(response.suspended()).isFalse();
                    assertThat(response.suspensionId()).isEqualTo(gate.suspensionId());
                    retired++;
                } else {
                    assertThat(result).isInstanceOf(JobAdmissionGateConflictException.class);
                    assertThat(((JobAdmissionGateConflictException) result).kind())
                            .isIn(JobAdmissionGateConflictException.Kind.NOT_SUSPENDED,
                                    JobAdmissionGateConflictException.Kind.TOKEN_MISMATCH);
                    assertThat(((JobAdmissionGateConflictException) result).suspendedAt())
                            .isNull();
                    conflicts++;
                }
            }
            assertThat(retired).isEqualTo(1);
            assertThat(conflicts).isEqualTo(callers - 1);

            assertThat(service.clientAdmissionGates()).isEmpty();
            assertThat(service.listJobs(null, 100)).hasSize(1);
            assertThat(journal.list(500, null)).hasSize(1);
            assertThat(service.activeJobsForClient(CLIENT_A)).isZero();
            awaitCapacityReleased();
        } finally {
            pool.shutdownNow();
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Fixtures
    // ---------------------------------------------------------------------------------------------

    /** Runs one suspend behind the shared barrier, returning the snapshot or the refusal. */
    private Object suspendBehind(CyclicBarrier barrier, String selector) throws Exception {
        barrier.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        try {
            return service.suspendClientAdmission(selector, REASON);
        } catch (Throwable thrown) {
            return thrown;
        }
    }

    /** Collects the single winner of a per-client suspend race, asserting every loser conflicted. */
    private List<JobClientAdmissionGateResponse> winners(List<Future<Object>> outcomes)
            throws Exception {
        List<JobClientAdmissionGateResponse> winners = new ArrayList<>();
        for (Future<Object> outcome : outcomes) {
            Object result = outcome.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (result instanceof JobClientAdmissionGateResponse response) {
                winners.add(response);
            } else {
                assertThat(result).isInstanceOf(JobAdmissionGateConflictException.class);
                assertThat(((JobAdmissionGateConflictException) result).kind())
                        .isEqualTo(JobAdmissionGateConflictException.Kind.ALREADY_SUSPENDED);
            }
        }
        return winners;
    }

    /** Two workers, 200 queue slots, 3 attempts, 3 redrives, no auto-failover, a fixed clock. */
    private BatchHashJobService newService(AuditJournalService auditJournal) {
        return new BatchHashJobService(new com.example.utiltools.crypto.service.CryptoService(),
                2, 200, 300, 3, 30, 5000, 2, 200, 0L,
                BatchHashJobService.DEFAULT_MAX_RETAINED_JOBS, 0,
                BatchHashJobService.DEFAULT_MAX_REDRIVES,
                new MutableJobClock(START), auditJournal);
    }

    private static AuditJournalService journal() {
        return new AuditJournalService(new ObjectMapper(), 2000, 65536, 300L);
    }

    private Object registryLock() throws Exception {
        Field field = BatchHashJobService.class.getDeclaredField("registryLock");
        field.setAccessible(true);
        return field.get(service);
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
     * Polls until no capacity unit and no running slot is still held. The worker hands both back
     * just after it publishes the terminal snapshot, so the refusal assertions that follow are
     * against the settled baseline; a genuine leak still fails by timing out.
     */
    private void awaitCapacityReleased() throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
        while (System.nanoTime() < deadline) {
            if (service.reservedCapacityForTests() == 0 && service.runningJobsTotalForTests() == 0
                    && service.activeJobsForClient(CLIENT_A) == 0
                    && service.activeJobsForClient(CLIENT_B) == 0) {
                return;
            }
            Thread.sleep(5);
        }
        assertThat(service.reservedCapacityForTests()).isZero();
        assertThat(service.runningJobsTotalForTests()).isZero();
    }
}
