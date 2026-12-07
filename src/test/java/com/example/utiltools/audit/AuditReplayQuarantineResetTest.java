package com.example.utiltools.audit;

import com.example.utiltools.audit.dto.QuarantineStatusResponse;
import com.example.utiltools.audit.model.AuditEntry;
import com.example.utiltools.audit.model.JournalState;
import com.example.utiltools.audit.model.OperationType;
import com.example.utiltools.audit.model.ReapReason;
import com.example.utiltools.audit.model.ReapRecord;
import com.example.utiltools.audit.model.ReplayResetRecord;
import com.example.utiltools.audit.model.ReplayState;
import com.example.utiltools.audit.service.AuditJournalService;
import com.example.utiltools.audit.service.ReplayClaim;
import com.example.utiltools.common.AuditEntryNotFoundException;
import com.example.utiltools.common.ReplayConflictException;
import com.example.utiltools.crypto.dto.HashRequest;
import com.example.utiltools.crypto.dto.HashResponse;
import com.example.utiltools.crypto.service.CryptoService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Contracts of the operator-fenced replay-quarantine reset (UTILTOOLS-167): one locked,
 * fence-gated transition that restores a quarantined entry's pre-quarantine {@code SUCCEEDED}
 * facts, keeps the audit trail honest (reap tombstone untouched, append-only quarantine count,
 * exactly one payload-free reset row) and refuses without mutating a single byte.
 */
class AuditReplayQuarantineResetTest {

    private static final Instant START = Instant.parse("2026-01-01T00:00:00Z");
    private static final long LEASE_SECONDS = 30L;
    private static final long RETRY_BACKOFF_WAIT_SECONDS = 2L;
    private static final long STALE_SECONDS = 300L;
    private static final int MAX_ENTRIES = 50;
    private static final int MAX_REPLAY_BYTES = 65536;
    private static final int THRESHOLD = 3;

    private MutableAuditClock clock;
    private AuditJournalService journal;
    private CryptoService cryptoService;

    @BeforeEach
    void setUp() {
        clock = new MutableAuditClock(START);
        journal = new AuditJournalService(new ObjectMapper(), MAX_ENTRIES, MAX_REPLAY_BYTES,
                STALE_SECONDS, LEASE_SECONDS, clock);
        cryptoService = new CryptoService();
    }

    private static HashRequest hashRequest() {
        return new HashRequest("SHA-256", "Hello World", "super-secret-key");
    }

    private HashResponse hashResponse() {
        return cryptoService.hash(hashRequest());
    }

    private AuditEntry succeeded(String requestId) {
        AuditEntry pending = journal.begin(OperationType.CRYPTO_HASH, hashRequest(), requestId);
        return journal.succeed(pending.id(), hashResponse());
    }

    /** Drives one entry through {@code THRESHOLD} expired replay leases into quarantine. */
    private void quarantine(String id) {
        for (int attempt = 1; attempt <= THRESHOLD; attempt++) {
            journal.claimReplay(id);
            clock.advanceSeconds(LEASE_SECONDS);
            assertThat(journal.reap()).isEqualTo(1);
            clock.advanceSeconds(RETRY_BACKOFF_WAIT_SECONDS);
        }
        AuditEntry quarantined = journal.find(id).orElseThrow();
        assertThat(quarantined.state()).isEqualTo(JournalState.FAILED);
        assertThat(quarantined.errorCode()).isEqualTo(ReapReason.REPLAY_LEASE_QUARANTINED.name());
    }

    /** Everything a refusal must leave untouched. */
    private String fingerprint(String id) {
        AuditEntry entry = journal.find(id).orElse(null);
        List<ReapRecord> reaps = journal.reapLog(MAX_ENTRIES);
        List<ReplayResetRecord> resets = journal.resetLog(MAX_ENTRIES);
        QuarantineStatusResponse status = journal.quarantineStatus();
        return String.valueOf(entry) + '|' + reaps + '|' + resets + '|' + status;
    }

