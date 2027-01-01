package com.example.utiltools.audit;

import com.example.utiltools.audit.model.AuditEntry;
import com.example.utiltools.audit.model.JournalState;
import com.example.utiltools.audit.model.OperationType;
import com.example.utiltools.audit.model.ReapReason;
import com.example.utiltools.audit.model.ReplayBackoffResetRecord;
import com.example.utiltools.audit.model.ReplayState;
import com.example.utiltools.audit.service.AuditJournalService;
import com.example.utiltools.audit.service.AuditReplayService;
import com.example.utiltools.audit.service.AuditedOperations;
import com.example.utiltools.audit.service.ReplayClaim;
import com.example.utiltools.common.AuditEntryNotFoundException;
import com.example.utiltools.common.ReplayConflictException;
import com.example.utiltools.crypto.dto.HashRequest;
import com.example.utiltools.crypto.service.CryptoService;
import com.example.utiltools.datetime.service.DateTimeService;
import com.example.utiltools.json.service.JsonService;
import com.example.utiltools.text.service.TextService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.time.Duration;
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
 * Journal-level contract of the operator-fenced replay backoff override (REQ-02..REQ-06): one
 * locked, exact-fence clear of {@code replay.nextRetryAt} that preserves the replay-lease
 * exhaustion counter, the quarantine accounting and every other replay field, answers in a fixed
 * eight-guard order, journals one payload-free {@code BACKOFF_RESET} row per success and one
 * {@code AUDIT_REPLAY_BACKOFF_RESET} audit entry per attempt, and serializes with
 * {@code claimReplay} and the reaper so exactly one transition wins.
 */
class AuditReplayBackoffResetTest {

    private static final Instant START = Instant.parse("2026-01-01T00:00:00Z");
    private static final long LEASE_SECONDS = 30L;
    private static final long STALE_PENDING_SECONDS = 300L;
    private static final int MAX_ENTRIES = 50;
    private static final int MAX_REPLAY_BYTES = 65536;
    private static final int THRESHOLD = 3;
    private static final long BACKOFF_BASE_MS = 1000L;
    private static final long BACKOFF_MAX_MS = 60000L;

    private static final CryptoService CRYPTO = new CryptoService();

    /** Same module set the Spring context wires, so {@code Instant} payloads serialize. */
    private final ObjectMapper objectMapper = new ObjectMapper().findAndRegisterModules();

    private MutableAuditClock clock;
    private AuditJournalService journal;
    private AuditReplayService replayService;

    @BeforeEach
    void setUp() {
        clock = new MutableAuditClock(START);
        journal = newJournal(MAX_ENTRIES);
        replayService = newReplayService(journal);
    }

    private AuditJournalService newJournal(int maxEntries) {
        return new AuditJournalService(objectMapper, maxEntries, MAX_REPLAY_BYTES,
                STALE_PENDING_SECONDS, LEASE_SECONDS, THRESHOLD, BACKOFF_BASE_MS, BACKOFF_MAX_MS,
                clock);
    }

    private AuditReplayService newReplayService(AuditJournalService target) {
        AuditedOperations operations = new AuditedOperations(new DateTimeService(),
                new CryptoService(), new JsonService(objectMapper), new TextService(), target);
        return new AuditReplayService(target, operations, objectMapper);
    }

    private static HashRequest request() {
        return new HashRequest("SHA-256", "Hello World", "super-secret-key");
    }

    private AuditEntry succeeded(AuditJournalService target, String requestId) {
        AuditEntry entry = target.begin(OperationType.CRYPTO_HASH, request(), requestId);
        target.succeed(entry.id(), CRYPTO.hash(request()));
        return target.find(entry.id()).orElseThrow();
    }

    /** One lapsed claim has been rolled back, so a single backoff deadline is pending. */
    private AuditEntry waiting(AuditJournalService target, String requestId) {
        AuditEntry entry = succeeded(target, requestId);
        target.claimReplay(entry.id());
        clock.advanceSeconds(LEASE_SECONDS + 1L);
        target.reap();
        AuditEntry after = target.find(entry.id()).orElseThrow();
        assertThat(after.replay().state()).isEqualTo(ReplayState.FAILED);
        assertThat(after.replay().nextRetryAt()).isNotNull();
        return after;
    }

    private AuditEntry waiting(String requestId) {
        return waiting(journal, requestId);
    }

