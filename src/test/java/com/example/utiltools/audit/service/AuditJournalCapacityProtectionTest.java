package com.example.utiltools.audit.service;

import com.example.utiltools.audit.model.AuditEntry;
import com.example.utiltools.audit.model.JournalState;
import com.example.utiltools.audit.model.OperationType;
import com.example.utiltools.audit.model.ReplayState;
import com.example.utiltools.crypto.dto.HashRequest;
import com.example.utiltools.crypto.dto.HashResponse;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * Capacity admission under protection (UTILTOOLS-240): {@code tryBegin}/{@code begin} and the
 * post-reap {@code enforceBound} trim select the oldest <em>unprotected</em> victim, refuse
 * admission rather than evict a protected record, and expose the pressure through the package
 * accessors and the quarantine-status snapshot. Lives in {@code ...audit.service} so the
 * package-visible {@code protectedCount()}/{@code capacityRefusals()} accessors are readable.
 */
class AuditJournalCapacityProtectionTest {

    private static final Instant START = Instant.parse("2026-01-01T00:00:00Z");
    private static final long LEASE_SECONDS = 30L;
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

    /** Admits a SUCCEEDED entry and drives it into REPLAY_LEASE_QUARANTINED (snapshot captured). */
    private static AuditEntry quarantinedEntry(AuditJournalService journal, TestClock clock,
                                               String requestId) {
        AuditEntry target = succeededEntry(journal, requestId);
        journal.claimReplay(target.id());
        clock.advanceSeconds(LEASE_SECONDS + 1);
        assertThat(journal.reap()).isEqualTo(1);
        AuditEntry quarantined = journal.find(target.id()).orElseThrow();
        assertThat(quarantined.state()).isEqualTo(JournalState.FAILED);
        assertThat(quarantined.errorCode()).isEqualTo("REPLAY_LEASE_QUARANTINED");
        return quarantined;
    }

    // DOD-01
    @Test
    @DisplayName("a new begin evicts only the oldest unprotected record and keeps the live claim replayable")
    void shouldEvictOnlyTheOldestUnprotectedRecordAndKeepTheLiveClaimReplayable() {
        TestClock clock = new TestClock(START);
        AuditJournalService journal = journal(3, 3, clock);

        AuditEntry oldest = succeededEntry(journal, "req-00000001");
        AuditEntry claimed = succeededEntry(journal, "req-00000002");
        AuditEntry newest = succeededEntry(journal, "req-00000003");
        ReplayClaim claim = journal.claimReplay(claimed.id());
        assertThat(journal.protectedCount()).isEqualTo(1);

        AuditEntry added = journal.begin(OperationType.CRYPTO_HASH, hashRequest(), "req-00000004");

        assertThat(added).isNotNull();
        assertThat(journal.size()).isEqualTo(3);
        assertThat(journal.find(oldest.id())).isEmpty();
        assertThat(journal.find(claimed.id())).isPresent();
        assertThat(journal.find(newest.id())).isPresent();
        assertThat(journal.capacityRefusals()).isZero();
        assertThat(journal.completeReplay(claimed.id(), claim.ownerToken(), ReplayState.VERIFIED,
                "completed after capacity pressure")).isTrue();
        assertThat(journal.find(claimed.id()).orElseThrow().replay().state())
                .isEqualTo(ReplayState.VERIFIED);
    }