    @Test
    @DisplayName("reset restores the captured SUCCEEDED snapshot and the entry is replayable again")
    void resetRestoresPreQuarantineSnapshot() {
        AuditEntry original = succeeded("req-reset-01");
        Instant completedAt = original.completedAt();
        assertThat(original.replayable()).isTrue();

        quarantine(original.id());
        AuditEntry quarantined = journal.find(original.id()).orElseThrow();
        assertThat(quarantined.result()).isNull();
        assertThat(quarantined.replay().state()).isEqualTo(ReplayState.FAILED);
        assertThat(quarantined.replay().nextRetryAt()).isNull();
        assertThat(quarantined.replay().leaseExpiresAt()).isNull();
        assertThat(quarantined.replay().claimId()).isNull();
        assertThat(journal.quarantineStatus().totalExpirationCount()).isEqualTo(THRESHOLD);
        assertThat(journal.quarantineStatus().quarantinedCount()).isEqualTo(1);
        assertThat(journal.reapLog(MAX_ENTRIES)).hasSize(THRESHOLD);

        clock.advanceSeconds(1);
        AuditEntry restored = journal.resetReplayQuarantine(original.id(), THRESHOLD,
                "operator confirmed the worker is gone");

        assertThat(restored.id()).isEqualTo(original.id());
        assertThat(restored.requestId()).isEqualTo(original.requestId());
        assertThat(restored.operation()).isEqualTo(OperationType.CRYPTO_HASH);
        assertThat(restored.state()).isEqualTo(JournalState.SUCCEEDED);
        assertThat(restored.completedAt()).isEqualTo(completedAt);
        assertThat(restored.result()).isEqualTo(original.result());
        assertThat(restored.errorCode()).isNull();
        assertThat(restored.replayable()).isTrue();
        assertThat(restored.request()).isEqualTo(original.request());

        // the terminal FAILED replay record is left exactly as the quarantine wrote it
        assertThat(restored.replay().state()).isEqualTo(ReplayState.FAILED);
        assertThat(restored.replay().claimId()).isNull();
        assertThat(restored.replay().leaseExpiresAt()).isNull();
        assertThat(restored.replay().nextRetryAt()).isNull();

        // audit honesty: the quarantine tombstone is not rewritten or removed
        assertThat(journal.reapLog(MAX_ENTRIES)).hasSize(THRESHOLD);
        List<ReapRecord> tombstones =
                journal.reapLog(MAX_ENTRIES, ReapReason.REPLAY_LEASE_QUARANTINED);
        assertThat(tombstones).hasSize(1);
        assertThat(tombstones.get(0).detail())
                .isEqualTo("replay lease expired 3 times; entry quarantined");
        assertThat(tombstones.get(0).status()).isEqualTo("REAPED");

        // exactly one payload-free RESET row
        List<ReplayResetRecord> resets = journal.resetLog(MAX_ENTRIES);
        assertThat(resets).hasSize(1);
        ReplayResetRecord row = resets.get(0);
        assertThat(row.status()).isEqualTo("RESET");
        assertThat(row.entryId()).isEqualTo(original.id());
        assertThat(row.operation()).isEqualTo(OperationType.CRYPTO_HASH);
        assertThat(row.previousExhaustionCount()).isEqualTo(THRESHOLD);
        assertThat(row.threshold()).isEqualTo(THRESHOLD);
        assertThat(row.reason()).isEqualTo("operator confirmed the worker is gone");
        assertThat(row.resetAt()).isAfter(START);

        // counters stay truthful: the reset entry contributes 0 expirations, the tombstone counts
        QuarantineStatusResponse status = journal.quarantineStatus();
        assertThat(status.totalExpirationCount()).isZero();
        assertThat(status.quarantinedCount()).isEqualTo(1);
        assertThat(status.threshold()).isEqualTo(THRESHOLD);

        // and the entry is genuinely replayable again, not merely relabelled
        ReplayClaim claim = journal.claimReplay(original.id());
        assertThat(claim).isNotNull();
        assertThat(journal.completeReplay(original.id(), claim.ownerToken(), ReplayState.VERIFIED,
                "results match")).isTrue();
        assertThat(journal.find(original.id()).orElseThrow().replay().state())
                .isEqualTo(ReplayState.VERIFIED);

        // a repeated reset carrying the pre-reset fence is refused and adds no row
        assertThatThrownBy(() -> journal.resetReplayQuarantine(original.id(), THRESHOLD, "again"))
                .isInstanceOf(ReplayConflictException.class);
        assertThat(journal.resetLog(MAX_ENTRIES)).hasSize(1);
    }