    /** Rolls one entry back until the quarantine threshold is reached. */
    private AuditEntry quarantined(String requestId) throws Exception {
        AuditEntry entry = succeeded(journal, requestId);
        for (int attempt = 0; attempt <= THRESHOLD && !isQuarantined(entry.id()); attempt++) {
            AuditEntry current = journal.find(entry.id()).orElseThrow();
            if (current.replay() != null && current.replay().nextRetryAt() != null) {
                advancePast(current.replay().nextRetryAt());
            }
            journal.claimReplay(entry.id());
            clock.advanceSeconds(LEASE_SECONDS + 1L);
            journal.reap();
        }
        assertThat(isQuarantined(entry.id())).isTrue();
        return journal.find(entry.id()).orElseThrow();
    }

    private boolean isQuarantined(String id) throws Exception {
        return (Boolean) field(recordOf(journal, id), "replayLeaseQuarantined");
    }

    private void advancePast(Instant deadline) {
        clock.advanceSeconds(Duration.between(clock.instant(), deadline).getSeconds() + 1L);
    }

    private static Object recordOf(AuditJournalService target, String id) throws Exception {
        Field entriesField = AuditJournalService.class.getDeclaredField("entries");
        entriesField.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<String, Object> entries = (Map<String, Object>) entriesField.get(target);
        Object record = entries.get(id);
        assertThat(record).isNotNull();
        return record;
    }

    private static Object field(Object target, String name) throws Exception {
        Field declared = target.getClass().getDeclaredField(name);
        declared.setAccessible(true);
        return declared.get(target);
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field declared = target.getClass().getDeclaredField(name);
        declared.setAccessible(true);
        declared.set(target, value);
    }

    /** Every byte a refused clear must leave untouched: entry, replay record, counters and logs. */
    private String fingerprint(String id) throws Exception {
        Object record = recordOf(journal, id);
        return journal.find(id).orElse(null)
                + "|replay=" + field(record, "replay")
                + "|exhaustion=" + field(record, "replayLeaseExhaustionCount")
                + "|quarantined=" + field(record, "replayLeaseQuarantined")
                + "|owner=" + field(record, "replayOwnerToken")
                + "|snapshot=" + field(record, "quarantineSnapshot")
                + "|manual=" + field(record, "manualReapRequested")
                + "|reapLog=" + journal.reapLog(MAX_ENTRIES)
                + "|resetLog=" + journal.resetLog(MAX_ENTRIES)
                + "|abortLog=" + journal.abortLog(MAX_ENTRIES)
                + "|backoffResetLog=" + journal.backoffResetLog(MAX_ENTRIES);
    }

    // ------------------------------------------------------------------ guard chain (DOD-04)