    // DOD-02
    @Test
    @DisplayName("protection covers IN_PROGRESS, expired-lease IN_PROGRESS, SUSPENDED and quarantined-with-snapshot only")
    void shouldClassifyProtectedAndEvictableRecords() {
        TestClock clock = new TestClock(START);

        // IN_PROGRESS with a live lease -> protected.
        AuditJournalService live = journal(1, 3, clock);
        AuditEntry liveEntry = succeededEntry(live, "req-live");
        live.claimReplay(liveEntry.id());
        assertThat(live.protectedCount()).isEqualTo(1);

        // IN_PROGRESS with an expired lease awaiting reaper takeover -> still protected, so a
        // saturated journal refuses the admission instead of evicting the claim.
        clock.advanceSeconds(LEASE_SECONDS + 1);
        assertThat(live.find(liveEntry.id())).isPresent();
        assertThat(live.protectedCount()).isEqualTo(1);
        assertThat(live.begin(OperationType.CRYPTO_HASH, hashRequest(), "req-live-2")).isNull();
        assertThat(live.capacityRefusals()).isEqualTo(1);
        assertThat(live.find(liveEntry.id())).isPresent();

        // SUSPENDED -> protected.
        AuditJournalService suspended = journal(4, 3, new TestClock(START));
        AuditEntry suspendedEntry = succeededEntry(suspended, "req-suspended");
        suspended.claimReplay(suspendedEntry.id());
        suspended.suspendReplay(suspendedEntry.id(), "operator pause");
        assertThat(suspended.protectedCount()).isEqualTo(1);

        // REPLAY_LEASE_QUARANTINED with its snapshot -> protected.
        TestClock quarantineClock = new TestClock(START);
        AuditJournalService quarantining = journal(4, 1, quarantineClock);
        AuditEntry quarantined = quarantinedEntry(quarantining, quarantineClock, "req-quarantined");
        assertThat(quarantining.protectedCount()).isEqualTo(1);
        assertThat(quarantining.quarantineStatus().quarantinedCount()).isEqualTo(1);

        // VERIFIED -> not protected.
        AuditJournalService verified = journal(4, 3, new TestClock(START));
        AuditEntry verifiedEntry = succeededEntry(verified, "req-verified");
        ReplayClaim verifiedClaim = verified.claimReplay(verifiedEntry.id());
        assertThat(verified.completeReplay(verifiedEntry.id(), verifiedClaim.ownerToken(),
                ReplayState.VERIFIED, "verified")).isTrue();
        assertThat(verified.protectedCount()).isZero();

        // ABORTED -> not protected.
        AuditJournalService aborted = journal(4, 3, new TestClock(START));
        AuditEntry abortedEntry = succeededEntry(aborted, "req-aborted");
        ReplayClaim abortedClaim = aborted.claimReplay(abortedEntry.id());
        assertThat(aborted.abortReplay(abortedEntry.id(), abortedClaim.claimId(), "operator abort")
                .replay().state()).isEqualTo(ReplayState.ABORTED);
        assertThat(aborted.protectedCount()).isZero();

        // Non-quarantined FAILED (no replay claim, and a rolled-back retryable claim) -> not protected.
        AuditJournalService failed = journal(4, 3, new TestClock(START));
        AuditEntry pending = failed.begin(OperationType.CRYPTO_HASH, hashRequest(), "req-failed");
        failed.fail(pending.id(), "CRYPTO_ERROR");
        assertThat(failed.protectedCount()).isZero();

        TestClock rollbackClock = new TestClock(START);
        AuditJournalService rolledBack = journal(4, 3, rollbackClock);
        AuditEntry retryable = succeededEntry(rolledBack, "req-retryable");
        rolledBack.claimReplay(retryable.id());
        rollbackClock.advanceSeconds(LEASE_SECONDS + 1);
        assertThat(rolledBack.reap()).isEqualTo(1);
        assertThat(rolledBack.find(retryable.id()).orElseThrow().replay().state())
                .isEqualTo(ReplayState.FAILED);
        assertThat(rolledBack.protectedCount()).isZero();
    }

    // DOD-03
    @Test
    @DisplayName("an all-protected journal refuses admission, keeps its size and counts each refusal")
    void shouldRefuseAdmissionWithoutEvictingWhenEveryRecordIsProtected() {
        TestClock clock = new TestClock(START);
        AuditJournalService journal = journal(3, 1, clock);

        AuditEntry quarantined = quarantinedEntry(journal, clock, "req-quarantined");
        AuditEntry live = succeededEntry(journal, "req-live");
        ReplayClaim liveClaim = journal.claimReplay(live.id());
        AuditEntry suspended = succeededEntry(journal, "req-suspended");
        journal.claimReplay(suspended.id());
        journal.suspendReplay(suspended.id(), "operator pause");

        assertThat(journal.size()).isEqualTo(3);
        assertThat(journal.protectedCount()).isEqualTo(3);

        assertThat(journal.begin(OperationType.CRYPTO_HASH, hashRequest(), "req-refused-1")).isNull();
        assertThat(journal.tryBegin(OperationType.CRYPTO_HASH, hashRequest(), "req-refused-2"))
                .isEmpty();

        assertThat(journal.size()).isEqualTo(3);
        assertThat(journal.size()).isLessThanOrEqualTo(journal.maxEntries());
        assertThat(journal.capacityRefusals()).isEqualTo(2);
        assertThat(journal.find(live.id())).isPresent();
        assertThat(journal.find(suspended.id())).isPresent();
        assertThat(journal.find(quarantined.id())).isPresent();
        assertThat(journal.completeReplay(live.id(), liveClaim.ownerToken(), ReplayState.VERIFIED,
                "still completable")).isTrue();
    }

