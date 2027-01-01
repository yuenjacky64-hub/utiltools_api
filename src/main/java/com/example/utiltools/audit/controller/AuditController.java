package com.example.utiltools.audit.controller;

import com.example.utiltools.audit.dto.JournalReapResponse;
import com.example.utiltools.audit.dto.JournalVerifyResponse;
import com.example.utiltools.audit.dto.QuarantineStatusResponse;
import com.example.utiltools.audit.dto.AuditReplayAbortRequest;
import com.example.utiltools.audit.dto.AuditReplayBackoffResetRequest;
import com.example.utiltools.audit.dto.AuditReplayQuarantineResetRequest;
import com.example.utiltools.audit.dto.AuditReplayResumeRequest;
import com.example.utiltools.audit.dto.AuditReplaySuspendRequest;
import com.example.utiltools.audit.model.AuditEntry;
import com.example.utiltools.audit.model.JournalState;
import com.example.utiltools.audit.model.OperationType;
import com.example.utiltools.audit.model.ReapReason;
import com.example.utiltools.audit.model.ReapRecord;
import com.example.utiltools.audit.model.ReplayAbortRecord;
import com.example.utiltools.audit.model.ReplayBackoffResetRecord;
import com.example.utiltools.audit.model.ReplayResetRecord;
import com.example.utiltools.audit.service.AuditJournalService;
import com.example.utiltools.audit.service.AuditReplayService;
import com.example.utiltools.common.ApiResponse;
import com.example.utiltools.common.AuditEntryNotFoundException;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/v1/utils/audit")
@Tag(name = "Audit Journal", description = "Bounded in-memory operation journal with request correlation and single-winner replay verification: "
        + "a replay claims the entry (IN_PROGRESS), records VERIFIED, MISMATCH or FAILED, and answers "
        + "409 REPLAY_CONFLICT while another claim is live or when the caller's claim was lost. A running "
        + "replay renews its own claim under the journal lock every "
        + "utiltools.audit.replay-heartbeat-seconds, so a long invocation outlives the lease instead of "
        + "losing it; renewal is owner-fenced and never exposes the owner token. "
        + "POST /entries/{id}/replay/abort is the operator control that ends a wedged live or ownerless "
        + "claim - a leased IN_PROGRESS claim, a resumed lease-less IN_PROGRESS claim or a SUSPENDED "
        + "claim: it fences on the non-secret per-claim claimId, records ABORTED (a claim outcome, never an entry "
        + "state), leaves the entry SUCCEEDED and replayable, and appends one bounded row to the "
        + "payload-free abort log readable at GET /replay-aborts. "
        + "POST /entries/{id}/replay/reset is the operator-fenced exit from replay-lease quarantine: it "
        + "restores the pre-quarantine SUCCEEDED snapshot of a REPLAY_LEASE_QUARANTINED entry behind an "
        + "expectedExhaustionCount fence and appends one payload-free row to GET /replay-resets. "
        + "POST /entries/{id}/replay/backoff/reset is the operator-fenced clear of a waiting replay "
        + "backoff: it drops only replay.nextRetryAt behind an expectedNextRetryAt fence, leaves the "
        + "exhaustion counter, quarantine state and replay record otherwise untouched, and appends one "
        + "payload-free row to GET /replay-backoffs. "
        + "POST /reaps runs one bounded manual reap pass (with dry-run preview and single-entry manual "
        + "reclaim) under the same lock as the scheduled reaper")
public class AuditController {

    private final AuditJournalService journal;
    private final AuditReplayService replayService;

    public AuditController(AuditJournalService journal, AuditReplayService replayService) {
        this.journal = journal;
        this.replayService = replayService;
    }

    @GetMapping("/entries")
    @Operation(summary = "List journal entries", description = "Returns the newest entries first, optionally filtered by state and by operation "
            + "(e.g. `operation=MAINTENANCE_SCHEDULER_REJECT` for pool refusals)")
    public ApiResponse<List<AuditEntry>> list(
            @RequestParam(value = "limit", required = false, defaultValue = "50") int limit,
            @RequestParam(value = "state", required = false) JournalState state,
            @RequestParam(value = "operation", required = false) OperationType operation) {
        return ApiResponse.success(journal.list(limit, state, operation),
                "Audit entries retrieved successfully");
    }

    @GetMapping("/entries/{id}")
    @Operation(summary = "Get a single journal entry", description = "Returns one entry or 404 NOT_FOUND")
    public ApiResponse<AuditEntry> find(@PathVariable String id) {
        AuditEntry entry = journal.find(id).orElseThrow(() -> new AuditEntryNotFoundException(id));
        return ApiResponse.success(entry, "Audit entry retrieved successfully");
    }