    @Test
    @DisplayName("the clear answers in the pinned guard order and every guard is reachable")
    void guardOrderIsFixedAndEveryGuardIsReachable() throws Exception {
        // guard 1: unknown id
        assertThatThrownBy(() -> journal.resetReplayBackoff("no-such-entry", START, "note"))
                .isInstanceOf(AuditEntryNotFoundException.class)
                .hasMessageContaining("no-such-entry");

        // guard 1 again, for an id evicted out of the journal by the oversize reclaim pass
        AuditEntry oversize = journal.begin(OperationType.CRYPTO_HASH,
                new HashRequest("SHA-256", "x".repeat(MAX_REPLAY_BYTES + 1), null),
                "guard-evict01");
        journal.succeed(oversize.id(), CRYPTO.hash(request()));
        journal.reap();
        assertThat(journal.find(oversize.id())).isEmpty();
        assertThatThrownBy(() -> journal.resetReplayBackoff(oversize.id(), START, "note"))
                .isInstanceOf(AuditEntryNotFoundException.class);

        // guard 2: the entry was never claimed, so there is no replay record to clear
        AuditEntry neverClaimed = succeeded(journal, "guard-02");
        assertThat(neverClaimed.replay()).isNull();
        assertThatThrownBy(() -> journal.resetReplayBackoff(neverClaimed.id(), START, "note"))
                .isInstanceOf(ReplayConflictException.class)
                .hasMessageContaining("no replay record is present to clear a backoff on");

        // guard 3 outranks guard 4: a quarantined entry is FAILED too, and the quarantine message
        // is the one that must answer
        AuditEntry quarantined = quarantined("guard-03");
        assertThat(quarantined.state()).isEqualTo(JournalState.FAILED);
        assertThat(quarantined.replay().nextRetryAt()).isNull();
        assertThatThrownBy(() -> journal.resetReplayBackoff(quarantined.id(), START, "note"))
                .isInstanceOf(ReplayConflictException.class)
                .hasMessageContaining("replay-lease quarantined")
                .hasMessageContaining("/replay/reset");

        // guard 4 outranks guard 5: an entry that is not SUCCEEDED answers with the entry-state
        // message even while it holds a live claim (forced through the private base record, the
        // way a non-SUCCEEDED entry could carry a replay record at all)
        AuditEntry liveClaim = succeeded(journal, "guard-04");
        journal.claimReplay(liveClaim.id());
        Object liveRecord = recordOf(journal, liveClaim.id());
        Object liveBase = field(liveRecord, "base");
        AuditEntry failed = new AuditEntry(liveClaim.id(), liveClaim.requestId(),
                liveClaim.operation(), JournalState.FAILED, liveClaim.createdAt(),
                liveClaim.completedAt(), liveClaim.request(), liveClaim.result(), "BAD_REQUEST",
                liveClaim.replayable(), liveClaim.replay());
        setField(liveRecord, "base", failed);
        assertThatThrownBy(() -> journal.resetReplayBackoff(liveClaim.id(), START, "note"))
                .isInstanceOf(ReplayConflictException.class)
                .hasMessageContaining("entry is FAILED and holds no replay backoff to reset");
        setField(liveRecord, "base", liveBase);

        // guard 5: a live claim, and a suspended claim, are both refused here (the replay state is
        // one field, so IN_PROGRESS and SUSPENDED share the guard)
        assertThatThrownBy(() -> journal.resetReplayBackoff(liveClaim.id(), START, "note"))
                .isInstanceOf(ReplayConflictException.class)
                .hasMessageContaining("replay is IN_PROGRESS and holds no backoff deadline to reset");
        journal.suspendReplay(liveClaim.id(), "operator paused the claim");
        assertThat(journal.find(liveClaim.id()).orElseThrow().replay().state())
                .isEqualTo(ReplayState.SUSPENDED);
        assertThatThrownBy(() -> journal.resetReplayBackoff(liveClaim.id(), START, "note"))
                .isInstanceOf(ReplayConflictException.class)
                .hasMessageContaining("replay is SUSPENDED and holds no backoff deadline to reset");

        // guard 6: a FAILED replay record that carries no deadline at all
        AuditEntry completedFailed = succeeded(journal, "guard-06");
        ReplayClaim failedClaim = journal.claimReplay(completedFailed.id());
        assertThat(journal.completeReplay(completedFailed.id(), failedClaim.ownerToken(),
                ReplayState.FAILED, "operation threw")).isTrue();
        assertThat(journal.find(completedFailed.id()).orElseThrow().replay().nextRetryAt()).isNull();
        assertThatThrownBy(() -> journal.resetReplayBackoff(completedFailed.id(), START, "note"))
                .isInstanceOf(ReplayConflictException.class)
                .hasMessageContaining("no replay backoff deadline is pending");

        // guard 7: the deadline has already elapsed
        AuditEntry elapsed = waiting("guard-07");
        Instant elapsedDeadline = elapsed.replay().nextRetryAt();
        advancePast(elapsedDeadline);
        assertThatThrownBy(() -> journal.resetReplayBackoff(elapsed.id(), elapsedDeadline, "note"))
                .isInstanceOf(ReplayConflictException.class)
                .hasMessageContaining("has already elapsed");
        clock.reset(elapsedDeadline.minusSeconds(1L));

        // guard 8: the fence must match the observed deadline exactly
        assertThatThrownBy(() -> journal.resetReplayBackoff(elapsed.id(),
                elapsedDeadline.plusSeconds(1L), "note"))
                .isInstanceOf(ReplayConflictException.class)
                .hasMessageContaining("stale expectedNextRetryAt")
                .hasMessageContaining("; observed " + elapsedDeadline);
        assertThatThrownBy(() -> journal.resetReplayBackoff(elapsed.id(), null, "note"))
                .isInstanceOf(ReplayConflictException.class)
                .hasMessageContaining("stale expectedNextRetryAt null");

        // and with the exact fence the very same entry clears
        AuditEntry cleared = journal.resetReplayBackoff(elapsed.id(), elapsedDeadline, "note");
        assertThat(cleared.replay().nextRetryAt()).isNull();
        assertThat(cleared.replay().state()).isEqualTo(ReplayState.FAILED);
    }