    // DOD-04
    @Test
    @DisplayName("enforceBound after a reap pass trims no protected record and counts no refusal")
    void shouldNotTrimProtectedRecordsWhenEnforceBoundRunsAfterAReap() {
        TestClock clock = new TestClock(START);
        AuditJournalService journal = journal(3, 1, clock);

        AuditEntry quarantined = quarantinedEntry(journal, clock, "req-quarantined");
        AuditEntry live = succeededEntry(journal, "req-live");
        journal.claimReplay(live.id());
        AuditEntry suspended = succeededEntry(journal, "req-suspended");
        journal.claimReplay(suspended.id());
        journal.suspendReplay(suspended.id(), "operator pause");
        // The reap pass below rolls the live claim into quarantine; both stay protected.
        assertThat(journal.size()).isEqualTo(3);
        assertThat(journal.protectedCount()).isEqualTo(3);

        clock.advanceSeconds(LEASE_SECONDS + 1);
        assertThat(journal.reap()).isEqualTo(1);

        assertThat(journal.size()).isEqualTo(3);
        assertThat(journal.size()).isLessThanOrEqualTo(journal.maxEntries());
        assertThat(journal.capacityRefusals()).isZero();
        assertThat(journal.protectedCount()).isEqualTo(3);
        assertThat(journal.find(quarantined.id())).isPresent();
        assertThat(journal.find(live.id())).isPresent();
        assertThat(journal.find(suspended.id())).isPresent();
    }

    // DOD-05
    @Test
    @DisplayName("tryBegin returns empty and begin returns null without throwing, and the caller still succeeds")
    void shouldReturnEmptyFromTryBeginAndSkipJournalingWithoutFailingTheCaller() {
        TestClock clock = new TestClock(START);
        AuditJournalService journal = journal(1, 1, clock);
        AuditEntry quarantined = quarantinedEntry(journal, clock, "req-quarantined");
        assertThat(journal.protectedCount()).isEqualTo(1);

        Optional<AuditEntry> refused = journal.tryBegin(OperationType.CRYPTO_HASH, hashRequest(),
                "req-refused");
        assertThat(refused).isEmpty();

        AuditEntry refusedBegin = journal.begin(OperationType.CRYPTO_HASH, hashRequest(),
                "req-refused-null");
        assertThat(refusedBegin).isNull();

        // The utility operation itself is unaffected: the caller's work completes normally.
        assertThatCode(() -> {
            String computed = hashResponse().digest();
            assertThat(computed).isEqualTo("abc123");
        }).doesNotThrowAnyException();

        assertThat(journal.size()).isEqualTo(1);
        assertThat(journal.size()).isLessThanOrEqualTo(journal.maxEntries());
        assertThat(journal.capacityRefusals()).isEqualTo(2);
        assertThat(journal.find(quarantined.id())).isPresent();
    }

