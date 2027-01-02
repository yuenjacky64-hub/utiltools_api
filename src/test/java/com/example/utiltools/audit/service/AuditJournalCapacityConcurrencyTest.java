package com.example.utiltools.audit.service;

import com.example.utiltools.audit.model.AuditEntry;
import com.example.utiltools.audit.model.OperationType;
import com.example.utiltools.audit.model.ReplayState;
import com.example.utiltools.common.ReplayConflictException;
import com.example.utiltools.crypto.dto.HashRequest;
import com.example.utiltools.crypto.dto.HashResponse;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/**
 * Concurrency guarantees of protected capacity admission (UTILTOOLS-240): selection and removal
 * run under the journal lock that the replay lifecycle also publishes under, so a claim handed
 * back by {@code claimReplay} can never be evicted, and admission never deadlocks against
 * {@code suspendReplay}/{@code resumeReplay} or a reaper pass.
 */
class AuditJournalCapacityConcurrencyTest {

    private static final Instant START = Instant.parse("2026-01-01T00:00:00Z");
    private static final long LEASE_SECONDS = 3600L;
    private static final long STALE_SECONDS = 300L;
    private static final int MAX_REPLAY_BYTES = 65536;

    private static HashRequest hashRequest() {
        return new HashRequest("SHA-256", "Hello World", "super-secret-key");
    }

    private static HashResponse hashResponse() {
        return new HashResponse("SHA-256", "abc123", false);
    }

    private static AuditJournalService journal(int maxEntries, int threshold, Clock clock) {
        return new AuditJournalService(new ObjectMapper(), maxEntries, MAX_REPLAY_BYTES,
                STALE_SECONDS, LEASE_SECONDS, threshold, clock);
    }

    private static AuditEntry succeededEntry(AuditJournalService journal, String requestId) {
        AuditEntry pending = journal.begin(OperationType.CRYPTO_HASH, hashRequest(), requestId);
        assertThat(pending).isNotNull();
        return journal.succeed(pending.id(), hashResponse());
    }