    // ------------------------------------------------------------------ refusal immutability (DOD-05)

    @Test
    @DisplayName("a refused clear leaves the entry, its counters and every log byte untouched")
    void refusalLeavesEntryCountersAndLogsUnchanged() throws Exception {
        AuditEntry waiting = waiting("refuse-01");
        Instant fence = waiting.replay().nextRetryAt();

        assertThatThrownBy(() -> journal.resetReplayBackoff("missing-id", fence, "note"))
                .isInstanceOf(AuditEntryNotFoundException.class);
        assertThat(journal.backoffResetLog(MAX_ENTRIES)).isEmpty();

        // guard 2 .. guard 8, each on its own entry
        AuditEntry neverClaimed = succeeded(journal, "refuse-02");
        AuditEntry quarantined = quarantined("refuse-03");
        AuditEntry liveClaim = succeeded(journal, "refuse-05");
        journal.claimReplay(liveClaim.id());
        AuditEntry suspendedClaim = succeeded(journal, "refuse-05b");
        journal.claimReplay(suspendedClaim.id());
        journal.suspendReplay(suspendedClaim.id(), "paused");
        AuditEntry completedFailed = succeeded(journal, "refuse-06");
        ReplayClaim claim = journal.claimReplay(completedFailed.id());
        journal.completeReplay(completedFailed.id(), claim.ownerToken(), ReplayState.FAILED, "boom");

        List<String> ids = List.of(neverClaimed.id(), quarantined.id(), liveClaim.id(),
                suspendedClaim.id(), completedFailed.id(), waiting.id());
        for (String id : ids) {
            String before = fingerprint(id);
            assertThatThrownBy(() -> journal.resetReplayBackoff(id, fence, "operator note"))
                    .isInstanceOf(ReplayConflictException.class);
            assertThat(fingerprint(id)).isEqualTo(before);
            assertThat(journal.backoffResetLog(MAX_ENTRIES)).isEmpty();
        }

        // guard 8: a stale fence on the genuinely waiting entry
        String beforeStaleFence = fingerprint(waiting.id());
        assertThatThrownBy(() -> journal.resetReplayBackoff(waiting.id(),
                fence.minusMillis(1L), "operator note"))
                .isInstanceOf(ReplayConflictException.class);
        assertThat(fingerprint(waiting.id())).isEqualTo(beforeStaleFence);
        assertThat(journal.backoffResetLog(MAX_ENTRIES)).isEmpty();

        // guard 7: the same entry once its deadline has elapsed
        advancePast(fence);
        String beforeElapsed = fingerprint(waiting.id());
        assertThatThrownBy(() -> journal.resetReplayBackoff(waiting.id(), fence, "operator note"))
                .isInstanceOf(ReplayConflictException.class);
        assertThat(fingerprint(waiting.id())).isEqualTo(beforeElapsed);
        assertThat(journal.backoffResetLog(MAX_ENTRIES)).isEmpty();
        assertThat((Integer) field(recordOf(journal, waiting.id()),
                "replayLeaseExhaustionCount")).isEqualTo(1);
    }

    // ------------------------------------------------------------------ accounting preservation (DOD-06)