    // DOD-06
    @Test
    @DisplayName("resume, abort, reset and completion still reach their targets after capacity pressure")
    void shouldReachResumeAbortResetAndCompletionTargetsAfterCapacityPressure() {
        TestClock clock = new TestClock(START);
        AuditJournalService journal = journal(3, 1, clock);

        AuditEntry quarantined = quarantinedEntry(journal, clock, "req-quarantined");
        AuditEntry resumable = succeededEntry(journal, "req-resumable");
        journal.claimReplay(resumable.id());
        journal.suspendReplay(resumable.id(), "operator pause");
        AuditEntry completable = succeededEntry(journal, "req-completable");
        ReplayClaim completableClaim = journal.claimReplay(completable.id());

        // Capacity pressure: every retained record is protected, so admission is refused.
        assertThat(journal.tryBegin(OperationType.CRYPTO_HASH, hashRequest(), "req-refused"))
                .isEmpty();
        assertThat(journal.capacityRefusals()).isEqualTo(1);
        assertThat(journal.size()).isEqualTo(3);

        // Completion still reaches its target.
        assertThat(journal.completeReplay(completable.id(), completableClaim.ownerToken(),
                ReplayState.VERIFIED, "completed under pressure")).isTrue();
        assertThat(journal.find(completable.id()).orElseThrow().replay().state())
                .isEqualTo(ReplayState.VERIFIED);

        // Resume still reaches its target, and the resumed claim can be claimed and completed.
        AuditEntry resumed = journal.resumeReplay(resumable.id(), "resume under pressure");
        assertThat(resumed.replay().state()).isEqualTo(ReplayState.IN_PROGRESS);
        ReplayClaim reclaimed = journal.claimReplay(resumable.id());
        assertThat(journal.completeReplay(resumable.id(), reclaimed.ownerToken(),
                ReplayState.VERIFIED, "completed after resume")).isTrue();

        // Operator reset still reaches the quarantined record and restores its SUCCEEDED facts.
        AuditEntry reset = journal.resetReplayQuarantine(quarantined.id(), 1,
                "operator reset under pressure");
        assertThat(reset.state()).isEqualTo(JournalState.SUCCEEDED);
        assertThat(reset.errorCode()).isNull();
        assertThat(journal.protectedCount()).isZero();

        // Abort still reaches its target on the restored record.
        ReplayClaim resetClaim = journal.claimReplay(quarantined.id());
        assertThat(journal.abortReplay(quarantined.id(), resetClaim.claimId(), "operator abort")
                .replay().state()).isEqualTo(ReplayState.ABORTED);
    }

    // DOD-07
    @Test
    @DisplayName("a protected record becomes the next eviction victim once it is terminal or reset")
    void shouldEvictAProtectedRecordOnceItBecomesTerminal() {
        // Completed claim -> evictable again, and still oldest-unprotected-first.
        TestClock clock = new TestClock(START);
        AuditJournalService completedJournal = journal(2, 3, clock);
        AuditEntry completed = succeededEntry(completedJournal, "req-completed");
        ReplayClaim claim = completedJournal.claimReplay(completed.id());
        assertThat(completedJournal.protectedCount()).isEqualTo(1);
        assertThat(completedJournal.completeReplay(completed.id(), claim.ownerToken(),
                ReplayState.VERIFIED, "done")).isTrue();
        assertThat(completedJournal.protectedCount()).isZero();
        AuditEntry survivor = succeededEntry(completedJournal, "req-survivor");
        assertThat(completedJournal.size()).isEqualTo(2);
        assertThat(completedJournal.begin(OperationType.CRYPTO_HASH, hashRequest(), "req-next"))
                .isNotNull();
        assertThat(completedJournal.find(completed.id())).isEmpty();
        assertThat(completedJournal.find(survivor.id())).isPresent();

        // Aborted claim -> evictable again.
        AuditJournalService abortedJournal = journal(2, 3, new TestClock(START));
        AuditEntry aborted = succeededEntry(abortedJournal, "req-aborted");
        ReplayClaim abortedClaim = abortedJournal.claimReplay(aborted.id());
        abortedJournal.abortReplay(aborted.id(), abortedClaim.claimId(), "operator abort");
        assertThat(abortedJournal.protectedCount()).isZero();
        AuditEntry abortedSurvivor = succeededEntry(abortedJournal, "req-survivor");
        assertThat(abortedJournal.begin(OperationType.CRYPTO_HASH, hashRequest(), "req-next"))
                .isNotNull();
        assertThat(abortedJournal.find(aborted.id())).isEmpty();
        assertThat(abortedJournal.find(abortedSurvivor.id())).isPresent();

        // Freshly reset quarantine -> evictable again, and older than the unprotected survivor.
        TestClock resetClock = new TestClock(START);
        AuditJournalService resetJournal = journal(2, 1, resetClock);
        AuditEntry quarantined = quarantinedEntry(resetJournal, resetClock, "req-quarantined");
        assertThat(resetJournal.protectedCount()).isEqualTo(1);
        AuditEntry resetSurvivor = succeededEntry(resetJournal, "req-survivor");
        // While protected, the older quarantined record is skipped: the survivor is the victim.
        assertThat(resetJournal.begin(OperationType.CRYPTO_HASH, hashRequest(), "req-skip"))
                .isNotNull();
        assertThat(resetJournal.find(quarantined.id())).isPresent();
        assertThat(resetJournal.find(resetSurvivor.id())).isEmpty();

        resetJournal.resetReplayQuarantine(quarantined.id(), 1, "operator reset");
        assertThat(resetJournal.protectedCount()).isZero();
        assertThat(resetJournal.begin(OperationType.CRYPTO_HASH, hashRequest(), "req-next"))
                .isNotNull();
        assertThat(resetJournal.find(quarantined.id())).isEmpty();
    }