    // DOD-11
    @Test
    @DisplayName("racing capacity admission against claimReplay/completeReplay never evicts a returned claim")
    void shouldNeverEvictAClaimReturnedByClaimReplayDuringAdmissionRace() throws Exception {
        AuditJournalService journal = journal(3, 50, new TestClock(START));
        ExecutorService pool = Executors.newFixedThreadPool(2);
        int rounds = 40;
        int claimedRounds = 0;
        try {
            for (int round = 0; round < rounds; round++) {
                AuditEntry target = succeededEntry(journal, "req-race-" + round);
                CyclicBarrier barrier = new CyclicBarrier(2);
                // Round 0 holds admission back until the claim attempt has run, so the claim path is
                // exercised deterministically even when admission traffic wins every blind race;
                // rounds 1..39 stay fully racy.
                CountDownLatch claimAttempted = new CountDownLatch(round == 0 ? 1 : 0);
                Future<ReplayClaim> claimer = pool.submit(() -> {
                    barrier.await();
                    try {
                        return journal.claimReplay(target.id());
                    } catch (ReplayConflictException lostRace) {
                        // The entry was legitimately gone (or already claimed) before the claim ran.
                        return null;
                    } finally {
                        claimAttempted.countDown();
                    }
                });
                Future<?> admitter = pool.submit(() -> {
                    barrier.await();
                    claimAttempted.await(10, TimeUnit.SECONDS);
                    for (int i = 0; i < 3; i++) {
                        journal.tryBegin(OperationType.CRYPTO_HASH, hashRequest(),
                                "req-admit-" + i);
                    }
                    return null;
                });

                ReplayClaim claim = claimer.get(10, TimeUnit.SECONDS);
                admitter.get(10, TimeUnit.SECONDS);
                if (claim != null) {
                    claimedRounds++;
                    String id = claim.entry().id();
                    // No returned claim is ever evicted, however much admission traffic ran.
                    assertThat(journal.find(id)).isPresent();
                    // And it is still completable with the owner token the caller holds.
                    assertThat(journal.completeReplay(id, claim.ownerToken(), ReplayState.VERIFIED,
                            "completed after the admission race")).isTrue();
                }
                assertThat(journal.size()).isLessThanOrEqualTo(journal.maxEntries());
            }
        } finally {
            pool.shutdownNow();
            assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(claimedRounds).isGreaterThan(0);
    }

    // DOD-12
    @Test
    @DisplayName("admission racing suspend/resume and a reaper pass completes without deadlock or loss")
    void shouldNotDeadlockWhenAdmissionRacesSuspendResumeAndAReaperPass() {
        TestClock clock = new TestClock(START);
        int maxEntries = 4;
        AuditJournalService journal = journal(maxEntries, 50, clock);

        List<String> protectedIds = new ArrayList<>();
        AuditEntry first = succeededEntry(journal, "req-protected-1");
        AuditEntry second = succeededEntry(journal, "req-protected-2");
        journal.claimReplay(first.id());
        journal.claimReplay(second.id());
        protectedIds.add(first.id());
        protectedIds.add(second.id());
        // Unprotected records give admission real victims to churn through.
        succeededEntry(journal, "req-victim-1");
        succeededEntry(journal, "req-victim-2");
        assertThat(journal.size()).isEqualTo(maxEntries);

        ExecutorService pool = Executors.newFixedThreadPool(3);
        AtomicInteger boundViolations = new AtomicInteger();
        AtomicInteger reapPasses = new AtomicInteger();
        try {
            assertTimeoutPreemptively(Duration.ofSeconds(20), () -> {
                CyclicBarrier barrier = new CyclicBarrier(3);
                Future<?> admitter = pool.submit(() -> {
                    barrier.await();
                    for (int i = 0; i < 200; i++) {
                        journal.tryBegin(OperationType.CRYPTO_HASH, hashRequest(),
                                "req-churn-" + i);
                        if (journal.size() > journal.maxEntries()) {
                            boundViolations.incrementAndGet();
                        }
                    }
                    return null;
                });
                Future<?> suspender = pool.submit(() -> {
                    barrier.await();
                    for (int i = 0; i < 20; i++) {
                        journal.suspendReplay(first.id(), "pause " + i);
                        journal.resumeReplay(first.id(), "resume " + i);
                        journal.suspendReplay(second.id(), "pause " + i);
                        journal.resumeReplay(second.id(), "resume " + i);
                    }
                    return null;
                });
                Future<?> reaper = pool.submit(() -> {
                    barrier.await();
                    for (int i = 0; i < 20; i++) {
                        journal.reap();
                        reapPasses.incrementAndGet();
                    }
                    return null;
                });
                admitter.get(15, TimeUnit.SECONDS);
                suspender.get(15, TimeUnit.SECONDS);
                reaper.get(15, TimeUnit.SECONDS);
            });
        } finally {
            pool.shutdownNow();
        }

        assertThat(boundViolations.get()).isZero();
        assertThat(reapPasses.get()).isEqualTo(20);
        assertThat(journal.size()).isLessThanOrEqualTo(maxEntries);
        // Both live claims survived every race: a protected record is never lost.
        for (String id : protectedIds) {
            AuditEntry retained = journal.find(id).orElseThrow();
            assertThat(retained.replay().state()).isEqualTo(ReplayState.IN_PROGRESS);
        }
        assertThat(journal.protectedCount()).isEqualTo(protectedIds.size());
        // The reaper ran with unexpired leases, so it produced no tombstone — and lost none.
        assertThat(journal.reapLog(maxEntries)).isEmpty();
    }

    /** Test-only clock whose instant can be advanced concurrently. */
    static final class TestClock extends Clock {

        private final AtomicReference<Instant> now;
        private final ZoneId zone = ZoneOffset.UTC;

        TestClock(Instant start) {
            this.now = new AtomicReference<>(start);
        }

        void advanceSeconds(long seconds) {
            now.updateAndGet(current -> current.plusSeconds(seconds));
        }

        @Override
        public ZoneId getZone() {
            return zone;
        }

        @Override
        public Clock withZone(ZoneId newZone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now.get();
        }
    }
}