    @Test
    @DisplayName("the clear drops only nextRetryAt and a later lease expiry still quarantines")
    void clearPreservesAccountingAndLaterLeaseExpiryStillQuarantines() throws Exception {
        AuditEntry waiting = waiting("clear-01");
        String id = waiting.id();
        Instant fence = waiting.replay().nextRetryAt();
        Object record = recordOf(journal, id);
        Object ownerBefore = field(record, "replayOwnerToken");
        int tombstonesBefore = journal.reapLog(MAX_ENTRIES).size();
        int thresholdBefore = journal.replayLeaseQuarantineThreshold();
        assertThat(field(record, "replayLeaseExhaustionCount")).isEqualTo(1);
        assertThat(fence).isAfter(clock.instant());

        AuditEntry cleared = journal.resetReplayBackoff(id, fence, "operator cleared the wait");

        assertThat(cleared.replay().state()).isEqualTo(ReplayState.FAILED);
        assertThat(cleared.replay().nextRetryAt()).isNull();
        assertThat(cleared.replay().replayedAt()).isEqualTo(waiting.replay().replayedAt());
        assertThat(cleared.replay().detail()).isEqualTo(waiting.replay().detail());
        assertThat(cleared.replay().claimId()).isEqualTo(waiting.replay().claimId());
        assertThat(cleared.state()).isEqualTo(waiting.state());
        assertThat(cleared.result()).isEqualTo(waiting.result());
        assertThat(cleared.completedAt()).isEqualTo(waiting.completedAt());
        assertThat(cleared.createdAt()).isEqualTo(waiting.createdAt());
        assertThat(cleared.replayable()).isEqualTo(waiting.replayable());
        assertThat(field(record, "replayLeaseExhaustionCount")).isEqualTo(1);
        assertThat(field(record, "replayLeaseQuarantined")).isEqualTo(false);
        assertThat(field(record, "replayOwnerToken")).isEqualTo(ownerBefore);
        assertThat(field(record, "quarantineSnapshot")).isNull();
        assertThat(journal.replayLeaseQuarantineThreshold()).isEqualTo(thresholdBefore);
        assertThat(journal.reapLog(MAX_ENTRIES)).hasSize(tombstonesBefore);
        assertThat(journal.backoffResetLog(MAX_ENTRIES)).hasSize(1);
        assertThat(journal.resetLog(MAX_ENTRIES)).isEmpty();
        assertThat(journal.abortLog(MAX_ENTRIES)).isEmpty();

        // the next claim is admitted at the very same instant, without waiting out the deadline
        ReplayClaim immediate = journal.claimReplay(id);
        assertThat(immediate).isNotNull();
        assertThat(journal.completeReplay(id, immediate.ownerToken(), ReplayState.VERIFIED,
                "results match")).isTrue();

        // two further lease expiries: the counter keeps climbing from the unchanged value and the
        // entry still quarantines at the configured threshold
        for (int expiry = 0; expiry < 2; expiry++) {
            AuditEntry current = journal.find(id).orElseThrow();
            if (current.replay() != null && current.replay().nextRetryAt() != null) {
                advancePast(current.replay().nextRetryAt());
            }
            journal.claimReplay(id);
            clock.advanceSeconds(LEASE_SECONDS + 1L);
            journal.reap();
        }
        AuditEntry afterExpiries = journal.find(id).orElseThrow();
        assertThat(field(recordOf(journal, id), "replayLeaseExhaustionCount")).isEqualTo(THRESHOLD);
        assertThat(field(recordOf(journal, id), "replayLeaseQuarantined")).isEqualTo(true);
        assertThat(afterExpiries.state()).isEqualTo(JournalState.FAILED);
        assertThat(afterExpiries.errorCode()).isEqualTo(ReapReason.REPLAY_LEASE_QUARANTINED.name());
        assertThat(afterExpiries.replay().state()).isEqualTo(ReplayState.FAILED);
    }

    // ------------------------------------------------------------------ reset log (DOD-07)

    @Test
    @DisplayName("the reset log is newest-first, clamped, bounded and payload-free")
    void backoffResetLogIsBoundedNewestFirstAndPayloadFree() throws Exception {
        List<String> ids = new ArrayList<>();
        List<Instant> fences = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            AuditEntry entry = waiting("log-" + i);
            ids.add(entry.id());
            fences.add(entry.replay().nextRetryAt());
            journal.resetReplayBackoff(entry.id(), entry.replay().nextRetryAt(), "note-" + i);
        }

        List<ReplayBackoffResetRecord> rows = journal.backoffResetLog(MAX_ENTRIES);
        assertThat(rows).hasSize(3);
        assertThat(rows).extracting(ReplayBackoffResetRecord::entryId)
                .containsExactly(ids.get(2), ids.get(1), ids.get(0));
        assertThat(rows).extracting(ReplayBackoffResetRecord::previousNextRetryAt)
                .containsExactly(fences.get(2), fences.get(1), fences.get(0));
        assertThat(rows).extracting(ReplayBackoffResetRecord::status)
                .containsOnly(ReplayBackoffResetRecord.STATUS_BACKOFF_RESET);
        assertThat(rows).extracting(ReplayBackoffResetRecord::exhaustionCount).containsOnly(1);
        assertThat(rows).extracting(ReplayBackoffResetRecord::threshold).containsOnly(THRESHOLD);
        assertThat(rows).extracting(ReplayBackoffResetRecord::reason)
                .containsExactly("note-2", "note-1", "note-0");
        assertThat(rows.get(0).resetAt()).isEqualTo(clock.instant());
        assertThat(rows.get(0).operation()).isEqualTo(OperationType.CRYPTO_HASH);

