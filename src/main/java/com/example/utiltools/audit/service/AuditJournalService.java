package com.example.utiltools.audit.service;

import com.example.utiltools.audit.dto.JournalReapResponse;
import com.example.utiltools.audit.dto.QuarantineStatusResponse;
import com.example.utiltools.audit.model.AuditEntry;
import com.example.utiltools.audit.model.JournalState;
import com.example.utiltools.audit.model.OperationType;
import com.example.utiltools.audit.model.ReapReason;
import com.example.utiltools.audit.model.ReapRecord;
import com.example.utiltools.audit.model.ReplayAbortRecord;
import com.example.utiltools.audit.model.ReplayBackoffResetRecord;
import com.example.utiltools.audit.model.ReplayRecord;
import com.example.utiltools.audit.model.ReplayResetRecord;
import com.example.utiltools.audit.model.ReplayState;
import com.fasterxml.jackson.databind.JsonNode;
import com.example.utiltools.common.AuditEntryNotFoundException;
import com.example.utiltools.common.ReapConflictException;
import com.example.utiltools.common.ReplayConflictException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import com.example.utiltools.scheduling.MaintenancePassGuard;
import com.example.utiltools.scheduling.MaintenancePass;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Bounded, in-memory journal of utility operations.
 *
 * <p>Entries follow exactly {@code PENDING -> SUCCEEDED} or {@code PENDING -> FAILED};
 * any other transition raises {@link IllegalStateException}. Entries are evicted
 * oldest-<em>unprotected</em>-first once {@code utiltools.audit.max-entries} is reached: a record
 * holding a live or suspended replay claim, or a {@code REPLAY_LEASE_QUARANTINED} record that still
 * carries its quarantine snapshot, is never a capacity victim, and when every retained record is
 * protected a new admission is refused instead of evicting one. The original
 * request object is kept privately (never on {@link AuditEntry}) so replay can
 * re-invoke the operation without exposing raw secrets in responses.</p>
 *
 * <p>Replay is a single-winner operation: {@link #claimReplay(String)} takes ownership of a
 * SUCCEEDED entry under the same lock with a lease of {@code utiltools.audit.replay-lease-seconds},
 * and only {@link #completeReplay} with that owner token may record the terminal
 * {@code VERIFIED} / {@code MISMATCH} / {@code FAILED} outcome.</p>
 */
@Service
public class AuditJournalService {

    private static final Set<String> SENSITIVE_FIELDS =
            Set.of("secretkey", "secret", "password", "token", "authorization", "keybase64", "plaintext");

    private static final String REDACTED = "***";

    private static final String STALE_PENDING_REAPED = "STALE_PENDING_REAPED";

    private static final String MANUALLY_REAPED = "MANUALLY_REAPED";

    private static final String MANUALLY_REAPED_DETAIL = "PENDING entry manually reaped";

    private static final String REPLAY_LEASE_EXPIRED_DETAIL = "replay claim lease expired";

    private static final String OVERSIZE_PAYLOAD_DETAIL =
            "request payload exceeds utiltools.audit.max-replay-bytes";

    private static final String STALE_PENDING_DETAIL =
            "PENDING entry older than utiltools.audit.stale-pending-seconds";

    /** Default first retry delay ({@code utiltools.audit.replay-retry-backoff-base-ms}); REQ-02. */
    static final long DEFAULT_REPLAY_RETRY_BACKOFF_BASE_MS = 1000L;

    /** Default retry delay cap ({@code utiltools.audit.replay-retry-backoff-max-ms}); REQ-02. */
    static final long DEFAULT_REPLAY_RETRY_BACKOFF_MAX_MS = 60_000L;

    /**
     * Absolute ceiling for the effective retry cap (ten years): an absurd but syntactically valid
     * {@code replay-retry-backoff-max-ms} is clamped here, so {@code now.plusMillis(delay)} can
     * never overflow the {@link Instant} range inside the pure {@link #classify} pass.
     */
    static final long MAX_REPLAY_RETRY_BACKOFF_CEILING_MS = 10L * 365L * 24L * 60L * 60L * 1000L;

    /** Single source of truth for bounded detail length, shared with {@link ReapRecord}. */
    static final int MAX_DETAIL_LENGTH = ReapRecord.MAX_DETAIL_LENGTH;

    private final ObjectMapper objectMapper;
    private final int maxEntries;
    private final int maxReplayBytes;
    private final long stalePendingSeconds;
    private final long replayLeaseSeconds;
    /** Rollbacks of one entry's replay claim allowed before the entry is quarantined; REQ-05. */
    private final int replayLeaseQuarantineThreshold;
    /** REQ-02: first bounded-retry delay in milliseconds; doubled per consumed attempt. */
    private final long replayRetryBackoffBaseMs;
    /** REQ-02: saturation point of the doubling retry delay, bounding the retry budget. */
    private final long replayRetryBackoffMaxMs;
    private final Clock clock;

    /** Per-pass quarantine; a real guard with the documented defaults outside Spring (REQ-03). */
    private MaintenancePassGuard guard = MaintenancePassGuard.defaults();

    @Autowired(required = false)
    void setMaintenancePassGuard(MaintenancePassGuard guard) {
        if (guard != null) {
            this.guard = guard;
        }
    }

    private final Object lock = new Object();
    private final LinkedHashMap<String, JournalRecord> entries = new LinkedHashMap<>();
    /** Bounded, newest-last audit trail of reaped entries; trimmed to {@code maxEntries}. */
    private final ArrayDeque<ReapRecord> reaped = new ArrayDeque<>();
    /** Bounded, newest-last audit trail of operator aborts; trimmed to {@code maxEntries}. */
    private final ArrayDeque<ReplayAbortRecord> abortLog = new ArrayDeque<>();
    /** Bounded, newest-last audit trail of operator quarantine resets; trimmed to {@code maxEntries}. */
    private final ArrayDeque<ReplayResetRecord> resetLog = new ArrayDeque<>();
    /**
     * Bounded, newest-last audit trail of operator replay-backoff clears; trimmed to
     * {@code maxEntries}. Rows are payload-free by construction ({@link ReplayBackoffResetRecord}).
     */
    private final ArrayDeque<ReplayBackoffResetRecord> backoffResetLog = new ArrayDeque<>();
    /**
     * Capacity admissions refused because every retained record was protected (REQ-02); guarded by
     * {@link #lock}, incremented at most once per refused admission and never decreased.
     */
    private int capacityRefusals;

    /**
     * Production constructor and full construction seam (REQ-01/REQ-02): every value is a plain
     * argument with the documented default, so journal-level tests can schedule bounded retries
     * with explicit delays without touching wall-clock time. A base of zero means "retry
     * immediately" (delay {@code 0}ms) and the cap is raised to the base and clamped to
     * {@link #MAX_REPLAY_RETRY_BACKOFF_CEILING_MS}, so {@code delay <= maxBackoff} always holds and
     * the deadline arithmetic can never overflow. Lease deadlines are measured with the
     * application-wide {@link Clock} bean, so replay lease expiry is testable without sleeping.
     */
    @Autowired
    public AuditJournalService(ObjectMapper objectMapper,
                               @Value("${utiltools.audit.max-entries:200}") int maxEntries,
                               @Value("${utiltools.audit.max-replay-bytes:65536}") int maxReplayBytes,
                               @Value("${utiltools.audit.stale-pending-seconds:300}") long stalePendingSeconds,
                               @Value("${utiltools.audit.replay-lease-seconds:30}") long replayLeaseSeconds,
                               @Value("${utiltools.audit.replay-lease-quarantine-threshold:3}")
                               int replayLeaseQuarantineThreshold,
                               @Value("${utiltools.audit.replay-retry-backoff-base-ms:1000}")
                               long replayRetryBackoffBaseMs,
                               @Value("${utiltools.audit.replay-retry-backoff-max-ms:60000}")
                               long replayRetryBackoffMaxMs,
                               Clock clock) {
        this.objectMapper = objectMapper;
        this.maxEntries = Math.max(1, maxEntries);
        this.maxReplayBytes = Math.max(1, maxReplayBytes);
        this.stalePendingSeconds = Math.max(1L, stalePendingSeconds);
        this.replayLeaseSeconds = Math.max(1L, replayLeaseSeconds);
        this.replayLeaseQuarantineThreshold = Math.max(1, replayLeaseQuarantineThreshold);
        this.replayRetryBackoffBaseMs = Math.max(0L, replayRetryBackoffBaseMs);
        this.replayRetryBackoffMaxMs = Math.min(MAX_REPLAY_RETRY_BACKOFF_CEILING_MS,
                Math.max(this.replayRetryBackoffBaseMs, replayRetryBackoffMaxMs));
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    /**
     * Convenience constructor defaulting the replay-lease quarantine threshold to
     * {@code utiltools.audit.replay-lease-quarantine-threshold}'s default of 3 and the
     * bounded-retry backoff to {@code 1000ms} base / {@code 60000ms} cap.
     */
    public AuditJournalService(ObjectMapper objectMapper, int maxEntries, int maxReplayBytes,
                               long stalePendingSeconds, long replayLeaseSeconds, Clock clock) {
        this(objectMapper, maxEntries, maxReplayBytes, stalePendingSeconds, replayLeaseSeconds, 3,
                DEFAULT_REPLAY_RETRY_BACKOFF_BASE_MS, DEFAULT_REPLAY_RETRY_BACKOFF_MAX_MS, clock);
    }

    /**
     * Convenience constructor taking an explicit replay-lease quarantine threshold, keeping the
     * bounded-retry backoff at its production defaults ({@code 1000ms} base / {@code 60000ms} cap).
     */
    public AuditJournalService(ObjectMapper objectMapper, int maxEntries, int maxReplayBytes,
                               long stalePendingSeconds, long replayLeaseSeconds,
                               int replayLeaseQuarantineThreshold, Clock clock) {
        this(objectMapper, maxEntries, maxReplayBytes, stalePendingSeconds, replayLeaseSeconds,
                replayLeaseQuarantineThreshold, DEFAULT_REPLAY_RETRY_BACKOFF_BASE_MS,
                DEFAULT_REPLAY_RETRY_BACKOFF_MAX_MS, clock);
    }

    /** Defaults the replay lease to 30s and the clock to system UTC. */
    public AuditJournalService(ObjectMapper objectMapper, int maxEntries, int maxReplayBytes,
                               long stalePendingSeconds) {
        this(objectMapper, maxEntries, maxReplayBytes, stalePendingSeconds, 30L, Clock.systemUTC());
    }

    /**
     * Capacity-aware admission (REQ-02): starts a PENDING entry, evicting the oldest
     * <em>unprotected</em> entry when the bound is reached.
     *
     * <p>Victim selection runs under the journal lock with the same predicate the replay lifecycle
     * publishes ({@link #isCapacityProtected}), so a record holding a live or suspended replay claim
     * — or a {@code REPLAY_LEASE_QUARANTINED} record that still carries its quarantine snapshot — is
     * never removed by a capacity path, and neither is a record whose claim a concurrent
     * {@code claimReplay} has already published (INV-CAP-2, INV-CAP-5).</p>
     *
     * <p>When every retained record is protected the bound is left untouched, the refusal counter is
     * incremented once and {@link Optional#empty()} is returned — capacity pressure degrades
     * journaling, never the caller's utility operation (INV-CAP-1, INV-CAP-3). This method never
     * throws for a capacity refusal and never exceeds {@code utiltools.audit.max-entries}.</p>
     *
     * @return the new PENDING entry, or empty when admission was refused
     */
    public Optional<AuditEntry> tryBegin(OperationType operation, Object request, String requestId) {
        JsonNode tree = objectMapper.valueToTree(request);
        boolean replayable = tree != null && serializedBytes(tree) <= maxReplayBytes;
        boolean requestOversize = tree != null && !replayable;
        JsonNode storedRequest = tree == null ? null : (replayable ? redact(tree) : withheldPayload());

        synchronized (lock) {
            while (entries.size() >= maxEntries) {
                Optional<String> victim = oldestUnprotectedVictimId();
                if (victim.isEmpty()) {
                    capacityRefusals = saturatedIncrement(capacityRefusals);
                    return Optional.empty();
                }
                entries.remove(victim.get());
            }
            String id = UUID.randomUUID().toString();
            AuditEntry base = new AuditEntry(id, requestId, operation, JournalState.PENDING,
                    Instant.now(clock), null, storedRequest, null, null, replayable, null);
            entries.put(id, new JournalRecord(base, replayable ? request : null, null, requestOversize));
            return Optional.of(base);
        }
    }

    /**
     * Starts a PENDING entry, evicting the oldest unprotected entry when the bound is reached.
     *
     * <p>Thin wrapper over {@link #tryBegin}: it keeps the historical signature and returns
     * {@code null} — never throws — when capacity admission is refused because every retained
     * record is protected (REQ-02). Call sites treat a {@code null} entry as "this operation has no
     * journal row", so the utility request itself still succeeds.</p>
     */
    public AuditEntry begin(OperationType operation, Object request, String requestId) {
        return tryBegin(operation, request, requestId).orElse(null);
    }

    /**
     * Stand-in stored in place of a request that exceeds {@code utiltools.audit.max-replay-bytes}:
     * neither the original nor the redacted tree is retained, so an oversized body can never be
     * re-served by {@link #list} or {@link #find}.
     */
    private JsonNode withheldPayload() {
        ObjectNode placeholder = objectMapper.createObjectNode();
        placeholder.put("omitted", true);
        placeholder.put("reason", "request payload exceeds utiltools.audit.max-replay-bytes");
        return placeholder;
    }

    /** PENDING -> SUCCEEDED. */
    public AuditEntry succeed(String id, Object result) {
        synchronized (lock) {
            JournalRecord record = requirePending(id, JournalState.SUCCEEDED);
            AuditEntry base = record.base;
            JsonNode resultTree = objectMapper.valueToTree(result);
            boolean oversizeResult = resultTree != null && serializedBytes(resultTree) > maxReplayBytes;
            AuditEntry updated = new AuditEntry(base.id(), base.requestId(), base.operation(),
                    JournalState.SUCCEEDED, base.createdAt(), Instant.now(clock), base.request(),
                    oversizeResult ? withheldPayload() : resultTree, null,
                    base.replayable() && !oversizeResult, record.replay);
            record.base = updated;
            return updated;
        }
    }

    /** PENDING -> FAILED; any staged result is cleared. */
    public AuditEntry fail(String id, String errorCode) {
        synchronized (lock) {
            JournalRecord record = requirePending(id, JournalState.FAILED);
            AuditEntry base = record.base;
            AuditEntry updated = new AuditEntry(base.id(), base.requestId(), base.operation(),
                    JournalState.FAILED, base.createdAt(), Instant.now(clock), base.request(), null,
                    errorCode, base.replayable(), record.replay);
            record.base = updated;
            return updated;
        }
    }

    /**
     * PENDING -> FAILED, keeping the attempt's outcome payload when it fits
     * {@code utiltools.audit.max-replay-bytes}, so a partially completed batch still replays which of
     * its items succeeded and which failed. An oversize payload is withheld exactly as an oversize
     * success payload is, and the entry is still closed as FAILED with the given error code. An entry
     * closed this way is not replayable: a FAILED operation is never replayed.
     */
    public AuditEntry fail(String id, String errorCode, Object result) {
        synchronized (lock) {
            JournalRecord record = requirePending(id, JournalState.FAILED);
            AuditEntry base = record.base;
            JsonNode resultTree = objectMapper.valueToTree(result);
            boolean oversizeResult = resultTree != null && serializedBytes(resultTree) > maxReplayBytes;
            AuditEntry updated = new AuditEntry(base.id(), base.requestId(), base.operation(),
                    JournalState.FAILED, base.createdAt(), Instant.now(clock), base.request(),
                    oversizeResult ? withheldPayload() : resultTree, errorCode,
                    base.replayable() && !oversizeResult, record.replay);
            record.base = updated;
            return updated;
        }
    }

    /**
     * Records intent to reclaim a PENDING entry on the next {@link #reap()} pass. Changes no state
     * and writes no tombstone here.
     *
     * <p>Only a PENDING entry can be reclaimed, so a terminal ({@code SUCCEEDED}/{@code FAILED})
     * entry and an evicted or unknown id are refused — a valid audit row can never be falsified by
     * a manual reap request, which is the audit-safe rollback guarantee. Repeated requests while
     * the entry stays PENDING are idempotent; the intent is consumed by the pass that acts on it.</p>
     *
     * @return true when the request was recorded; false when the entry is unknown or not PENDING
     */
    public boolean requestManualReap(String id) {
        if (id == null || id.isBlank()) {
            return false;
        }
        synchronized (lock) {
            JournalRecord record = entries.get(id);
            if (record == null || record.base.state() != JournalState.PENDING) {
                return false;
            }
            record.manualReapRequested = true;
            return true;
        }
    }

    /**
     * Scheduled cleanup sweep, the single scheduled entry point of the journal. Runs every
     * {@code utiltools.audit.cleanup-interval-ms} (fixed delay, so passes never overlap) and
     * delegates to the clock-free {@link #reap()} body.
     */
    @Scheduled(fixedDelayString = "${utiltools.audit.cleanup-interval-ms:60000}")
    public void reapJournal() {
        guard.run(MaintenancePass.AUDIT_JOURNAL_REAP, this::reap);
    }

    /**
     * Stale-PENDING sweep; delegates to the clock-free variant with a cutoff derived from
     * {@code utiltools.audit.stale-pending-seconds}. No longer scheduled on its own — the
     * {@link #reapJournal()} reaper covers this scenario.
     */
    public void reapStalePending() {
        reapStalePending(Instant.now(clock).minusSeconds(stalePendingSeconds));
    }

    /**
     * One reaping pass over the journal, executed entirely under the journal lock so a pass can
     * never observe or produce a half-applied transition.
     *
     * <p>Each entry is classified with a fixed precedence and receives at most one reason per
     * pass: an expired {@code IN_PROGRESS} replay claim is rolled back to {@code FAILED} without
     * touching the entry, a PENDING entry that was requested through
     * {@link #requestManualReap(String)} is moved to {@code FAILED} with {@code MANUALLY_REAPED}
     * (ahead of the age-based sweep, so a manual reclaim is never reported as stale), an orphaned
     * PENDING entry older than
     * {@code utiltools.audit.stale-pending-seconds} is moved to {@code FAILED} with
     * {@code STALE_PENDING_REAPED}, and an entry that was already terminal when the pass started
     * and whose <em>request</em> exceeded {@code utiltools.audit.max-replay-bytes} at {@code begin()}
     * (so the payload was withheld) is reclaimed (removed). An entry whose replayable flag was
     * cleared only because its <em>result</em> was oversize keeps a truthful {@code SUCCEEDED}
     * record and is never reclaimed. Every reap leaves one bounded {@link ReapRecord}
     * tombstone.</p>
     *
     * @return the number of reaped entries/tombstones produced by this pass
     */
    public int reap() {
        synchronized (lock) {
            return runPassLocked(false, null, Instant.now(clock)).reaped();
        }
    }

    /**
     * One operator-triggered, bounded and synchronous pass over the journal: the manual sibling of
     * the scheduled {@link #reapJournal()} pass.
     *
     * <p>Both passes execute the same classification and the same mutations, under the same journal
     * lock, so a manual pass can never interleave with a scheduled pass, can never reap an entry
     * twice and can never append a second {@link ReapRecord} for one entry. The only difference is
     * {@code dryRun}: a preview classifies and counts exactly like an applying pass but touches
     * nothing — no {@code PENDING -> FAILED} transition, no replay-claim rollback, no tombstone, no
     * manual-intent consumption and no eviction.</p>
     *
     * <p>{@code entryId}, when non-blank, targets one entry. Under the lock the entry must exist
     * ({@link AuditEntryNotFoundException} otherwise, answered as 404) and must still be
     * {@code PENDING} ({@link ReapConflictException} otherwise, answered as 409
     * {@code REAP_CONFLICT}); the conflict path mutates nothing and leaves any stored intent for a
     * different entry untouched. Intent for the target is recorded through
     * {@link #requestManualReap(String)} and consumed by the pass it triggers, so a
     * {@code PENDING} target is always reported once as {@code MANUALLY_REAPED} — in preview and in
     * apply alike. The pass itself still sweeps the whole journal, so a targeted call also reports
     * any other entry that became eligible. An entry that reached a terminal state between two
     * passes is never rewritten: it is simply not classified as {@code PENDING} any more.</p>
     *
     * <p>The returned DTO carries counts only. A pass invoked here never appends an audit journal
     * entry (no recursive journalling) and every reclaim still goes through the
     * {@code utiltools.audit.max-entries} clamp.</p>
     *
     * @param entryId blank/null for a full pass, otherwise the id of one {@code PENDING} entry
     * @param dryRun  true to preview the pass without mutating anything
     * @return the per-reason counts produced (or, for a preview, that would be produced) by the pass
     */
    public JournalReapResponse reapManually(String entryId, boolean dryRun) {
        String target = (entryId == null || entryId.isBlank()) ? null : entryId;
        Instant now = Instant.now(clock);
        synchronized (lock) {
            if (target != null) {
                JournalRecord record = entries.get(target);
                if (record == null) {
                    throw new AuditEntryNotFoundException(target);
                }
                if (record.base.state() != JournalState.PENDING) {
                    throw new ReapConflictException(target, "state is " + record.base.state());
                }
                if (!dryRun) {
                    record.manualReapRequested = true;
                }
            }
            return runPassLocked(dryRun, target, now);
        }
    }

    /**
     * Shared body of the manual and scheduled passes. The caller must hold {@link #lock} and must
     * have resolved {@code manualTargetId} already (validated, intent recorded).
     *
     * <p>The classification snapshot is taken up front, so each entry is decided at most once per
     * pass with fixed precedence — expired replay claim, manual intent, stale PENDING, oversize
     * request — and carries at most one reason. A pass therefore never both rolls back and fails
     * one entry, and never double-tombstones it.</p>
     */
    private JournalReapResponse runPassLocked(boolean dryRun, String manualTargetId, Instant now) {
        Instant staleCutoff = now.minusSeconds(stalePendingSeconds);
        List<Map.Entry<String, JournalRecord>> snapshot = new ArrayList<>(entries.entrySet());
        List<String> reclaimQueue = new ArrayList<>();
        int replayLeaseExpired = 0;
        int manuallyReaped = 0;
        int stalePending = 0;
        int oversizePayload = 0;
        int reapedCount = 0;
        for (Map.Entry<String, JournalRecord> candidate : snapshot) {
            String id = candidate.getKey();
            JournalRecord record = candidate.getValue();
            // A preview of a targeted pass simulates the intent the applying pass would record,
            // without touching the flag: the same classification, no mutation.
            boolean manualIntent = record.manualReapRequested
                    || (dryRun && id.equals(manualTargetId));
            ReapDecision decision = classify(record, now, staleCutoff, manualIntent);
            if (decision == null) {
                continue;
            }
            if (!dryRun) {
                applyDecision(id, record, decision, reclaimQueue, now);
            }
            switch (decision.reason()) {
                case REPLAY_LEASE_EXPIRED, REPLAY_LEASE_QUARANTINED -> replayLeaseExpired++;
                case MANUALLY_REAPED -> manuallyReaped++;
                case STALE_PENDING -> stalePending++;
                case OVERSIZE_PAYLOAD -> oversizePayload++;
                default -> throw new IllegalStateException(
                        "Unclassified reap reason: " + decision.reason());
            }
            reapedCount++;
        }
        if (!dryRun) {
            for (String id : reclaimQueue) {
                entries.remove(id);
            }
            enforceBound();
        }
        return new JournalReapResponse(dryRun, snapshot.size(), reapedCount, replayLeaseExpired,
                manuallyReaped, stalePending, oversizePayload, manualTargetId);
    }

    /**
     * Pure eligibility classification: reads the record, never writes it (a preview runs exactly
     * this code, so classification must be free of side effects). Returns null when the entry is
     * not eligible in this pass. {@code manualIntent} is the stored flag plus, for a targeted
     * preview, the intent that the applying pass would have recorded.
     */
    private ReapDecision classify(JournalRecord record, Instant now, Instant staleCutoff,
                                  boolean manualIntent) {
        AuditEntry base = record.base;
        JournalState stateAtScan = base.state();

        // REQ-06: a quarantined entry is terminal and permanently ineligible — the fall-through.
        if (record.replayLeaseQuarantined) {
            return null;
        }

        ReplayRecord claim = record.replay;
        if (claim != null && claim.state() == ReplayState.IN_PROGRESS
                && claim.leaseExpiresAt() != null
                && !claim.leaseExpiresAt().isAfter(now)) {
            // REQ-03: project the post-increment count without mutating (dryRun parity).
            int projected = record.replayLeaseExhaustionCount + 1;
            if (projected >= replayLeaseQuarantineThreshold) {
                return new ReapDecision(ReapReason.REPLAY_LEASE_QUARANTINED, ReapAction.FAIL_ENTRY,
                        ReapReason.REPLAY_LEASE_QUARANTINED.name(), quarantineDetail(projected),
                        null);
            }
            // REQ-01/REQ-02: project the bounded-retry deadline purely so a preview reports the
            // exact schedule the applying pass writes, without mutating the record.
            Instant nextRetryAt = now.plusMillis(retryDelayMs(projected));
            // REQ-05: the tombstone (and the rolled-back record detail) name the attempt and its
            // own deadline, so two retries are distinguishable in the reap log, not just by time.
            return new ReapDecision(ReapReason.REPLAY_LEASE_EXPIRED, ReapAction.ROLLBACK_CLAIM,
                    null, retryDetail(claim.leaseExpiresAt(), projected, nextRetryAt), nextRetryAt);
        }

        if (stateAtScan == JournalState.PENDING && manualIntent) {
            return new ReapDecision(ReapReason.MANUALLY_REAPED, ReapAction.FAIL_ENTRY,
                    MANUALLY_REAPED, MANUALLY_REAPED_DETAIL, null);
        }

        if (stateAtScan == JournalState.PENDING && base.createdAt() != null
                && base.createdAt().isBefore(staleCutoff)) {
            return new ReapDecision(ReapReason.STALE_PENDING, ReapAction.FAIL_ENTRY,
                    STALE_PENDING_REAPED, STALE_PENDING_DETAIL, null);
        }

        if (stateAtScan != JournalState.PENDING && record.requestOversize) {
            return new ReapDecision(ReapReason.OVERSIZE_PAYLOAD, ReapAction.RECLAIM_ENTRY,
                    null, OVERSIZE_PAYLOAD_DETAIL, null);
        }

        return null;
    }

    /**
     * Capped exponential backoff (REQ-02): {@code min(maxBackoff, base * 2^(attempt-1))}
     * milliseconds, where {@code attempt} is the 1-based retry being scheduled. The shift is
     * clamped and the product is overflow-guarded, so the returned delay is always positive and
     * never exceeds the configured cap — the total retry budget stays bounded.
     */
    private long retryDelayMs(int attempt) {
        if (replayRetryBackoffBaseMs <= 0L) {
            return 0L;
        }
        int exponent = Math.min(Math.max(attempt - 1, 0), 62);
        long factor = 1L << exponent;
        if (replayRetryBackoffBaseMs > Long.MAX_VALUE / factor) {
            return replayRetryBackoffMaxMs;
        }
        return Math.min(replayRetryBackoffMaxMs, replayRetryBackoffBaseMs * factor);
    }

    /**
     * Applies one {@link ReapDecision} to the live record and appends its single tombstone. Assumes
     * the lock is held and that {@code decision} came from {@link #classify} for the same record in
     * the same pass. Reclaims are queued and removed by the caller so the entry map is never
     * structurally modified while iterating over the snapshot.
     */
    private void applyDecision(String id, JournalRecord record, ReapDecision decision,
                               List<String> reclaimQueue, Instant now) {
        AuditEntry base = record.base;
        switch (decision.action()) {
            case ROLLBACK_CLAIM -> {
                int attempt = record.replayLeaseExhaustionCount + 1;
                // REQ-01/REQ-02: the claim is rolled back with the attempt counter incremented
                // and the backoff deadline published, so the retry is admitted only when due. The
                // detail computed by classify() (attempt + deadline) is reused verbatim so the
                // record and its tombstone stay byte-identical (REQ-05).
                ReplayRecord rolledBack = new ReplayRecord(ReplayState.FAILED, now,
                        boundedDetail(ReplayState.FAILED, decision.detail()),
                        null, decision.nextRetryAt(), null);
                record.replayLeaseExhaustionCount = attempt;
                record.replayOwnerToken = null;
                record.replay = rolledBack;
                record.base = withReplay(base, rolledBack);
            }
            case FAIL_ENTRY -> {
                if (decision.reason() == ReapReason.MANUALLY_REAPED) {
                    record.manualReapRequested = false;
                }
                if (decision.reason() == ReapReason.REPLAY_LEASE_QUARANTINED) {
                    // REQ-04: the pre-quarantine SUCCEEDED facts are captured privately before the
                    // entry is overwritten below, so an operator reset can restore truth rather
                    // than a relabelled guess. The snapshot never reaches AuditEntry.
                    record.quarantineSnapshot = new QuarantineSnapshot(base.state(),
                            base.completedAt(), base.result(), base.errorCode(),
                            base.replayable());
                    // REQ-04: one final rollback of the lapsed claim, then the entry is failed
                    // for good — the flag makes every later pass skip it.
                    ReplayRecord quarantinedClaim = new ReplayRecord(ReplayState.FAILED, now,
                            boundedDetail(ReplayState.FAILED, decision.detail()), null, null, null);
                    record.replayLeaseExhaustionCount++;
                    record.replayLeaseQuarantined = true;
                    record.replayOwnerToken = null;
                    record.replay = quarantinedClaim;
                }
                record.base = new AuditEntry(base.id(), base.requestId(), base.operation(),
                        JournalState.FAILED, base.createdAt(), now, base.request(), null,
                        decision.errorCode(), base.replayable(), record.replay);
            }
            case RECLAIM_ENTRY -> reclaimQueue.add(id);
            default -> throw new IllegalStateException("Unclassified reap action: " + decision.action());
        }
        recordReap(id, base.operation(), decision.reason(), decision.detail(), now);
    }

    /** What to do to the entry behind one eligible reap reason. */
    private enum ReapAction { ROLLBACK_CLAIM, FAIL_ENTRY, RECLAIM_ENTRY }

    /**
     * One classified eligibility decision: the reason, the action it implies, its tombstone text
     * and — for a {@code ROLLBACK_CLAIM} — the bounded-retry deadline to publish (REQ-02).
     */
    private record ReapDecision(ReapReason reason, ReapAction action, String errorCode, String detail,
                                Instant nextRetryAt) {}

    /**
     * Newest-first snapshot of reaped-entry tombstones, clamped to {@code [1, maxEntries]} and,
     * when {@code reason} is non-null, restricted to tombstones carrying that reason.
     *
     * <p>Read-only: it never runs a reap pass, never appends a tombstone and never touches an
     * entry, so polling it cannot reclaim anything. The filter is applied before the size check,
     * so {@code limit} bounds the returned rows, not the scanned rows.</p>
     */
    public List<ReapRecord> reapLog(int limit, ReapReason reason) {
        int effectiveLimit = Math.min(Math.max(1, limit), maxEntries);
        synchronized (lock) {
            List<ReapRecord> snapshot = new ArrayList<>();
            Iterator<ReapRecord> it = reaped.descendingIterator();
            while (it.hasNext() && snapshot.size() < effectiveLimit) {
                ReapRecord tombstone = it.next();
                if (reason == null || tombstone.reason() == reason) {
                    snapshot.add(tombstone);
                }
            }
            return snapshot;
        }
    }

    /**
     * Newest-first snapshot of reaped-entry tombstones, clamped to {@code [1, maxEntries]}.
     */
    public List<ReapRecord> reapLog(int limit) {
        return reapLog(limit, null);
    }

    /**
     * Newest-first snapshot of operator-abort rows, clamped to {@code [1, maxEntries]}.
     *
     * <p>Read-only: it never aborts, claims, reaps or trims, so polling it cannot end a claim.
     * Rows are payload-free by construction ({@link ReplayAbortRecord}), and a row outlives its
     * entry's eviction until its own cap evicts it.</p>
     */
    public List<ReplayAbortRecord> abortLog(int limit) {
        int effectiveLimit = Math.min(Math.max(1, limit), maxEntries);
        synchronized (lock) {
            List<ReplayAbortRecord> snapshot = new ArrayList<>();
            Iterator<ReplayAbortRecord> it = abortLog.descendingIterator();
            while (it.hasNext() && snapshot.size() < effectiveLimit) {
                snapshot.add(it.next());
            }
            return snapshot;
        }
    }

    /**
     * Newest-first snapshot of operator replay-quarantine reset rows, clamped to
     * {@code [1, maxEntries]}.
     *
     * <p>Read-only: it never resets, claims, reaps or trims, so polling it cannot change journal
     * state. Rows are payload-free by construction ({@link ReplayResetRecord}), and a row outlives
     * its entry's eviction until its own cap evicts it.</p>
     */
    public List<ReplayResetRecord> resetLog(int limit) {
        int effectiveLimit = Math.min(Math.max(1, limit), maxEntries);
        synchronized (lock) {
            List<ReplayResetRecord> snapshot = new ArrayList<>();
            Iterator<ReplayResetRecord> it = resetLog.descendingIterator();
            while (it.hasNext() && snapshot.size() < effectiveLimit) {
                snapshot.add(it.next());
            }
            return snapshot;
        }
    }

    /**
     * Newest-first snapshot of operator replay-backoff clear rows, clamped to
     * {@code [1, maxEntries]}.
     *
     * <p>Read-only: it never clears a backoff, claims, reaps or trims, so polling it cannot change
     * journal state. Rows are payload-free by construction ({@link ReplayBackoffResetRecord}), and
     * a row outlives its entry's eviction until its own cap evicts it.</p>
     */
    public List<ReplayBackoffResetRecord> backoffResetLog(int limit) {
        int effectiveLimit = Math.min(Math.max(1, limit), maxEntries);
        synchronized (lock) {
            List<ReplayBackoffResetRecord> snapshot = new ArrayList<>();
            Iterator<ReplayBackoffResetRecord> it = backoffResetLog.descendingIterator();
            while (it.hasNext() && snapshot.size() < effectiveLimit) {
                snapshot.add(it.next());
            }
            return snapshot;
        }
    }

    /** Assumes the lock is held. Appends one abort row and keeps the log bounded. */
    private void recordAbort(String entryId, OperationType operation, String claimId, String reason,
                             Instant abortedAt) {
        abortLog.addLast(ReplayAbortRecord.aborted(entryId, operation, claimId, reason, abortedAt));
        while (abortLog.size() > maxEntries) {
            abortLog.removeFirst();
        }
    }

    /** Assumes the lock is held. Appends a tombstone and keeps the log bounded. */
    private void recordReap(String entryId, OperationType operation, ReapReason reason,
                            String detail, Instant reapedAt) {
        reaped.addLast(ReapRecord.reaped(entryId, operation, reason, detail, reapedAt));
        while (reaped.size() > maxEntries) {
            reaped.removeFirst();
        }
    }

    /**
     * The capacity-protection predicate (REQ-01). Assumes the lock is held; pure — it never reads the
     * clock and never mutates, so a read-only status snapshot can evaluate it without side effects.
     *
     * <p>A record is protected while its replay is {@code IN_PROGRESS} (a live lease <em>or</em> an
     * expired lease awaiting reaper takeover), while its replay is {@code SUSPENDED}, or while it is
     * {@code REPLAY_LEASE_QUARANTINED} and still holds the snapshot operator reset needs. Terminal
     * {@code VERIFIED}/{@code MISMATCH}/{@code ABORTED} replays, non-quarantined {@code FAILED}
     * records and records with no replay yet remain evictable.</p>
     */
    private boolean isCapacityProtected(JournalRecord record) {
        ReplayRecord claim = record.replay;
        if (claim != null && (claim.state() == ReplayState.IN_PROGRESS
                || claim.state() == ReplayState.SUSPENDED)) {
            return true;
        }
        return record.replayLeaseQuarantined && record.quarantineSnapshot != null;
    }

    /**
     * Assumes the lock is held. Deterministic oldest-unprotected-victim selection (REQ-02,
     * INV-CAP-4): {@code entries} is insertion-ordered, so the first unprotected record is the
     * oldest one. Empty means every retained record is protected.
     */
    private Optional<String> oldestUnprotectedVictimId() {
        for (Map.Entry<String, JournalRecord> entry : entries.entrySet()) {
            if (!isCapacityProtected(entry.getValue())) {
                return Optional.of(entry.getKey());
            }
        }
        return Optional.empty();
    }

    /** Saturating increment so a refusal counter can never wrap into a negative value (INV-CAP-3). */
    private static int saturatedIncrement(int current) {
        return current == Integer.MAX_VALUE ? Integer.MAX_VALUE : current + 1;
    }

    /**
     * Assumes the lock is held. Trims the oldest unprotected records so {@code size() <= maxEntries}
     * holds; when only protected records remain it stops instead of evicting one and counts no
     * refusal (REQ-02, INV-CAP-2: this is not an admission).
     */
    private void enforceBound() {
        while (entries.size() > maxEntries) {
            Optional<String> victim = oldestUnprotectedVictimId();
            if (victim.isEmpty()) {
                return;
            }
            entries.remove(victim.get());
        }
    }

    /**
     * Marks PENDING entries created before {@code cutoff} as FAILED with STALE_PENDING_REAPED.
     * Public and clock-free so tests advance the cutoff instead of waiting.
     *
     * <p>Leaves the same bounded {@code STALE_PENDING} {@link ReapRecord} tombstone as the
     * {@link #reap()} pass, so this legacy sweep cannot bypass REQ-03's audit trail.</p>
     *
     * @return the number of reaped entries
     */
    public int reapStalePending(Instant cutoff) {
        Objects.requireNonNull(cutoff, "cutoff");
        Instant reapedAt = Instant.now(clock);
        int reaped = 0;
        synchronized (lock) {
            for (JournalRecord record : entries.values()) {
                AuditEntry base = record.base;
                if (base.state() == JournalState.PENDING
                        && base.createdAt() != null
                        && base.createdAt().isBefore(cutoff)) {
                    record.base = new AuditEntry(base.id(), base.requestId(), base.operation(),
                            JournalState.FAILED, base.createdAt(), reapedAt, base.request(), null,
                            STALE_PENDING_REAPED, base.replayable(), record.replay);
                    recordReap(base.id(), base.operation(), ReapReason.STALE_PENDING,
                            STALE_PENDING_DETAIL, reapedAt);
                    reaped++;
                }
            }
        }
        return reaped;
    }

    public Optional<AuditEntry> find(String id) {
        if (id == null || id.isBlank()) {
            return Optional.empty();
        }
        synchronized (lock) {
            JournalRecord record = entries.get(id);
            return record == null ? Optional.empty() : Optional.of(record.base);
        }
    }

    /**
     * The configured journal bound ({@code utiltools.audit.max-entries}); consumers clamp their own
     * limits to it so a sweep can never scan more entries than the journal can hold.
     */
    public int maxEntries() {
        return maxEntries;
    }

    /**
     * Newest-first snapshot, clamped to {@code [1, maxEntries]}; a null state means all states.
     */
    public List<AuditEntry> list(int limit, JournalState state) {
        return list(limit, state, null);
    }

    /**
     * Newest-first projection, optionally narrowed by entry state and by operation type.
     *
     * <p>Filtering happens under the same lock as the snapshot, so a burst cannot slip an
     * out-of-filter entry into the page. A {@code null} filter means "no filter", which keeps the
     * pre-operation call sites byte-for-byte equivalent.</p>
     *
     * @param limit     page size, clamped to {@code 1..max-entries}
     * @param state     entry state filter ({@code null} = any state)
     * @param operation operation filter ({@code null} = any operation)
     */
    public List<AuditEntry> list(int limit, JournalState state, OperationType operation) {
        int effectiveLimit = Math.min(Math.max(1, limit), maxEntries);
        synchronized (lock) {
            List<AuditEntry> snapshot = new ArrayList<>();
            Iterator<JournalRecord> it = entries.values().iterator();
            List<JournalRecord> ordered = new ArrayList<>();
            it.forEachRemaining(ordered::add);
            for (int i = ordered.size() - 1; i >= 0 && snapshot.size() < effectiveLimit; i--) {
                AuditEntry entry = ordered.get(i).base;
                if ((state == null || entry.state() == state)
                        && (operation == null || entry.operation() == operation)) {
                    snapshot.add(entry);
                }
            }
            return snapshot;
        }
    }

    /**
     * Atomically claims {@code id} for replay. Under the journal lock the entry must still exist,
     * be {@code SUCCEEDED}, deterministic and replayable, and must not already carry a live claim;
     * an {@code IN_PROGRESS} claim whose lease expired may be taken over (lazy expiry, evaluated
     * here — there is no sweeper).
     *
     * <p>Public so journal-level tests can assert ownership; production callers are
     * {@link AuditReplayService} only.</p>
     *
     * <p>A {@code SUSPENDED} record is refused explicitly, before the live-lease and backoff
     * guards (INV-SUSP-6): a suspended claim holds no lease and no owner, so no fresh claim may
     * be minted over it — the cure is {@link #resumeReplay(String, String)}.</p>
     *
     * @return the entry with an {@code IN_PROGRESS} replay record plus the opaque owner token
     * @throws ReplayConflictException when the entry is unknown, ineligible, actively claimed or suspended
     */
    public ReplayClaim claimReplay(String id) {
        synchronized (lock) {
            JournalRecord record = id == null ? null : entries.get(id);
            if (record == null) {
                throw new ReplayConflictException(id, "entry no longer exists");
            }
            Instant now = Instant.now(clock);
            ReplayRecord current = record.replay;
            if (current != null && current.state() == ReplayState.SUSPENDED) {
                throw new ReplayConflictException(id, "replay claim is suspended ("
                        + current.suspensionId() + "); resume the claim before replaying");
            }
            if (current != null && current.state() == ReplayState.IN_PROGRESS
                    && current.leaseExpiresAt() != null && current.leaseExpiresAt().isAfter(now)) {
                throw new ReplayConflictException(id,
                        "entry already has an active replay claim (lease expires at "
                                + current.leaseExpiresAt() + ")");
            }
            // REQ-02: bounded-retry admission — a rolled-back claim is refused, without touching
            // the record, until its backoff deadline; a quarantined entry has no schedule and so
            // falls through to the state message below (REQ-03).
            if (current != null && current.nextRetryAt() != null
                    && current.nextRetryAt().isAfter(now)) {
                throw new ReplayConflictException(id, "replay backoff in effect until "
                        + current.nextRetryAt() + " (attempt " + record.replayLeaseExhaustionCount
                        + " of " + replayLeaseQuarantineThreshold + ")");
            }
            AuditEntry base = record.base;
            if (base.state() != JournalState.SUCCEEDED) {
                throw new ReplayConflictException(id, "entry is " + base.state()
                        + (record.replayLeaseQuarantined
                        ? " (" + ReapReason.REPLAY_LEASE_QUARANTINED.name() + ")" : "")
                        + " and cannot be replayed");
            }
            if (base.operation() == null || !base.operation().isDeterministic()) {
                throw new ReplayConflictException(id, "operation " + base.operation()
                        + " is non-deterministic");
            }
            if (!base.replayable()) {
                throw new ReplayConflictException(id,
                        "entry is not replayable (payload exceeds utiltools.audit.max-replay-bytes)");
            }
            Instant leaseExpiresAt = now.plusSeconds(replayLeaseSeconds);
            ReplayRecord claimed = new ReplayRecord(ReplayState.IN_PROGRESS, now, "replay in progress",
                    leaseExpiresAt, null, UUID.randomUUID().toString());
            record.replayOwnerToken = UUID.randomUUID().toString();
            record.replay = claimed;
            record.base = withReplay(base, claimed);
            return new ReplayClaim(record.base, record.replayOwnerToken, leaseExpiresAt,
                    claimed.claimId());
        }
    }

    /**
     * Records the terminal replay outcome, but only for the owner of a live claim: the token must
     * match the one issued by {@link #claimReplay(String)}, the claim must still be
     * {@code IN_PROGRESS} and its lease must not have expired. A stale token, an expired or
     * already-completed claim and an evicted entry are all rejected without touching the current
     * replay record or the entry's original state, result and completedAt.
     *
     * <p>Public so journal-level tests can assert ownership; production callers are
     * {@link AuditReplayService} only.</p>
     *
     * @param state {@code VERIFIED}, {@code MISMATCH} or {@code FAILED}
     * @param detail human-readable outcome, truncated to a bounded length
     * @return true when the outcome was written by the live owner, false otherwise
     */
    public boolean completeReplay(String id, String ownerToken, ReplayState state, String detail) {
        if (state != ReplayState.VERIFIED && state != ReplayState.MISMATCH && state != ReplayState.FAILED) {
            throw new IllegalArgumentException("Replay can only complete as VERIFIED, MISMATCH or FAILED, not " + state);
        }
        synchronized (lock) {
            JournalRecord record = id == null ? null : entries.get(id);
            if (record == null) {
                return false;
            }
            ReplayRecord current = record.replay;
            if (current == null || current.state() != ReplayState.IN_PROGRESS) {
                return false;
            }
            if (ownerToken == null || !ownerToken.equals(record.replayOwnerToken)) {
                return false;
            }
            Instant now = Instant.now(clock);
            if (current.leaseExpiresAt() != null && !current.leaseExpiresAt().isAfter(now)) {
                return false;
            }
            ReplayRecord completed = new ReplayRecord(state, now, boundedDetail(state, detail), null,
                    null, null);
            record.replayOwnerToken = null;
            record.replay = completed;
            record.base = withReplay(record.base, completed);
            return true;
        }
    }

    /**
     * Renews the lease of the live claim on {@code id} for one more
     * {@code utiltools.audit.replay-lease-seconds} window, but only for its current owner: the
     * entry must exist, the replay must still be {@code IN_PROGRESS}, the token must be the one
     * currently issued by {@link #claimReplay(String)} and the lease must not already have expired.
     * A stale token, a missing entry, a terminal claim and an expired lease are all refused without
     * mutating the journal, so a renewal can never resurrect a claim the reaper may already have
     * rolled back.
     *
     * <p>Renewal and reaping both run under the journal lock and read the same
     * {@code leaseExpiresAt}, so a renewal racing a {@code REPLAY_LEASE_EXPIRED} pass resolves to
     * exactly one winner.</p>
     *
     * <p>Public so journal-level tests can assert the fence; production callers are
     * {@link AuditReplayService} only.</p>
     *
     * @return the new {@code leaseExpiresAt}, or empty when the renewal was refused
     */
    public Optional<Instant> renewReplayLease(String id, String ownerToken) {
        synchronized (lock) {
            JournalRecord record = id == null ? null : entries.get(id);
            if (record == null) {
                return Optional.empty();
            }
            ReplayRecord current = record.replay;
            if (current == null || current.state() != ReplayState.IN_PROGRESS) {
                return Optional.empty();
            }
            if (ownerToken == null || !ownerToken.equals(record.replayOwnerToken)) {
                return Optional.empty();
            }
            Instant now = Instant.now(clock);
            // Same boundary as completeReplay and classify, so renewal and reap cannot disagree.
            if (current.leaseExpiresAt() == null || !current.leaseExpiresAt().isAfter(now)) {
                return Optional.empty();
            }
            Instant renewedUntil = now.plusSeconds(replayLeaseSeconds);
            if (renewedUntil.isBefore(current.leaseExpiresAt())) {
                // A renewal may extend a lease but never shorten it.
                renewedUntil = current.leaseExpiresAt();
            }
            ReplayRecord renewed = new ReplayRecord(ReplayState.IN_PROGRESS, current.replayedAt(),
                    "replay in progress", renewedUntil, null, current.claimId());
            record.replay = renewed;
            record.base = withReplay(record.base, renewed);
            return Optional.of(renewedUntil);
        }
    }

    /**
     * Operator abort of a replay claim (REQ-03): the only way a wedged {@code IN_PROGRESS} claim
     * ends without waiting for its lease to lapse, and the only exit from {@code SUSPENDED}.
     *
     * <p>The transition is <strong>{@code SUSPENDED -> ABORTED}</strong> (a suspended claim holds
     * no lease by construction, so no lease check applies) and <strong>{@code IN_PROGRESS ->
     * ABORTED}</strong> for both a live leased claim and an <em>ownerless</em> resumed claim whose
     * {@code leaseExpiresAt} is {@code null}. A leased claim with an expired lease stays owned by
     * the reaper and is refused.</p>
     *
     * <p>One {@code synchronized (lock)} block makes abort, completion, renewal, suspend, resume,
     * reaping and eviction serialize, so exactly one transition wins. The guard order is fixed:</p>
     *
     * <ol>
     *   <li>unknown (or evicted) entry -&gt; {@link AuditEntryNotFoundException} (404);</li>
     *   <li>repeat abort carrying the current {@code claimId} -&gt; 200 with the entry unchanged
     *       and no new abort row (idempotent), including a repeat of an abort that started from
     *       {@code SUSPENDED} or from a lease-less {@code IN_PROGRESS} claim;</li>
     *   <li>blank or stale {@code claimId} -&gt; {@link ReplayConflictException} (409), no
     *       mutation;</li>
     *   <li>no replay, or a terminal {@code VERIFIED}/{@code MISMATCH}/{@code FAILED} replay
     *       -&gt; {@link ReplayConflictException}, no mutation;</li>
     *   <li>{@code SUSPENDED} -&gt; accepted with no lease check; {@code IN_PROGRESS} with a
     *       non-null expired lease -&gt; {@link ReplayConflictException} (the reaper owns that
     *       claim); {@code IN_PROGRESS} with a null lease -&gt; accepted (ownerless resumed
     *       claim);</li>
     *   <li>otherwise write {@code ABORTED}.</li>
     * </ol>
     *
     * <p>The success path never touches the entry's {@code state}, {@code result} or {@code
     * completedAt} — {@code withReplay} carries them through — never moves the replay-lease
     * exhaustion/quarantine counters, preserves {@code claimId} (a later claim mints a fresh one),
     * clears the suspension fields ({@code suspensionId}, {@code suspendedAt}, {@code reason}),
     * the lease ({@code leaseExpiresAt}) and {@code nextRetryAt}, and clears the owner token, so
     * the original owner's {@code completeReplay} returns {@code false} and its {@code
     * renewReplayLease} returns empty.</p>
     *
     * @return the post-abort entry, with replay {@code ABORTED}
     * @throws AuditEntryNotFoundException when no such entry exists
     * @throws ReplayConflictException when the claimId is stale, the replay is terminal or the
     *         leased claim has already expired
     */
    public AuditEntry abortReplay(String id, String claimId, String reason) {
        synchronized (lock) {
            JournalRecord record = id == null ? null : entries.get(id);
            if (record == null) {
                throw new AuditEntryNotFoundException(id);
            }
            AuditEntry base = record.base;
            ReplayRecord current = record.replay;
            if (current != null && current.state() == ReplayState.ABORTED
                    && claimId != null && claimId.equals(current.claimId())) {
                // Idempotent repeat: one abort row per successful abort, never two.
                return base;
            }
            if (claimId == null || claimId.isBlank() || current == null
                    || !claimId.equals(current.claimId())) {
                throw new ReplayConflictException(id,
                        "replay abort requires the current replay claimId");
            }
            ReplayState state = current.state();
            // A SUSPENDED claim is ownerless (no lease, invisible to the reaper): it is aborted
            // without any lease check. Terminal VERIFIED/MISMATCH/FAILED replays are refused.
            if (state != ReplayState.IN_PROGRESS && state != ReplayState.SUSPENDED) {
                throw new ReplayConflictException(id, "entry has no live replay claim to abort");
            }
            Instant now = Instant.now(clock);
            // Only a leased IN_PROGRESS claim is fenced by its lease: an expired lease stays owned
            // by the reaper, while a null lease marks an ownerless claim re-admitted by resume.
            if (state == ReplayState.IN_PROGRESS && current.leaseExpiresAt() != null
                    && !current.leaseExpiresAt().isAfter(now)) {
                throw new ReplayConflictException(id, "replay claim lease expired at "
                        + current.leaseExpiresAt() + "; the reaper owns it");
            }
            String note = reason == null || reason.isBlank()
                    ? "replay aborted" : "replay aborted: " + reason;
            ReplayRecord aborted = new ReplayRecord(ReplayState.ABORTED, current.replayedAt(),
                    boundedDetail(ReplayState.FAILED, note), null, null, current.claimId());
            record.replayOwnerToken = null;
            record.replay = aborted;
            record.base = withReplay(base, aborted);
            recordAbort(base.id(), base.operation(), current.claimId(), reason, now);
            return record.base;
        }
    }

    /**
     * Operator suspension of a live replay claim (REQ-04): transitions
     * {@code IN_PROGRESS -> SUSPENDED}, mints a {@code suspensionId}, clears the lease
     * and owner token. The entry remains journaled; only the claim fence is frozen.
     *
     * @param id     entry id
     * @param reason optional operator note (bounded)
     * @return the post-suspend entry
     * @throws AuditEntryNotFoundException when no such entry exists
     * @throws ReplayConflictException when the entry is already suspended, has no live claim,
     *         or the claim lease has expired
     */
    public AuditEntry suspendReplay(String id, String reason) {
        synchronized (lock) {
            JournalRecord record = id == null ? null : entries.get(id);
            if (record == null) {
                throw new AuditEntryNotFoundException(id);
            }
            ReplayRecord current = record.replay;
            // Guard #2 (pinned §4.2 order): already suspended → 409 "already suspended"
            if (current != null && current.state() == ReplayState.SUSPENDED) {
                throw new ReplayConflictException(id, "replay claim is already suspended");
            }
            // Guard #3: no live claim or non-IN_PROGRESS state → 409
            if (current == null || current.state() != ReplayState.IN_PROGRESS) {
                throw new ReplayConflictException(id, "entry has no live claim to suspend");
            }
            // Guard #4: expired lease → 409 (DOD-07; threat-model §5)
            Instant now = Instant.now(clock);
            if (current.leaseExpiresAt() != null && !current.leaseExpiresAt().isAfter(now)) {
                throw new ReplayConflictException(id,
                        "entry has an expired replay lease; claim before suspending");
            }
            String suspensionId = UUID.randomUUID().toString();
            String note = reason == null || reason.isBlank()
                    ? "replay suspended" : "replay suspended: " + reason;
            ReplayRecord suspended = new ReplayRecord(ReplayState.SUSPENDED, current.replayedAt(),
                    boundedDetail(ReplayState.SUSPENDED, note), null,
                    null, current.claimId(),
                    suspensionId, now, reason);
            record.replayOwnerToken = null;
            record.replay = suspended;
            record.base = withReplay(record.base, suspended);
            return record.base;
        }
    }

    /**
     * Operator resume of a suspended replay claim (REQ-05): transitions
     * {@code SUSPENDED -> IN_PROGRESS} with a fresh {@code claimId}, no lease, no owner
     * token. The suspension fields are cleared.
     *
     * @param id       entry id
     * @param reason   optional operator note
     * @return the post-resume entry
     * @throws AuditEntryNotFoundException when no such entry exists
     * @throws ReplayConflictException when the entry is not suspended
     */
    public AuditEntry resumeReplay(String id, String reason) {
        synchronized (lock) {
            JournalRecord record = id == null ? null : entries.get(id);
            if (record == null) {
                throw new AuditEntryNotFoundException(id);
            }
            ReplayRecord current = record.replay;
            if (current == null || current.state() != ReplayState.SUSPENDED) {
                throw new ReplayConflictException(id, "entry has no active suspension to resume");
            }
            Instant now = Instant.now(clock);
            String note = reason == null || reason.isBlank()
                    ? "replay resumed" : "replay resumed: " + reason;
            ReplayRecord resumed = new ReplayRecord(ReplayState.IN_PROGRESS, now,
                    boundedDetail(ReplayState.IN_PROGRESS, note), null, null,
                    UUID.randomUUID().toString(), null, null, null);
            record.replayOwnerToken = null;
            record.replay = resumed;
            record.base = withReplay(record.base, resumed);
            return record.base;
        }
    }

    /**
     * Operator-fenced recovery from replay-lease quarantine (REQ-03/REQ-05): restores the
     * pre-quarantine {@code SUCCEEDED} snapshot captured by {@link #applyDecision} and clears the
     * quarantine state, so the entry is genuinely replayable again instead of merely relabelled.
     *
     * <p>One {@code synchronized (lock)} block covers every read and every write, so reset
     * serializes with {@code claimReplay}, {@code completeReplay}, {@code renewReplayLease},
     * {@code abortReplay}, reap/reapManually and eviction, and exactly one reset can win. The
     * guard order is fixed and each guard throws before any assignment, so a refusal leaves the
     * journal byte-identical:</p>
     *
     * <ol>
     *   <li>unknown (or evicted) entry -&gt; {@link AuditEntryNotFoundException} (404);</li>
     *   <li>not replay-lease quarantined -&gt; {@link ReplayConflictException} (409);</li>
     *   <li>not {@code FAILED} -&gt; 409;</li>
     *   <li>{@code errorCode} is not {@code REPLAY_LEASE_QUARANTINED} -&gt; 409;</li>
     *   <li>stale {@code expectedExhaustionCount} fence -&gt; 409;</li>
     *   <li>a live {@code IN_PROGRESS} claim is present (defensive) -&gt; 409;</li>
     *   <li>no captured snapshot (entry quarantined before this feature shipped) -&gt; 409.</li>
     * </ol>
     *
     * <p>The success path restores the captured {@code state}, {@code completedAt}, {@code result},
     * {@code errorCode} and {@code replayable}; zeroes {@code replayLeaseExhaustionCount} and clears
     * {@code replayLeaseQuarantined} and the owner token; drops the snapshot so a later quarantine
     * cycle captures fresh facts; leaves the terminal {@code FAILED} replay record, the
     * {@code REAPED} tombstone and the append-only tombstone-derived counts untouched; and appends
     * exactly one payload-free {@link ReplayResetRecord} row, keeping the log bounded.</p>
     *
     * @return the restored entry, replay record unchanged so a fresh claim is admitted
     * @throws AuditEntryNotFoundException when no such entry exists (unknown or evicted)
     * @throws ReplayConflictException when the entry is not resettable or the fence is stale
     */
    public AuditEntry resetReplayQuarantine(String id, int expectedExhaustionCount, String reason) {
        synchronized (lock) {
            JournalRecord record = id == null ? null : entries.get(id);
            if (record == null) {
                throw new AuditEntryNotFoundException(id);
            }
            if (!record.replayLeaseQuarantined) {
                throw new ReplayConflictException(id,
                        "entry is not replay-lease quarantined and cannot be reset");
            }
            AuditEntry pre = record.base;
            if (pre.state() != JournalState.FAILED) {
                throw new ReplayConflictException(id, "entry is " + pre.state()
                        + " and cannot be reset from replay-lease quarantine");
            }
            if (!ReapReason.REPLAY_LEASE_QUARANTINED.name().equals(pre.errorCode())) {
                throw new ReplayConflictException(id, "entry is FAILED for " + pre.errorCode()
                        + ", not " + ReapReason.REPLAY_LEASE_QUARANTINED.name());
            }
            if (expectedExhaustionCount != record.replayLeaseExhaustionCount) {
                throw new ReplayConflictException(id, "stale expectedExhaustionCount "
                        + expectedExhaustionCount + "; observed "
                        + record.replayLeaseExhaustionCount + " (re-read the quarantine state)");
            }
            if (record.replay != null && record.replay.state() == ReplayState.IN_PROGRESS) {
                throw new ReplayConflictException(id,
                        "entry has a live replay claim and cannot be reset");
            }
            QuarantineSnapshot snapshot = record.quarantineSnapshot;
            if (snapshot == null) {
                throw new ReplayConflictException(id,
                        "no pre-quarantine snapshot was captured for this entry");
            }
            int previousCount = record.replayLeaseExhaustionCount;
            Instant now = Instant.now(clock);
            record.base = new AuditEntry(pre.id(), pre.requestId(), pre.operation(),
                    snapshot.state(), pre.createdAt(), snapshot.completedAt(), pre.request(),
                    snapshot.result(), snapshot.errorCode(), snapshot.replayable(), record.replay);
            record.replayLeaseExhaustionCount = 0;
            record.replayLeaseQuarantined = false;
            record.replayOwnerToken = null;
            record.quarantineSnapshot = null;
            resetLog.addLast(ReplayResetRecord.reset(pre.id(), pre.operation(), previousCount,
                    replayLeaseQuarantineThreshold, reason, now));
            while (resetLog.size() > maxEntries) {
                resetLog.removeFirst();
            }
            return record.base;
        }
    }

    /**
     * Operator-fenced clear of a waiting replay backoff (REQ-02, REQ-03, REQ-06): drops
     * {@code replay.nextRetryAt} on an entry whose claim lease expired, so the next
     * {@link #claimReplay(String)} is admitted immediately instead of waiting out the remaining
     * exponential delay.
     *
     * <p>One {@code synchronized (lock)} block covers every read and every write, so the clear
     * serializes with {@code claimReplay}, {@code completeReplay}, {@code renewReplayLease},
     * {@code abortReplay}, {@code suspendReplay}, {@code resumeReplay},
     * {@code resetReplayQuarantine}, {@code reap}/{@code reapManually} and eviction, and exactly one
     * transition can win. The guard order is fixed and each guard throws before any assignment, so
     * a refusal leaves the entry, the counters, the owner token and every log byte-identical:</p>
     *
     * <ol>
     *   <li>unknown (or evicted) entry -&gt; {@link AuditEntryNotFoundException} (404);</li>
     *   <li>no replay record (the entry was never claimed) -&gt; 409;</li>
     *   <li>replay-lease quarantined (that exit is {@code POST /entries/{id}/replay/reset}) -&gt; 409;</li>
     *   <li>entry state not {@code SUCCEEDED} -&gt; 409;</li>
     *   <li>replay state not {@code FAILED} — this is also where a live {@code IN_PROGRESS} and a
     *       suspended claim are refused, because the replay state is one field -&gt; 409;</li>
     *   <li>no {@code nextRetryAt} pending -&gt; 409;</li>
     *   <li>deadline already elapsed ({@code !nextRetryAt.isAfter(now)}) -&gt; 409;</li>
     *   <li>stale {@code expectedNextRetryAt} fence (exact {@code Instant} equality) -&gt; 409.</li>
     * </ol>
     *
     * <p>The success path clears <em>only</em> {@code nextRetryAt}: it preserves
     * {@link ReplayState#FAILED}, {@code replayedAt}, the replay detail, the {@code claimId}, the
     * suspension fields, the replay-lease exhaustion counter, the quarantine state and snapshot, the
     * tombstone counts, the owner token and the entry's {@code state}/{@code result}/
     * {@code completedAt}/{@code replayable}, so a later lease expiry still rebuilds the next
     * deadline from the unchanged counter and still quarantines the entry at
     * {@code utiltools.audit.replay-lease-quarantine-threshold}; it appends exactly one payload-free
     * {@link ReplayBackoffResetRecord} row, keeping the log bounded.</p>
     *
     * @return the entry with {@code replay.nextRetryAt} cleared and its replay state still
     *         {@code FAILED}
     * @throws AuditEntryNotFoundException when no such entry exists (unknown or evicted)
     * @throws ReplayConflictException when the entry holds no waiting backoff or the fence is stale
     */
    public AuditEntry resetReplayBackoff(String id, Instant expectedNextRetryAt, String reason) {
        synchronized (lock) {
            JournalRecord record = id == null ? null : entries.get(id);
            if (record == null) {
                throw new AuditEntryNotFoundException(id);
            }
            Instant now = Instant.now(clock);
            ReplayRecord current = record.replay;
            if (current == null) {
                throw new ReplayConflictException(id,
                        "no replay record is present to clear a backoff on");
            }
            if (record.replayLeaseQuarantined) {
                throw new ReplayConflictException(id, "entry is replay-lease quarantined; use POST"
                        + " /entries/" + id + "/replay/reset");
            }
            AuditEntry pre = record.base;
            if (pre.state() != JournalState.SUCCEEDED) {
                throw new ReplayConflictException(id, "entry is " + pre.state()
                        + " and holds no replay backoff to reset");
            }
            if (current.state() != ReplayState.FAILED) {
                throw new ReplayConflictException(id, "replay is " + current.state()
                        + " and holds no backoff deadline to reset");
            }
            Instant nextRetryAt = current.nextRetryAt();
            if (nextRetryAt == null) {
                throw new ReplayConflictException(id, "no replay backoff deadline is pending");
            }
            if (!nextRetryAt.isAfter(now)) {
                throw new ReplayConflictException(id, "replay backoff deadline " + nextRetryAt
                        + " has already elapsed");
            }
            if (expectedNextRetryAt == null || !expectedNextRetryAt.equals(nextRetryAt)) {
                throw new ReplayConflictException(id, "stale expectedNextRetryAt "
                        + expectedNextRetryAt + "; observed " + nextRetryAt
                        + " (re-read the entry)");
            }
            // REQ-03: only nextRetryAt changes. The exhaustion counter, the quarantine state and
            // snapshot, the owner token, the claimId and the entry's own facts are all preserved, so
            // a later lease expiry schedules the next wait from the unchanged counter and still
            // quarantines the entry at the configured threshold.
            ReplayRecord cleared = new ReplayRecord(current.state(), current.replayedAt(),
                    current.detail(), current.leaseExpiresAt(), null, current.claimId(),
                    current.suspensionId(), current.suspendedAt(), current.reason());
            record.replay = cleared;
            record.base = withReplay(pre, cleared);
            backoffResetLog.addLast(ReplayBackoffResetRecord.cleared(pre.id(), pre.operation(),
                    nextRetryAt, record.replayLeaseExhaustionCount,
                    replayLeaseQuarantineThreshold, reason, now));
            while (backoffResetLog.size() > maxEntries) {
                backoffResetLog.removeFirst();
            }
            return record.base;
        }
    }

    /** The claim lease window, so the replay service can derive its heartbeat cadence. */
    public long replayLeaseSeconds() {
        return replayLeaseSeconds;
    }

    /** Rollbacks of one entry's replay claim allowed before quarantine; exposed read-only. */
    public int replayLeaseQuarantineThreshold() {
        return replayLeaseQuarantineThreshold;
    }

    /**
     * Read-only quarantine snapshot: the effective quarantine threshold, how many bounded
     * {@code REPLAY_LEASE_QUARANTINED} tombstones the journal holds, and how many times replay claim
     * leases have expired across the journal's entries. It also reports the live capacity-pressure
     * view (REQ-04): how many retained records capacity admission may not evict
     * ({@code protectedCount}) and how many admissions have been refused because every retained
     * record was protected ({@code capacityRefusals}).
     *
     * <p>Read-only (INV-QS-1): it never runs a reap pass and never calls {@code classify},
     * {@code applyDecision}, {@code recordReap}, {@code enforceBound} or {@code claimReplay}, so
     * polling it cannot roll back a claim, fail an entry or append a tombstone. One
     * {@code synchronized (lock)} block (INV-QS-3) makes the values one journal instant, and
     * the work is {@code O(maxEntries)} field reads with no snapshot list allocation (INV-QS-6).
     * {@code protectedCount} is evaluated with the pure {@link #isCapacityProtected} predicate over
     * the same loop that sums the expirations, so the read stays allocation-free and mutation-free.</p>
     *
     * <p>Each counter has exactly one source (INV-QS-2): {@code totalExpirationCount} sums the
     * per-entry {@code replayLeaseExhaustionCount} — the counter that drives quarantine, including
     * entries already quarantined — and {@code quarantinedCount} counts tombstones carrying
     * {@link ReapReason#REPLAY_LEASE_QUARANTINED}. Tombstone counts are never added to the
     * expiration sum, because a {@code ROLLBACK_CLAIM} reap both increments the counter and appends
     * a {@code REPLAY_LEASE_EXPIRED} tombstone.</p>
     *
     * <p>After a successful {@link #resetReplayQuarantine} the two counters necessarily diverge
     * (REQ-08): {@code totalExpirationCount} may fall, because a reset entry's live counter is
     * zeroed and therefore contributes {@code 0}, while {@code quarantinedCount} never falls,
     * because the reap log is append-only and the historical
     * {@code REPLAY_LEASE_QUARANTINED} tombstone is kept. {@code quarantinedCount} is thus a
     * lifetime tombstone count, not a live quarantine census.</p>
     */
    public QuarantineStatusResponse quarantineStatus() {
        synchronized (lock) {
            int expirations = 0;
            int protectedRecords = 0;
            for (JournalRecord record : entries.values()) {
                expirations += record.replayLeaseExhaustionCount;
                if (isCapacityProtected(record)) {
                    protectedRecords++;
                }
            }
            int quarantined = 0;
            for (ReapRecord tombstone : reaped) {
                if (tombstone.reason() == ReapReason.REPLAY_LEASE_QUARANTINED) {
                    quarantined++;
                }
            }
            return new QuarantineStatusResponse(replayLeaseQuarantineThreshold, quarantined,
                    expirations, protectedRecords, capacityRefusals);
        }
    }

    /**
     * Package-visible (REQ-04): how many retained records capacity admission may not evict right
     * now — replay claims that are {@code IN_PROGRESS} or {@code SUSPENDED} and quarantined records
     * that still hold their quarantine snapshot. Reads the same predicate under the same lock as the
     * admission path, so a unit test can assert protection transitions directly.
     */
    int protectedCount() {
        synchronized (lock) {
            int protectedRecords = 0;
            for (JournalRecord record : entries.values()) {
                if (isCapacityProtected(record)) {
                    protectedRecords++;
                }
            }
            return protectedRecords;
        }
    }

    /**
     * Package-visible (REQ-04): how many admissions {@link #tryBegin} has refused because every
     * retained record was protected. Monotonically non-decreasing, saturating at
     * {@code Integer.MAX_VALUE} (INV-CAP-3).
     */
    int capacityRefusals() {
        synchronized (lock) {
            return capacityRefusals;
        }
    }

    /** Package-visible: only {@link AuditReplayService} may read the private original request. */
    Optional<Object> originalRequest(String id) {
        synchronized (lock) {
            JournalRecord record = entries.get(id);
            return record == null ? Optional.empty() : Optional.ofNullable(record.originalRequest);
        }
    }

    public int size() {
        synchronized (lock) {
            return entries.size();
        }
    }

    /** Keeps a bounded, always-present detail on the recorded outcome. */
    private static String boundedDetail(ReplayState state, String detail) {
        String text = detail;
        if (text == null || text.isBlank()) {
            text = state == ReplayState.FAILED ? "replay failed" : "replay completed";
        }
        return clampToCodePoints(text, MAX_DETAIL_LENGTH);
    }

    /**
     * Clamps {@code text} to at most {@code maxLength} UTF-16 units without cutting a surrogate
     * pair: if the cut would land between a high and a low surrogate, the high surrogate is dropped
     * so the result never ends on a lone {@code \uD83D}-style unit.
     */
    static String clampToCodePoints(String text, int maxLength) {
        if (text == null || text.length() <= maxLength) {
            return text;
        }
        int end = maxLength;
        if (end > 0 && Character.isHighSurrogate(text.charAt(end - 1))
                && Character.isLowSurrogate(text.charAt(end))) {
            end--;
        }
        return text.substring(0, end);
    }

    /** REQ-02: "replay lease expired N times; entry quarantined", clamped like every other detail. */
    private static String quarantineDetail(int expirations) {
        return boundedDetail(ReplayState.FAILED,
                ReapReason.REPLAY_LEASE_QUARANTINED_DETAIL.formatted(expirations));
    }

    /**
     * REQ-05: replayable expiry detail naming the lapsed lease, the attempt being admitted and that
     * attempt's own retry deadline, clamped to {@link #MAX_DETAIL_LENGTH} like every other detail.
     */
    private String retryDetail(Instant leaseExpiresAt, int attempt, Instant nextRetryAt) {
        return boundedDetail(ReplayState.FAILED, REPLAY_LEASE_EXPIRED_DETAIL
                + " at " + leaseExpiresAt
                + "; retry " + attempt + " of " + replayLeaseQuarantineThreshold
                + " at " + nextRetryAt);
    }

    private static AuditEntry withReplay(AuditEntry base, ReplayRecord replay) {
        return new AuditEntry(base.id(), base.requestId(), base.operation(), base.state(),
                base.createdAt(), base.completedAt(), base.request(), base.result(),
                base.errorCode(), base.replayable(), replay);
    }

    private JournalRecord requirePending(String id, JournalState target) {
        JournalRecord record = id == null ? null : entries.get(id);
        if (record == null) {
            throw new IllegalStateException("Invalid journal transition: entry " + id + " does not exist, "
                    + "cannot transition to " + target);
        }
        if (record.base.state() != JournalState.PENDING) {
            throw new IllegalStateException("Invalid journal transition: entry " + id + " is "
                    + record.base.state() + ", cannot transition to " + target);
        }
        return record;
    }

    /** UTF-8 encoded size of a stored tree, so the byte bound is measured in bytes, not UTF-16 units. */
    private int serializedBytes(JsonNode tree) {
        return tree.toString().getBytes(StandardCharsets.UTF_8).length;
    }

    /** Recursively replaces secret values with {@code "***"}; field presence is preserved. */
    JsonNode redact(JsonNode node) {
        if (node == null) {
            return null;
        }
        if (node.isObject()) {
            ObjectNode copy = ((ObjectNode) node).deepCopy();
            List<Map.Entry<String, JsonNode>> fields = new ArrayList<>();
            copy.fields().forEachRemaining(fields::add);
            for (Map.Entry<String, JsonNode> field : fields) {
                if (isSensitive(field.getKey())) {
                    copy.put(field.getKey(), REDACTED);
                } else {
                    copy.set(field.getKey(), redact(field.getValue()));
                }
            }
            return copy;
        }
        if (node.isArray()) {
            ArrayNode copy = ((ArrayNode) node).deepCopy();
            for (int i = 0; i < copy.size(); i++) {
                copy.set(i, redact(copy.get(i)));
            }
            return copy;
        }
        return node;
    }

    private boolean isSensitive(String fieldName) {
        return fieldName != null && SENSITIVE_FIELDS.contains(fieldName.toLowerCase(Locale.ROOT));
    }

    /**
     * The pre-mutation {@code SUCCEEDED} facts needed to restore a quarantined entry truthfully
     * (REQ-04): state, completion time, result, error code and replayability. Class-private by
     * construction — it is never returned and {@link AuditEntry} has no component for it.
     */
    private record QuarantineSnapshot(JournalState state, Instant completedAt, JsonNode result,
                                      String errorCode, boolean replayable) {
    }

    private static final class JournalRecord {
        private AuditEntry base;
        private final Object originalRequest;
        /** Set when {@code begin()} withheld the request because it exceeded max-replay-bytes. */
        private final boolean requestOversize;
        private ReplayRecord replay;
        private String replayOwnerToken;
        /** Set by {@link #requestManualReap(String)} and cleared by the pass that reclaims it. */
        private boolean manualReapRequested;
        /** Rollbacks applied to this entry's replay claim; REQ-01, mutated under the journal lock. */
        private int replayLeaseExhaustionCount;
        /** Set once the entry is quarantined; REQ-06, makes the entry permanently ineligible. */
        private boolean replayLeaseQuarantined;
        /**
         * Pre-quarantine {@code SUCCEEDED} facts captured when the entry was quarantined; REQ-04,
         * private to this record so {@link AuditEntry} can never republish a redacted result.
         * Cleared by a successful reset so a later quarantine cycle captures fresh facts.
         */
        private QuarantineSnapshot quarantineSnapshot;

        private JournalRecord(AuditEntry base, Object originalRequest, ReplayRecord replay,
                              boolean requestOversize) {
            this.base = base;
            this.originalRequest = originalRequest;
            this.replay = replay;
            this.requestOversize = requestOversize;
            this.replayLeaseExhaustionCount = 0;
            this.replayLeaseQuarantined = false;
        }
    }
}