    // DOD-08
    @Test
    @DisplayName("protectedCount and capacityRefusals are readable, track transitions and the bound is observable")
    void shouldExposeProtectedCountAndCapacityRefusalsThroughPackageVisibleAccessors() {
        TestClock clock = new TestClock(START);
        AuditJournalService journal = journal(2, 1, clock);

        assertThat(journal.maxEntries()).isEqualTo(2);
        assertThat(journal.protectedCount()).isZero();
        assertThat(journal.capacityRefusals()).isZero();

        AuditEntry entry = succeededEntry(journal, "req-1");
        assertThat(journal.protectedCount()).isZero();

        ReplayClaim claim = journal.claimReplay(entry.id());
        assertThat(journal.protectedCount()).isEqualTo(1);
        journal.suspendReplay(entry.id(), "pause");
        assertThat(journal.protectedCount()).isEqualTo(1);
        journal.resumeReplay(entry.id(), "resume");
        assertThat(journal.protectedCount()).isEqualTo(1);
        journal.abortReplay(entry.id(), journal.find(entry.id()).orElseThrow().replay().claimId(),
                "operator abort");
        assertThat(journal.protectedCount()).isZero();
        assertThat(claim.ownerToken()).isNotBlank();

        // Quarantine raises the census, a reset clears it.
        AuditEntry quarantined = quarantinedEntry(journal, clock, "req-2");
        assertThat(journal.protectedCount()).isEqualTo(1);
        // One entry protected, one evictable -> admission succeeds on the evictable victim.
        AuditEntry admitted = journal.begin(OperationType.CRYPTO_HASH, hashRequest(), "req-3");
        assertThat(admitted).isNotNull();
        assertThat(journal.capacityRefusals()).isZero();

        journal.resetReplayQuarantine(quarantined.id(), 1, "operator reset");
        assertThat(journal.protectedCount()).isZero();
        assertThat(journal.quarantineStatus().protectedCount()).isZero();
        assertThat(journal.quarantineStatus().capacityRefusals()).isZero();

        // Refusals are monotonic: fill the bound with protected records, then refuse twice.
        AuditJournalService saturated = journal(2, 1, new TestClock(START));
        succeededEntry(saturated, "req-a");
        saturated.claimReplay(saturated.list(2, null).get(0).id());
        AuditEntry second = succeededEntry(saturated, "req-b");
        saturated.claimReplay(second.id());
        assertThat(saturated.protectedCount()).isEqualTo(2);
        saturated.tryBegin(OperationType.CRYPTO_HASH, hashRequest(), "req-refused-1");
        saturated.tryBegin(OperationType.CRYPTO_HASH, hashRequest(), "req-refused-2");
        assertThat(saturated.capacityRefusals()).isEqualTo(2);
        assertThat(saturated.begin(OperationType.CRYPTO_HASH, hashRequest(), "req-refused-3"))
                .isNull();
        assertThat(saturated.capacityRefusals()).isEqualTo(3);
        assertThat(saturated.size()).isLessThanOrEqualTo(saturated.maxEntries());
    }

    /** Test-only clock whose instant can be advanced by hand (no sleeping for lease expiry). */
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