    @PostMapping("/entries/{id}/replay")
    @Operation(summary = "Replay a journal entry", description = """
            Claims the entry atomically (replay.state IN_PROGRESS with leaseExpiresAt), re-runs the
            deterministic SUCCEEDED operation, then records VERIFIED or MISMATCH — or FAILED with a
            bounded detail when the invocation throws. The original state, result and completedAt are
            never altered. While the invocation runs, this owner renews its claim under the journal
            lock every utiltools.audit.replay-heartbeat-seconds (default half of
            utiltools.audit.replay-lease-seconds, minimum 1 second), so an operation that outlives the
            lease still completes VERIFIED or MISMATCH and produces no REPLAY_LEASE_EXPIRED tombstone;
            renewal stops in a finally block and a stale, terminal or expired claim is never extended.
            Answers 409 REPLAY_CONFLICT when another replay holds a live claim, when the caller's claim
            was lost, while the entry's bounded-retry backoff (utiltools.audit.replay-retry-backoff-base-ms,
            stamped on replay.nextRetryAt after a REPLAY_LEASE_EXPIRED rollback) is still in effect, or
            when the entry is not replayable — including a permanently quarantined entry
            (REPLAY_LEASE_QUARANTINED); a crashed replayer's IN_PROGRESS claim is
            taken over once utiltools.audit.replay-lease-seconds elapses. Only leaseExpiresAt and,
            while a bounded retry is pending, nextRetryAt are exposed on the replay record.""")
    public ApiResponse<AuditEntry> replay(@PathVariable String id) {
        return ApiResponse.success(replayService.replay(id), "Replay verification completed");
    }

    @PostMapping("/verify")
    @Operation(summary = "Sweep-verify the journal",
               description = "Replays up to `limit` (default 20, clamped to utiltools.audit.max-entries) "
                   + "newest SUCCEEDED entries and records VERIFIED / MISMATCH / FAILED per entry. Bounded: at most "
                   + "max-entries entries per call. Single-winner per entry: each entry is claimed through the same "
                   + "claimReplay lease as POST /entries/{id}/replay, so a live claim is reported SKIPPED with reason "
                   + "LIVE_CLAIM and its lease is untouched, each claim is renewed by its owner while the invocation "
                   + "runs (utiltools.audit.replay-heartbeat-seconds), and a failed invocation is recorded FAILED without "
                   + "aborting the sweep. Safe alongside the reaper and eviction: the sweep holds no journal lock while "
                   + "an operation runs, an entry evicted mid-sweep is reported SKIPPED with reason EVICTED, and the "
                   + "original state, result, completedAt, request and replayable flag are never rewritten.")
    public ApiResponse<JournalVerifyResponse> verify(
            @RequestParam(value = "limit", required = false, defaultValue = "20") int limit) {
        return ApiResponse.success(replayService.verify(limit), "Journal verification sweep completed");
    }

    @PostMapping("/reaps")
    @Operation(summary = "Run a journal reap pass",
               description = """
                       Runs exactly one bounded, synchronous reaper pass and answers its counts
                       (`scanned`, `reaped` and one count per reason: `replayLeaseExpired`,
                       `manuallyReaped`, `stalePending`, `oversizePayload`), so an operator can preview
                       or force the sweep the scheduled reaper runs. Shares the journal lock with the
                       scheduled pass: the two are serialized, each eligible entry is reaped at most
                       once per pass and exactly one tombstone is appended per reaped entry. `dryRun=true`
                       uses the same eligibility classification but mutates nothing — no
                       PENDING-to-FAILED transition, no replay-claim rollback, no tombstone, no manual
                       intent consumed and no eviction. An entry whose replay claim lease expired
                       utiltools.audit.replay-lease-quarantine-threshold times is failed for good with reason
                       REPLAY_LEASE_QUARANTINED and skipped by every later pass; that tombstone is counted in
                       `replayLeaseExpired`, so `reaped` stays the sum of the four counts. `entryId` targets one PENDING entry: intent is
                       recorded under the lock and consumed by this pass, an unknown id answers 404
                       NOT_FOUND and an already-terminal entry answers 409 REAP_CONFLICT without
                       mutating it, consuming intent or writing a tombstone. The endpoint appends no
                       audit journal entry (no recursive journalling) and no request, result, owner
                       token or lease deadline is returned.""")
    public ApiResponse<JournalReapResponse> reap(
            @RequestParam(value = "dryRun", required = false, defaultValue = "false") boolean dryRun,
            @RequestParam(value = "entryId", required = false) String entryId) {
        return ApiResponse.success(journal.reapManually(entryId, dryRun), "Manual reap pass completed");
    }