        // the read limit is clamped to [1, maxEntries], the existing convention
        assertThat(journal.backoffResetLog(0)).hasSize(1);
        assertThat(journal.backoffResetLog(-3)).hasSize(1);
        assertThat(journal.backoffResetLog(2)).hasSize(2);
        assertThat(journal.backoffResetLog(100000)).hasSize(3);

        // payload-free: no request, result, owner token, claim id or lease deadline can appear
        String json = objectMapper.writeValueAsString(rows);
        assertThat(json).contains("\"entryId\"").contains("\"previousNextRetryAt\"")
                .contains("\"exhaustionCount\"").contains("\"threshold\"").contains("\"resetAt\"");
        assertThat(json).doesNotContain("Hello World")
                .doesNotContain("super-secret-key")
                .doesNotContain("request")
                .doesNotContain("result")
                .doesNotContain("ownerToken")
                .doesNotContain("claimId")
                .doesNotContain("leaseExpiresAt");

        // bounded eviction with oldest-first removal, driven on a small journal
        MutableAuditClock smallClock = new MutableAuditClock(START);
        AuditJournalService tinyJournal = new AuditJournalService(objectMapper, 3,
                MAX_REPLAY_BYTES, STALE_PENDING_SECONDS, LEASE_SECONDS, THRESHOLD,
                BACKOFF_BASE_MS, BACKOFF_MAX_MS, smallClock);
        clock = smallClock;
        for (int i = 0; i < 5; i++) {
            AuditEntry entry = waiting(tinyJournal, "tiny-" + i);
            tinyJournal.resetReplayBackoff(entry.id(), entry.replay().nextRetryAt(), "tiny-note-" + i);
        }
        List<ReplayBackoffResetRecord> bounded = tinyJournal.backoffResetLog(MAX_ENTRIES);
        assertThat(bounded).hasSize(3);
        assertThat(bounded).extracting(ReplayBackoffResetRecord::reason)
                .containsExactly("tiny-note-4", "tiny-note-3", "tiny-note-2");
    }

    // ------------------------------------------------------------------ audit trail (DOD-08)

    @Test
    @DisplayName("every attempt journals one AUDIT_REPLAY_BACKOFF_RESET entry and replaying it is refused")
    void backoffResetJournalsOneAuditEntryAndReplayIsRefused() {
        assertThat(OperationType.AUDIT_REPLAY_BACKOFF_RESET.isDeterministic()).isFalse();
        AuditEntry waiting = waiting("audit-01");
        Instant fence = waiting.replay().nextRetryAt();
        assertThat(attempts()).isEmpty();

        // success: exactly one entry, closed SUCCEEDED, carrying only the operator payload
        AuditEntry cleared = replayService.resetBackoff(waiting.id(), fence, "operator note");
        assertThat(cleared.replay().nextRetryAt()).isNull();
        List<AuditEntry> afterSuccess = attempts();
        assertThat(afterSuccess).hasSize(1);
        AuditEntry successAttempt = afterSuccess.get(0);
        List<String> seenAttempts = new ArrayList<>(List.of(successAttempt.id()));
        assertThat(successAttempt.state()).isEqualTo(JournalState.SUCCEEDED);
        assertThat(successAttempt.errorCode()).isNull();
        assertThat(successAttempt.request().toString())
                .contains(fence.toString()).contains("operator note");
        assertThat(successAttempt.request().toString())
                .doesNotContain("Hello World")
                .doesNotContain("super-secret-key");

        // conflict refusal: one FAILED entry closed with REPLAY_CONFLICT
        assertThatThrownBy(() -> replayService.resetBackoff(waiting.id(), fence, "too late"))
                .isInstanceOf(ReplayConflictException.class);
        AuditEntry conflictAttempt = newAttempt(seenAttempts, 2);
        seenAttempts.add(conflictAttempt.id());
        assertThat(conflictAttempt.state()).isEqualTo(JournalState.FAILED);
        assertThat(conflictAttempt.errorCode()).isEqualTo("REPLAY_CONFLICT");
        assertThat(conflictAttempt.result()).isNull();

        // unknown id: one FAILED entry closed with NOT_FOUND
        assertThatThrownBy(() -> replayService.resetBackoff("no-such-entry", fence, "unknown"))
                .isInstanceOf(AuditEntryNotFoundException.class);
        AuditEntry missingAttempt = newAttempt(seenAttempts, 3);
        seenAttempts.add(missingAttempt.id());
        assertThat(missingAttempt.state()).isEqualTo(JournalState.FAILED);
        assertThat(missingAttempt.errorCode()).isEqualTo("NOT_FOUND");
        assertThat(attempts()).hasSize(3);

        // the override attempt itself is non-replayable: replaying it answers 409
        String stateBefore = journal.find(successAttempt.id()).orElseThrow().toString();
        assertThatThrownBy(() -> replayService.replay(successAttempt.id()))
                .isInstanceOf(ReplayConflictException.class)
                .hasMessageContaining("non-deterministic");
        assertThat(journal.find(successAttempt.id()).orElseThrow().toString())
                .isEqualTo(stateBefore);
        assertThat(journal.find(successAttempt.id()).orElseThrow().replay()).isNull();
        assertThat(attempts()).hasSize(3);
    }

    private List<AuditEntry> attempts() {
        return journal.list(MAX_ENTRIES, null, OperationType.AUDIT_REPLAY_BACKOFF_RESET);
    }

    /** The single {@code AUDIT_REPLAY_BACKOFF_RESET} entry that is not one of the seen attempts. */
    private AuditEntry newAttempt(List<String> seen, int expectedTotal) {
        List<AuditEntry> all = attempts();
        assertThat(all).hasSize(expectedTotal);
        List<AuditEntry> fresh = new ArrayList<>(all);
        fresh.removeIf(entry -> seen.contains(entry.id()));
        assertThat(fresh).hasSize(1);
        return fresh.get(0);
    }

    // ------------------------------------------------------------------ claim race (DOD-09)

    @Test
    @DisplayName("a competing replay claim and backoff reset have exactly one winner")
    void concurrentClaimAndBackoffResetHaveExactlyOneWinner() throws Exception {
        AuditEntry waiting = waiting("race-09");
        String id = waiting.id();
        Instant fence = waiting.replay().nextRetryAt();
        int resets = 15;
        int claims = 15;
        int racers = resets + claims;

        CyclicBarrier barrier = new CyclicBarrier(racers);
        ExecutorService pool = Executors.newFixedThreadPool(racers);
        AtomicInteger resetWins = new AtomicInteger();
        AtomicInteger resetConflicts = new AtomicInteger();
        AtomicInteger claimWins = new AtomicInteger();
        ReplayClaim winningClaim = null;
        List<Future<ReplayClaim>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < resets; i++) {
                futures.add(pool.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    try {
                        journal.resetReplayBackoff(id, fence, "race");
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
                        ReplayClaim claim = journal.claimReplay(id);
                        claimWins.incrementAndGet();
                        return claim;
                    } catch (ReplayConflictException expected) {
                        return null;
                    }
                }));
            }
            for (Future<ReplayClaim> future : futures) {
                ReplayClaim claim = future.get(30, TimeUnit.SECONDS);
                if (claim != null) {
                    winningClaim = claim;
                }
            }
        } finally {
            pool.shutdownNow();
        }

        // the deadline is in the future, so the claim cannot preempt it: exactly one reset wins
        assertThat(resetWins.get()).isEqualTo(1);
        assertThat(resetConflicts.get()).isEqualTo(resets - 1);
        assertThat(claimWins.get()).isLessThanOrEqualTo(1);
        // one log row per successful reset and no counter drift
        assertThat(journal.backoffResetLog(MAX_ENTRIES)).hasSize(resetWins.get());
        assertThat(journal.backoffResetLog(MAX_ENTRIES).get(0).entryId()).isEqualTo(id);
        assertThat(field(recordOf(journal, id), "replayLeaseExhaustionCount")).isEqualTo(1);
        assertThat(journal.find(id).orElseThrow().replay().nextRetryAt()).isNull();

        ReplayClaim live = winningClaim == null ? journal.claimReplay(id) : winningClaim;
        assertThat(live).isNotNull();
        assertThat(journal.find(id).orElseThrow().replay().state())
                .isEqualTo(ReplayState.IN_PROGRESS);
        assertThat(journal.completeReplay(id, live.ownerToken(), ReplayState.VERIFIED,
                "results match")).isTrue();
        AuditEntry afterRace = journal.find(id).orElseThrow();
        // the cleared backoff stays cleared after the later successful claim
        assertThat(afterRace.replay().state()).isEqualTo(ReplayState.VERIFIED);
        assertThat(afterRace.replay().nextRetryAt()).isNull();
        assertThat(afterRace.state()).isEqualTo(JournalState.SUCCEEDED);
        assertThat(field(recordOf(journal, id), "replayLeaseExhaustionCount")).isEqualTo(1);
    }

    // ------------------------------------------------------------------ reaper race (DOD-10)

    @Test
    @DisplayName("a reaper rollback racing a reset either invalidates the fence or schedules the next wait")
    void reaperRollbackVersusBackoffResetNeverCorruptsCounters() throws Exception {
        // branch 1: the reaper rollback lands first, so the operator's fence is stale
        AuditEntry first = waiting("reaper-10a");
        String id = first.id();
        Instant staleFence = first.replay().nextRetryAt();
        advancePast(staleFence);
        journal.claimReplay(id);
        clock.advanceSeconds(LEASE_SECONDS + 1L);
        journal.reap();
        Instant newDeadline = journal.find(id).orElseThrow().replay().nextRetryAt();
        assertThat(newDeadline).isAfter(staleFence);
        assertThat(field(recordOf(journal, id), "replayLeaseExhaustionCount")).isEqualTo(2);
        int rowsAfterRollback = journal.backoffResetLog(MAX_ENTRIES).size();
        assertThatThrownBy(() -> journal.resetReplayBackoff(id, staleFence, "too late"))
                .isInstanceOf(ReplayConflictException.class)
                .hasMessageContaining("stale expectedNextRetryAt");
        assertThat(field(recordOf(journal, id), "replayLeaseExhaustionCount")).isEqualTo(2);
        assertThat(journal.find(id).orElseThrow().replay().nextRetryAt()).isEqualTo(newDeadline);
        assertThat(journal.backoffResetLog(MAX_ENTRIES)).hasSize(rowsAfterRollback);

        // branch 2: the reset lands first and the reaper rollback after it schedules a new wait
        // from the unchanged counter
        AuditEntry second = waiting("reaper-10b");
        String secondId = second.id();
        journal.resetReplayBackoff(secondId, second.replay().nextRetryAt(), "clear first");
        assertThat(journal.find(secondId).orElseThrow().replay().nextRetryAt()).isNull();
        journal.claimReplay(secondId);
        clock.advanceSeconds(LEASE_SECONDS + 1L);
        journal.reap();
        AuditEntry rebuilt = journal.find(secondId).orElseThrow();
        assertThat(field(recordOf(journal, secondId), "replayLeaseExhaustionCount")).isEqualTo(2);
        assertThat(rebuilt.replay().state()).isEqualTo(ReplayState.FAILED);
        assertThat(rebuilt.replay().nextRetryAt()).isAfter(clock.instant());

        // branch 3: the replay pass and two resets race under the lock, repeated on fresh entries
        int iterations = 8;
        int expectedRows = journal.backoffResetLog(MAX_ENTRIES).size();
        for (int i = 0; i < iterations; i++) {
            AuditEntry entry = waiting("reaper-race-" + i);
            String raceId = entry.id();
            Instant raceFence = entry.replay().nextRetryAt();
            int counterBefore = (Integer) field(recordOf(journal, raceId),
                    "replayLeaseExhaustionCount");
            CyclicBarrier barrier = new CyclicBarrier(3);
            ExecutorService pool = Executors.newFixedThreadPool(3);
            AtomicInteger wins = new AtomicInteger();
            AtomicInteger conflicts = new AtomicInteger();
            List<Future<?>> futures = new ArrayList<>();
            try {
                futures.add(pool.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    journal.reap();
                    return null;
                }));
                for (int reset = 0; reset < 2; reset++) {
                    futures.add(pool.submit(() -> {
                        barrier.await(10, TimeUnit.SECONDS);
                        try {
                            journal.resetReplayBackoff(raceId, raceFence, "race");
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
            assertThat(conflicts.get()).isEqualTo(1);
            expectedRows++;
            assertThat(journal.backoffResetLog(MAX_ENTRIES)).hasSize(expectedRows);
            assertThat(field(recordOf(journal, raceId), "replayLeaseExhaustionCount"))
                    .isEqualTo(counterBefore);
            assertThat(journal.find(raceId).orElseThrow().replay().nextRetryAt()).isNull();
        }
    }
}
