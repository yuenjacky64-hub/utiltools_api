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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Barrier concurrency tests for the process-wide batch-hash job admission gate (REQ-05 / DOD-09).
 *
 * <p>All three tests assert the same linearization property: the gate move and every admission
 * decision share {@code registryLock}, so once {@code suspendAdmission} returns no racing
 * submit/retry/retry-failed/redrive can enrol work; competing suspends admit exactly one gate;
 * and resumes presenting a stale token mutate nothing. Every refusal is a
 * {@link JobAdmissionSuspendedException} / {@link JobAdmissionGateConflictException} and leaves
 * the registry, the idempotency index, the quota/capacity/running counters and the audit journal
 * free of partial state.</p>
 */
class JobAdmissionGateConcurrencyTest {

    private static final String REASON = "planned hashing key rotation";
    private static final Instant START = Instant.parse("2026-01-01T00:00:00Z");
    private static final long TIMEOUT_SECONDS = 10;

    private AuditJournalService journal;
    private BatchHashJobService service;

    @AfterEach
    void tearDown() {
        if (service != null) {
            service.shutdown();
        }
    }

    /**
     * DOD-09 / REQ-05: admission attempts queued on the registry monitor while the gate closes are
     * every one of them refused, and a caller hammering the admission paths after
     * {@code suspendAdmission} returned never admits anything - while the admission that committed
     * before the suspend is untouched and the gate is not sticky.
     */
    @Test
    @DisplayName("REQ-05/DOD-09: no admission slips past a completed suspend")
    void noAdmissionSlipsPastACompletedSuspend() throws Exception {
        journal = journal();
        // Two workers, 200 queue slots, 3 attempts, 3 redrives, no auto-failover, a fixed clock.
        service = newService(journal);

        // -- An admission that committed before the suspend stays admitted and completes.
        BatchHashJobResponse committed = service.submit(
                new BatchHashRequest("SHA-256", List.of("committed"), null, "k-committed"),
                "client-committed");
        BatchHashJobResponse drained = awaitStatus(committed.jobId(), JobStatus.COMPLETED);
        List<BatchHashJobResponse> jobsBefore = service.listJobs(null, 100);
        List<AuditEntry> journalBefore = journal.list(500, null);
        assertThat(jobsBefore).hasSize(1);
        assertThat(journalBefore).hasSize(1);

        Object registryLock = registryLock();
        ExecutorService callers = Executors.newFixedThreadPool(8);
        try {
            List<Future<Throwable>> outcomes = new ArrayList<>();
            JobAdmissionGateResponse suspended;
            synchronized (registryLock) {
                // Six admission attempts queue on the registry monitor. The gate closes before the
                // monitor is released, so not one of them can enrol work.
                for (int i = 0; i < 6; i++) {
                    final int n = i;
                    outcomes.add(callers.submit(() -> {
                        try {
                            service.submit(new BatchHashRequest("SHA-256",
                                    List.of("raced-" + n), null, "k-race-" + n),
                                    "client-race-" + n);
                            return null;
                        } catch (Throwable thrown) {
                            return thrown;
                        }
                    }));
                }
                suspended = service.suspendAdmission(REASON);
            }

            for (Future<Throwable> outcome : outcomes) {
                Throwable thrown = outcome.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                assertThat(thrown).isInstanceOf(JobAdmissionSuspendedException.class);
                assertThat(((JobAdmissionSuspendedException) thrown).suspendedAt())
                        .isEqualTo(suspended.suspendedAt());
            }

            // Nothing was admitted: one job row, one idempotency mapping, no quota or capacity use.
            assertThat(service.listJobs(null, 100)).isEqualTo(jobsBefore);
            assertThat(journal.list(500, null)).isEqualTo(journalBefore);
            for (int i = 0; i < 6; i++) {
                assertThat(service.activeJobsForClient("client-race-" + i)).isZero();
            }
            awaitCapacityReleased();

            // After the suspend returned, a caller hammering every admission path never gets in.
            Future<Integer> hammered = callers.submit(() -> {
                int refused = 0;
                for (int i = 0; i < 50; i++) {
                    try {
                        service.submit(new BatchHashRequest("SHA-256",
                                List.of("after-" + i), null, "k-after-" + i), "client-after-" + i);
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

            // The gate is not sticky: after resume a new submit is admitted and completes.
            assertThat(service.resumeAdmission(suspended.suspensionId()).suspended()).isFalse();
            BatchHashJobResponse admitted = service.submit(
                    new BatchHashRequest("SHA-256", List.of("admitted"), null, "k-admitted"),
                    "client-admitted");
            assertThat(awaitStatus(admitted.jobId(), JobStatus.COMPLETED).attempt()).isEqualTo(1);
            assertThat(service.listJobs(null, 100)).hasSize(2);
            assertThat(journal.list(500, null)).hasSize(2);
            assertThat(service.getJob(drained.jobId())).isEqualTo(drained);
        } finally {
            callers.shutdownNow();
        }
    }

    /**
     * DOD-09 / REQ-05: competing suspends behind a barrier admit exactly one gate - one winner
     * returns the snapshot, every loser is a {@code 409 JOB_ADMISSION_GATE_CONFLICT} with
     * {@code ALREADY_SUSPENDED} naming the winner's instant - and the gate snapshot afterwards is
     * exactly the winner's, so no token was rotated and nothing was mutated by the losers.
     */
    @Test
    @DisplayName("REQ-05/DOD-09: competing suspends yield exactly one winner")
    void concurrentSuspendsHaveExactlyOneWinner() throws Exception {
        journal = journal();
        service = newService(journal);

        int callers = 8;
        CyclicBarrier barrier = new CyclicBarrier(callers);
        ExecutorService pool = Executors.newFixedThreadPool(callers);
        try {
            List<Future<Object>> outcomes = new ArrayList<>();
            for (int i = 0; i < callers; i++) {
                outcomes.add(pool.submit(() -> {
                    barrier.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                    try {
                        return service.suspendAdmission(REASON);
                    } catch (Throwable thrown) {
                        return thrown;
                    }
                }));
            }

            JobAdmissionGateResponse winner = null;
            int losers = 0;
            for (Future<Object> outcome : outcomes) {
                Object result = outcome.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                if (result instanceof JobAdmissionGateResponse gate) {
                    assertThat(winner).isNull();
                    winner = gate;
                } else {
                    assertThat(result).isInstanceOf(JobAdmissionGateConflictException.class);
                    JobAdmissionGateConflictException conflict =
                            (JobAdmissionGateConflictException) result;
                    assertThat(conflict.kind())
                            .isEqualTo(JobAdmissionGateConflictException.Kind.ALREADY_SUSPENDED);
                    assertThat(conflict.suspendedAt()).isNotNull();
                    losers++;
                }
            }
            assertThat(winner).isNotNull();
            assertThat(losers).isEqualTo(callers - 1);

            // Exactly one gate exists: the snapshot is the winner's, every loser names its instant.
            assertThat(winner.suspended()).isTrue();
            assertThat(winner.reason()).isEqualTo(REASON);
            assertThat(winner.suspensionId()).isNotBlank();
            assertThat(service.admissionGate()).isEqualTo(winner);
            for (Future<Object> outcome : outcomes) {
                Object result = outcome.get(1, TimeUnit.SECONDS);
                if (result instanceof JobAdmissionGateConflictException conflict) {
                    assertThat(conflict.suspendedAt()).isEqualTo(winner.suspendedAt());
                }
            }

            // No job row and no journal entry was written by any of the eight suspends.
            assertThat(service.listJobs(null, 100)).isEmpty();
            assertThat(journal.list(500, null)).isEmpty();

            // Only the winner's token can release the gate, and it releases it exactly once.
            assertThat(service.resumeAdmission(winner.suspensionId()).suspended()).isFalse();
            assertThat(service.admissionGate())
                    .isEqualTo(new JobAdmissionGateResponse(false, null, null, null));
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * DOD-09 / REQ-05: a barrier of resumes carrying stale tokens (including a token from a
     * previous, already-released generation) mutates nothing - every one is a {@code 409
     * JOB_ADMISSION_GATE_CONFLICT} with {@code TOKEN_MISMATCH} and the live gate snapshot is
     * byte-identical afterwards - while a barrier of resumes carrying the same live token has
     * exactly one winner and releases the gate once.
     */
    @Test
    @DisplayName("REQ-05/DOD-09: concurrent resumes with stale tokens mutate nothing")
    void concurrentStaleResumesMutateNothing() throws Exception {
        journal = journal();
        service = newService(journal);

        // A previous generation: open and release a gate so its token becomes stale evidence.
        String staleGeneration = service.suspendAdmission("earlier rotation").suspensionId();
        assertThat(service.resumeAdmission(staleGeneration).suspended()).isFalse();

        JobAdmissionGateResponse live = service.suspendAdmission(REASON);
        int callers = 8;
        CyclicBarrier staleBarrier = new CyclicBarrier(callers);
        ExecutorService pool = Executors.newFixedThreadPool(callers);
        try {
            List<Future<Object>> staleOutcomes = new ArrayList<>();
            for (int i = 0; i < callers; i++) {
                final String token = i == 0 ? staleGeneration : "stale-token-" + i;
                staleOutcomes.add(pool.submit(() -> {
                    staleBarrier.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                    try {
                        return service.resumeAdmission(token);
                    } catch (Throwable thrown) {
                        return thrown;
                    }
                }));
            }
            for (Future<Object> outcome : staleOutcomes) {
                Object result = outcome.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                assertThat(result).isInstanceOf(JobAdmissionGateConflictException.class);
                JobAdmissionGateConflictException conflict =
                        (JobAdmissionGateConflictException) result;
                assertThat(conflict.kind())
                        .isEqualTo(JobAdmissionGateConflictException.Kind.TOKEN_MISMATCH);
                assertThat(conflict.suspendedAt()).isEqualTo(live.suspendedAt());
            }

            // The live gate is untouched: same token, same instant, same reason.
            assertThat(service.admissionGate()).isEqualTo(live);

            // The live token still admits new work only after it is actually presented.
            CyclicBarrier liveBarrier = new CyclicBarrier(callers);
            List<Future<Object>> liveOutcomes = new ArrayList<>();
            for (int i = 0; i < callers; i++) {
                liveOutcomes.add(pool.submit(() -> {
                    liveBarrier.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                    try {
                        return service.resumeAdmission(live.suspensionId());
                    } catch (Throwable thrown) {
                        return thrown;
                    }
                }));
            }
            JobAdmissionGateResponse released = null;
            int refused = 0;
            for (Future<Object> outcome : liveOutcomes) {
                Object result = outcome.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                if (result instanceof JobAdmissionGateResponse gate) {
                    assertThat(released).isNull();
                    assertThat(gate.suspended()).isFalse();
                    assertThat(gate.suspendedAt()).isEqualTo(live.suspendedAt());
                    released = gate;
                } else {
                    assertThat(result).isInstanceOf(JobAdmissionGateConflictException.class);
                    JobAdmissionGateConflictException conflict =
                            (JobAdmissionGateConflictException) result;
                    assertThat(conflict.kind())
                            .isIn(JobAdmissionGateConflictException.Kind.NOT_SUSPENDED,
                                    JobAdmissionGateConflictException.Kind.TOKEN_MISMATCH);
                    refused++;
                }
            }
            assertThat(released).isNotNull();
            assertThat(refused).isEqualTo(callers - 1);
            assertThat(service.admissionGate())
                    .isEqualTo(new JobAdmissionGateResponse(false, null, null, null));

            // Sixteen gate moves in total wrote no job row and no journal entry.
            assertThat(service.listJobs(null, 100)).isEmpty();
            assertThat(journal.list(500, null)).isEmpty();
            assertThat(service.reservedCapacityForTests()).isZero();
        } finally {
            pool.shutdownNow();
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Fixtures
    // ---------------------------------------------------------------------------------------------

    /** Two workers, 200 queue slots, 3 attempts, 3 redrives, no auto-failover, a fixed clock. */
    private BatchHashJobService newService(AuditJournalService auditJournal) {
        return new BatchHashJobService(new com.example.utiltools.crypto.service.CryptoService(),
                2, 200, 300, 3, 30, 5000, 2, 200, 0L,
                BatchHashJobService.DEFAULT_MAX_RETAINED_JOBS, 0,
                BatchHashJobService.DEFAULT_MAX_REDRIVES,
                new MutableJobClock(START), auditJournal);
    }

    private BatchHashJobService newService() {
        return newService(journal());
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
     * just after it publishes the terminal snapshot, so a completed job's release is not visible to
     * the test thread the instant the status becomes terminal; the refusal assertions that follow
     * are against the settled baseline, and a genuine leak still fails by timing out.
     */
    private void awaitCapacityReleased() throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
        while (System.nanoTime() < deadline) {
            if (service.reservedCapacityForTests() == 0 && service.runningJobsTotalForTests() == 0) {
                return;
            }
            Thread.sleep(5);
        }
        assertThat(service.reservedCapacityForTests()).isZero();
        assertThat(service.runningJobsTotalForTests()).isZero();
    }
}