    @GetMapping("/reaps")
    @Operation(summary = "List reaper tombstones",
               description = "Returns the newest reaped-entry tombstones first, optionally filtered by reason. "
                   + "Bounded: `limit` (default 50) is clamped to utiltools.audit.max-entries. Read-only — no "
                   + "reap pass runs and no entry, tombstone or journal record is created or changed. An unknown "
                   + "reason answers 400 BAD_REQUEST.")
    public ApiResponse<List<ReapRecord>> reaps(
            @RequestParam(value = "limit", required = false, defaultValue = "50") int limit,
            @RequestParam(value = "reason", required = false) ReapReason reason) {
        return ApiResponse.success(journal.reapLog(limit, reason), "Reap tombstones retrieved successfully");
    }

    @PostMapping("/entries/{id}/replay/abort")
    @Operation(summary = "Abort a live or ownerless replay claim",
               description = """
                       Operator control that ends a replay claim immediately instead of waiting for its
                       lease to lapse. It accepts a leased `IN_PROGRESS` claim with an unexpired lease, a
                       resumed lease-less `IN_PROGRESS` claim (`leaseExpiresAt` null, no owner) and a
                       `SUSPENDED` claim (which holds no lease, so no lease check applies): `SUSPENDED ->
                       ABORTED` and ownerless `IN_PROGRESS -> ABORTED` join the existing `IN_PROGRESS ->
                       ABORTED` exit. The body carries the non-secret `claimId` of the
                       claim being aborted (required, at most 64 characters — a generation token, not an
                       authentication secret) and an optional `reason` (at most 200 characters). Abort,
                       completion, heartbeat renewal, suspend, resume, reaping and eviction serialize
                       under the journal lock, so exactly one of them wins: after a successful abort the
                       owning replay's completion is rejected, its heartbeat renewal returns empty and its
                       request answers 409 REPLAY_CONFLICT, so ABORTED can never be overwritten by VERIFIED
                       or MISMATCH. ABORTED is a claim outcome, not an entry state: the entry stays
                       SUCCEEDED with its original result and completedAt untouched, the replay-lease
                       exhaustion/quarantine counters do not move, and the entry remains replayable
                       under a fresh claimId. The suspension fields (`suspensionId`, `suspendedAt`,
                       `reason`), the lease (`leaseExpiresAt`) and `nextRetryAt` are cleared, while
                       `claimId` is preserved. Repeating the same abort with the current `claimId` is
                       idempotent (200, no new abort row). Answers 400 VALIDATION_ERROR for a blank
                       claimId or an oversized reason, 404 NOT_FOUND for an unknown entry and 409
                       REPLAY_CONFLICT for no live or ownerless claim, a stale claimId, a terminal replay
                       or an expired leased claim (the reaper owns that one), with no mutation on any
                       refusal. Success appends exactly one bounded, payload-free row to
                       GET /replay-aborts; no request, result, owner token, lease deadline or retry
                       deadline is returned.""")
    public ApiResponse<AuditEntry> abortReplay(@PathVariable String id,
                                               @Valid @RequestBody AuditReplayAbortRequest request) {
        return ApiResponse.success(replayService.abort(id, request.claimId(), request.reason()),
                "Replay claim aborted");
    }

    @PostMapping("/entries/{id}/replay/suspend")
    @Operation(summary = "Suspend a live replay claim",
               description = """
                       Operator control that temporarily suspends a live replay claim without
                       aborting it. The body is optional; when present, `reason` is a
                       required non-blank note at most 200 characters. The claim transitions
                       from IN_PROGRESS to SUSPENDED; the
                       live lease is cleared and the claim is re-admitted under a fresh claim
                       on resume. Answers 404 NOT_FOUND for an unknown entry and 409
                       REPLAY_CONFLICT for no live claim, an already-suspended claim, or an
                       expired lease, with no mutation on any refusal. Success appends exactly
                       one bounded, payload-free journal row.""")
    public ApiResponse<AuditEntry> suspendReplay(@PathVariable String id,
                                                  @Valid @RequestBody(required = false)
                                                  AuditReplaySuspendRequest request) {
        String reason = request != null ? request.reason() : null;
        return ApiResponse.success(replayService.suspend(id, reason),
                "Replay claim suspended");
    }