    @Test
    @DisplayName("every refusal answers 404/409 and leaves the journal byte-identical")
    void refusalsNeverMutateTheJournal() {
        AuditEntry quarantined = succeeded("req-reset-02");
        quarantine(quarantined.id());
        String quarantinedPrint = fingerprint(quarantined.id());

        // 404: unknown id
        assertThatThrownBy(() -> journal.resetReplayQuarantine("does-not-exist", 1, null))
                .isInstanceOf(AuditEntryNotFoundException.class);
        assertThatThrownBy(() -> journal.resetReplayQuarantine(null, 1, null))
                .isInstanceOf(AuditEntryNotFoundException.class);
        assertThat(fingerprint(quarantined.id())).isEqualTo(quarantinedPrint);

        // 409: stale fence (never zero-in on a value the operator did not observe)
        for (int stale : new int[] {1, 2, THRESHOLD + 1, THRESHOLD * 10}) {
            assertThatThrownBy(() -> journal.resetReplayQuarantine(quarantined.id(), stale, null))
                    .isInstanceOf(ReplayConflictException.class)
                    .hasMessageContaining("stale expectedExhaustionCount");
            assertThat(fingerprint(quarantined.id())).isEqualTo(quarantinedPrint);
        }

        // 409: a healthy SUCCEEDED entry is not quarantined
        AuditEntry healthy = succeeded("req-reset-03");
        String healthyPrint = fingerprint(healthy.id());
        assertThatThrownBy(() -> journal.resetReplayQuarantine(healthy.id(), 1, null))
                .isInstanceOf(ReplayConflictException.class)
                .hasMessageContaining("not replay-lease quarantined");
        assertThat(fingerprint(healthy.id())).isEqualTo(healthyPrint);

        // 409: a plain FAILED entry is not quarantined either
        AuditEntry failed = journal.begin(OperationType.CRYPTO_HASH, hashRequest(), "req-reset-04");
        assertThat(journal.fail(failed.id(), "boom").state()).isEqualTo(JournalState.FAILED);
        String failedPrint = fingerprint(failed.id());
        assertThatThrownBy(() -> journal.resetReplayQuarantine(failed.id(), 1, null))
                .isInstanceOf(ReplayConflictException.class);
        assertThat(fingerprint(failed.id())).isEqualTo(failedPrint);

        // 409: a live claim on a healthy entry is refused and the claim survives
        AuditEntry liveClaimed = succeeded("req-reset-05");
        ReplayClaim claim = journal.claimReplay(liveClaimed.id());
        String livePrint = fingerprint(liveClaimed.id());
        assertThatThrownBy(() -> journal.resetReplayQuarantine(liveClaimed.id(), 0, null))
                .isInstanceOf(ReplayConflictException.class);
        assertThat(fingerprint(liveClaimed.id())).isEqualTo(livePrint);
        assertThat(journal.find(liveClaimed.id()).orElseThrow().replay().state())
                .isEqualTo(ReplayState.IN_PROGRESS);
        assertThat(journal.completeReplay(liveClaimed.id(), claim.ownerToken(), ReplayState.VERIFIED,
                "ok")).isTrue();

        // 404: an evicted id is indistinguishable from an unknown one
        AuditJournalService small = new AuditJournalService(new ObjectMapper(), 1, MAX_REPLAY_BYTES,
                STALE_SECONDS, LEASE_SECONDS, clock);
        AuditEntry evicted = small.begin(OperationType.CRYPTO_HASH, hashRequest(), "req-reset-06");
        small.begin(OperationType.CRYPTO_HASH, hashRequest(), "req-reset-07");
        assertThat(small.find(evicted.id())).isEmpty();
        assertThatThrownBy(() -> small.resetReplayQuarantine(evicted.id(), 1, null))
                .isInstanceOf(AuditEntryNotFoundException.class);
        assertThat(small.resetLog(MAX_ENTRIES)).isEmpty();
        assertThat(small.reapLog(MAX_ENTRIES)).isEmpty();
    }

    @Test
    @DisplayName("the defensive guards refuse a live claim or a missing snapshot without mutating")
    void defensiveGuardsRefuseWithoutMutating() throws Exception {
        AuditEntry entry = succeeded("req-reset-08");
        quarantine(entry.id());

        Field entriesField = AuditJournalService.class.getDeclaredField("entries");
        entriesField.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<String, Object> entries = (Map<String, Object>) entriesField.get(journal);
        Object record = entries.get(entry.id());
        Field replayField = record.getClass().getDeclaredField("replay");
        replayField.setAccessible(true);
        Field snapshotField = record.getClass().getDeclaredField("quarantineSnapshot");
        snapshotField.setAccessible(true);

        Object terminalReplay = replayField.get(record);
        String before = fingerprint(entry.id());
        replayField.set(record, new com.example.utiltools.audit.model.ReplayRecord(
                ReplayState.IN_PROGRESS, Instant.parse("2026-01-01T00:05:41Z"), "live claim",
                Instant.parse("2026-01-01T00:06:11Z"), null, "claim-defensive"));
        assertThatThrownBy(() -> journal.resetReplayQuarantine(entry.id(), THRESHOLD, null))
                .isInstanceOf(ReplayConflictException.class)
                .hasMessageContaining("live replay claim");
        replayField.set(record, terminalReplay);
        assertThat(fingerprint(entry.id())).isEqualTo(before);

        Object snapshot = snapshotField.get(record);
        snapshotField.set(record, null);
        assertThatThrownBy(() -> journal.resetReplayQuarantine(entry.id(), THRESHOLD, null))
                .isInstanceOf(ReplayConflictException.class)
                .hasMessageContaining("no pre-quarantine snapshot");
        snapshotField.set(record, snapshot);
        assertThat(fingerprint(entry.id())).isEqualTo(before);

        // with both guards satisfied the very same entry resets
        assertThat(journal.resetReplayQuarantine(entry.id(), THRESHOLD, "restored").state())
                .isEqualTo(JournalState.SUCCEEDED);
    }