    @PostMapping("/entries/{id}/replay/resume")
    @Operation(summary = "Resume a suspended replay claim",
               description = """
                       Operator control that resumes a previously suspended replay claim. The
                       body carries an optional `reason` (at most 200 characters). The claim
                       transitions from SUSPENDED back to IN_PROGRESS. Answers 404 NOT_FOUND
                       for an unknown entry and 409 REPLAY_CONFLICT for no active suspension,
                       with no mutation on any refusal. Success appends exactly one bounded,
                       payload-free journal row.""")
    public ApiResponse<AuditEntry> resumeReplay(@PathVariable String id,
                                                 @Valid @RequestBody
                                                 AuditReplayResumeRequest request) {
        return ApiResponse.success(
                replayService.resume(id, request.reason()),
                "Replay claim resumed");
    }

    @GetMapping("/replay-aborts")
    @Operation(summary = "List operator replay aborts",
               description = "Returns the newest operator-abort rows first, bounded: `limit` (default 50) is "
                   + "clamped to utiltools.audit.max-entries, and the underlying abort log keeps at most "
                   + "utiltools.audit.max-entries rows with oldest-first eviction. Each row is payload-free — "
                   + "status ABORTED, entryId, operation, claimId, a bounded operator reason and abortedAt "
                   + "only: no stored request, result, owner token, lease deadline or retry deadline. "
                   + "Read-only — no claim is aborted, completed, renewed or reaped by reading the log.")
    public ApiResponse<List<ReplayAbortRecord>> replayAborts(
            @RequestParam(value = "limit", required = false, defaultValue = "50") int limit) {
        return ApiResponse.success(journal.abortLog(limit), "Replay abort rows retrieved successfully");
    }

    @PostMapping("/entries/{id}/replay/reset")
    @Operation(summary = "Reset a replay-lease quarantined entry",
               description = """
                       Operator-fenced exit from replay-lease quarantine. An entry whose replay claim
                       lease expired utiltools.audit.replay-lease-quarantine-threshold times is failed
                       for good as FAILED with errorCode REPLAY_LEASE_QUARANTINED and is skipped by
                       every later reap pass and replay; this route is the only way back. The body
                       carries the fence `expectedExhaustionCount` — the replay-lease exhaustion
                       count the operator actually observed on GET /quarantine-status or the entry
                       (required, at least 1) — plus an optional `reason` (at most 200 characters).
                       Reset, claim, completion, heartbeat renewal, abort, reap and eviction serialize
                       under the journal lock, so exactly one reset wins and no reset interleaves with
                       a claim or a reap. Success restores the entry's captured pre-quarantine
                       SUCCEEDED facts (state, completedAt, result, errorCode and replayable), zeroes
                       replayLeaseExhaustionCount, clears replayLeaseQuarantined and the owner token,
                       and leaves the terminal FAILED replay record, the REAPED tombstone and the
                       append-only REPLAY_LEASE_QUARANTINED tombstone count untouched, so a fresh
                       POST /entries/{id}/replay is admitted immediately. Answers 400
                       VALIDATION_ERROR for a missing or non-positive expectedExhaustionCount or an
                       oversized reason, 404 NOT_FOUND for an unknown or evicted entry and 409
                       REPLAY_CONFLICT when the entry is not quarantined, not FAILED with errorCode
                       REPLAY_LEASE_QUARANTINED, or the fence is stale — with the entry, both logs and
                       the counters byte-identical on every refusal. Success appends exactly one
                       bounded, payload-free row to GET /replay-resets; no request, result, owner
                       token, lease deadline or retry deadline is returned.""")
    public ApiResponse<AuditEntry> resetReplayQuarantine(
            @PathVariable String id,
            @Valid @RequestBody AuditReplayQuarantineResetRequest request) {
        return ApiResponse.success(replayService.resetQuarantine(id,
                request.expectedExhaustionCount(), request.reason()), "Replay quarantine reset");
    }

    @GetMapping("/replay-resets")
    @Operation(summary = "List operator replay-quarantine resets",
               description = "Returns the newest operator reset rows first, bounded: `limit` (default 50) is "
                   + "clamped to utiltools.audit.max-entries, and the underlying reset log keeps at most "
                   + "utiltools.audit.max-entries rows with oldest-first eviction. Each row is payload-free — "
                   + "status RESET, entryId, operation, previousExhaustionCount, threshold, a bounded operator "
                   + "reason and resetAt only: no stored request, result, owner token, lease deadline or retry "
                   + "deadline. Read-only — no entry is reset, claimed or reaped by reading the log, and a row "
                   + "never removes or rewrites the REAPED tombstone it follows.")
    public ApiResponse<List<ReplayResetRecord>> replayResets(
            @RequestParam(value = "limit", required = false, defaultValue = "50") int limit) {
        return ApiResponse.success(journal.resetLog(limit), "Replay reset rows retrieved successfully");
    }