    @Test
    @DisplayName("50 racing resets yield exactly one winner and exactly one RESET row")
    void concurrentResetsHaveASingleWinner() throws Exception {
        AuditEntry entry = succeeded("req-reset-09");
        quarantine(entry.id());
        int racers = 50;

        CyclicBarrier barrier = new CyclicBarrier(racers);
        ExecutorService pool = Executors.newFixedThreadPool(racers);
        AtomicInteger wins = new AtomicInteger();
        AtomicInteger conflicts = new AtomicInteger();
        List<Future<?>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < racers; i++) {
                futures.add(pool.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    try {
                        journal.resetReplayQuarantine(entry.id(), THRESHOLD, "race");
                        wins.incrementAndGet();
                    } catch (ReplayConflictException expected) {
                        conflicts.incrementAndGet();
                    }
                    return null;
                }));
            }
            for (Future<?> future : futures) {
                future.get(30, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(wins.get()).isEqualTo(1);
        assertThat(conflicts.get()).isEqualTo(racers - 1);
        assertThat(journal.resetLog(MAX_ENTRIES)).hasSize(1);
        AuditEntry restored = journal.find(entry.id()).orElseThrow();
        assertThat(restored.state()).isEqualTo(JournalState.SUCCEEDED);
        assertRestoredResult(restored);
        assertThat(restored.errorCode()).isNull();
    }

    @Test
    @DisplayName("reset racing claims serializes under the lock and leaves a claimable entry")
    void resetVersusClaimRaceStaysConsistent() throws Exception {
        AuditEntry entry = succeeded("req-reset-10");
        quarantine(entry.id());
        int resets = 30;
        int claims = 30;
        int racers = resets + claims;

        CyclicBarrier barrier = new CyclicBarrier(racers);
        ExecutorService pool = Executors.newFixedThreadPool(racers);
        AtomicInteger resetWins = new AtomicInteger();
        AtomicInteger resetConflicts = new AtomicInteger();
        AtomicInteger claimWins = new AtomicInteger();
        List<Future<?>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < resets; i++) {
                futures.add(pool.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    try {
                        journal.resetReplayQuarantine(entry.id(), THRESHOLD, "race");
                        resetWins.incrementAndGet();
                    } catch (ReplayConflictException expected) {
                        resetConflicts.incrementAndGet();
                    }
                    return null;
                }));
            }
            for (int i = 0; i < claims; i++) {
                futures.add(pool.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    try {
                        if (journal.claimReplay(entry.id()) != null) {
                            claimWins.incrementAndGet();
                        }
                    } catch (ReplayConflictException expected) {
                        // quarantined or already claimed
                    }
                    return null;
                }));
            }
            for (Future<?> future : futures) {
                future.get(30, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(resetWins.get()).isEqualTo(1);
        assertThat(resetConflicts.get()).isEqualTo(resets - 1);
        // the lock admits at most one live claim, and only after the winning reset
        assertThat(claimWins.get()).isLessThanOrEqualTo(1);
        assertThat(journal.resetLog(MAX_ENTRIES)).hasSize(1);

        AuditEntry afterRace = journal.find(entry.id()).orElseThrow();
        assertThat(afterRace.state()).isEqualTo(JournalState.SUCCEEDED);
        assertThat(afterRace.errorCode()).isNull();
        assertRestoredResult(afterRace);
        assertThat(afterRace.completedAt()).isNotNull();

        if (afterRace.replay().state() == ReplayState.IN_PROGRESS) {
            clock.advanceSeconds(LEASE_SECONDS);
            journal.reap();
            clock.advanceSeconds(RETRY_BACKOFF_WAIT_SECONDS);
        }

        ReplayClaim fresh = journal.claimReplay(entry.id());
        assertThat(fresh).isNotNull();
        assertThat(journal.completeReplay(entry.id(), fresh.ownerToken(), ReplayState.VERIFIED,
                "results match")).isTrue();
        assertThat(journal.find(entry.id()).orElseThrow().state())
                .isEqualTo(JournalState.SUCCEEDED);
        assertThat(journal.find(entry.id()).orElseThrow().replay().state())
                .isEqualTo(ReplayState.VERIFIED);
    }

    @Test
    @DisplayName("the reset log is bounded, oldest-first, and clamps its read limit")
    void resetLogIsBoundedAndClamped() {
        AuditJournalService small = new AuditJournalService(new ObjectMapper(), 2, MAX_REPLAY_BYTES,
                STALE_SECONDS, LEASE_SECONDS, clock);
        List<String> resetIds = new ArrayList<>();
        for (int i = 1; i <= 3; i++) {
            AuditEntry pending = small.begin(OperationType.CRYPTO_HASH, hashRequest(),
                    "req-bounded-0" + i);
            AuditEntry done = small.succeed(pending.id(), hashResponse());
            for (int attempt = 1; attempt <= THRESHOLD; attempt++) {
                small.claimReplay(done.id());
                clock.advanceSeconds(LEASE_SECONDS);
                small.reap();
                clock.advanceSeconds(RETRY_BACKOFF_WAIT_SECONDS);
            }
            clock.advanceSeconds(1);
            small.resetReplayQuarantine(done.id(), THRESHOLD, "reset " + i);
            resetIds.add(done.id());
        }

        List<ReplayResetRecord> rows = small.resetLog(MAX_ENTRIES);
        assertThat(rows).hasSize(2);
        assertThat(rows).extracting(ReplayResetRecord::entryId)
                .containsExactly(resetIds.get(2), resetIds.get(1));
        assertThat(small.resetLog(0)).hasSize(1);
        assertThat(small.resetLog(-5)).hasSize(1);
        for (ReplayResetRecord row : rows) {
            assertThat(row.status()).isEqualTo("RESET");
            assertThat(row.reason()).startsWith("reset ");
            assertThat(row.reason().length())
                    .isLessThanOrEqualTo(com.example.utiltools.audit.model.ReplayAbortRecord
                            .MAX_REASON_LENGTH);
            assertThat(row.resetAt()).isNotNull();
        }
    }

    /** The replayed result round-trips through JSON, so compare it structurally. */
    private void assertRestoredResult(AuditEntry entry) {
        ObjectMapper mapper = new ObjectMapper();
        assertThat((Object) mapper.valueToTree(entry.result()))
                .isEqualTo(mapper.valueToTree(hashResponse()));
    }
}