    @PostMapping("/entries/{id}/replay/backoff/reset")
    @Operation(summary = "Clear a waiting replay backoff deadline",
               description = """
                       Operator-fenced skip of the remaining replay backoff wait. When a replay claim
                       lease expires the journal rolls the claim back to replay state FAILED and
                       publishes a capped exponential deadline on replay.nextRetryAt; claimReplay
                       refuses the entry with 409 REPLAY_CONFLICT until that instant. This route
                       clears only that deadline. The body carries the fence `expectedNextRetryAt` —
                       the replay backoff deadline the operator actually observed on the entry
                       (required, an ISO-8601 instant of at most 64 characters) — plus an optional
                       `reason` (at most 200 characters). Reset, claim, completion, heartbeat renewal,
                       abort, suspend, resume, quarantine reset, reap and eviction serialize under the
                       journal lock, so exactly one transition wins. Success clears only
                       replay.nextRetryAt: the FAILED replay state, replayedAt, replay detail,
                       claimId, the replay-lease exhaustion counter, the quarantine state and
                       snapshot, the REAPED tombstone counts and the entry's state, result,
                       completedAt and replayable flag are all preserved, so a fresh
                       POST /entries/{id}/replay is admitted immediately while a later lease expiry
                       still advances toward utiltools.audit.replay-lease-quarantine-threshold.
                       Answers 400 VALIDATION_ERROR for a missing, blank or malformed
                       expectedNextRetryAt or an oversized reason, 404 NOT_FOUND for an unknown or
                       evicted entry and 409 REPLAY_CONFLICT when the entry was never claimed, is
                       replay-lease quarantined, is not SUCCEEDED, its replay is not FAILED (which
                       includes a live IN_PROGRESS and a SUSPENDED claim), no deadline is pending, the
                       deadline has already elapsed or the fence is stale — with the entry, the
                       counters and every log byte-identical on every refusal. Success appends exactly
                       one bounded, payload-free row to GET /replay-backoffs; no request, result,
                       owner token, claimId or lease deadline is returned.""")
    public ApiResponse<AuditEntry> resetReplayBackoff(
            @PathVariable String id,
            @Valid @RequestBody AuditReplayBackoffResetRequest request) {
        return ApiResponse.success(replayService.resetBackoff(id, request.fence(), request.reason()),
                "Replay backoff cleared");
    }

    @GetMapping("/replay-backoffs")
    @Operation(summary = "List operator replay-backoff clears",
               description = "Returns the newest operator backoff-clear rows first, bounded: `limit` (default 50) "
                   + "is clamped to utiltools.audit.max-entries, and the underlying log keeps at most "
                   + "utiltools.audit.max-entries rows with oldest-first eviction. Each row is payload-free — "
                   + "status BACKOFF_RESET, entryId, operation, previousNextRetryAt, exhaustionCount, "
                   + "threshold, a bounded operator reason and resetAt only: no stored request, result, owner "
                   + "token, claimId or lease deadline. Read-only — no backoff is cleared, no entry is claimed "
                   + "or reaped by reading the log, and a row outlives its entry's eviction until its own cap "
                   + "evicts it.")
    public ApiResponse<List<ReplayBackoffResetRecord>> replayBackoffs(
            @RequestParam(value = "limit", required = false, defaultValue = "50") int limit) {
        return ApiResponse.success(journal.backoffResetLog(limit),
                "Replay backoff reset rows retrieved successfully");
    }

    @GetMapping("/quarantine-status")
    @Operation(summary = "Get replay-lease quarantine status",
               description = """
                       Returns the effective `utiltools.audit.replay-lease-quarantine-threshold` and four
                       counters: how many bounded `REPLAY_LEASE_QUARANTINED` tombstones the journal has
                       recorded, how many times replay claim leases have expired across the journal's
                       entries (the counter that drives quarantine), `protectedCount` (retained records
                       capacity admission may not evict — live or suspended replay claims and
                       `REPLAY_LEASE_QUARANTINED` entries still holding their quarantine snapshot) and
                       `capacityRefusals` (admissions refused because every retained record was
                       protected, so no claim or quarantine snapshot was evicted to make room). Read-only
                       — no reap pass runs and no entry, replay claim or tombstone is created or changed.
                       Counts only: no request, result, replay owner token or lease deadline is
                       returned.""")
    public ApiResponse<QuarantineStatusResponse> quarantineStatus() {
        return ApiResponse.success(journal.quarantineStatus(), "Quarantine status retrieved successfully");
    }
}
