package com.example.utiltools.jobs;

import com.example.utiltools.common.ApiResponse;
import com.example.utiltools.ratelimit.ClientKeyResolver;
import com.example.utiltools.ratelimit.RateLimitProperties;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/v1/utils/jobs")
@Tag(name = "Batch Hash Jobs", description = "Asynchronous, bounded batch hashing with idempotent submission and cooperative job cancellation")
public class BatchJobController {

    private final BatchHashJobService jobService;
    private final RateLimitProperties rateLimitProperties;

    @Autowired
    public BatchJobController(BatchHashJobService jobService, RateLimitProperties rateLimitProperties) {
        this.jobService = jobService;
        this.rateLimitProperties = rateLimitProperties;
    }

    /**
     * Compatibility constructor for callers that inject no rate-limit configuration: the quota key
     * is resolved against {@link RateLimitProperties}'s defaults (client remote address, with an
     * untrusted {@code X-Forwarded-For}), i.e. exactly the identity the rate limiter would use under
     * that configuration. Only {@code BatchHashJobService.submit(request)} without a caller identity
     * falls back to {@link ClientKeyResolver}'s documented {@code unknown} key.
     */
    public BatchJobController(BatchHashJobService jobService) {
        this(jobService, new RateLimitProperties(true, 60, 60000, 30000, 10000, false));
    }

    @PostMapping("/hash")
    @Operation(summary = "Submit a batch hash job",
            description = "Accepts a batch and returns 202 with a job id; an optional idempotencyKey deduplicates "
                    + "submissions. An optional deadlineSeconds (1..3600) bounds the job's total life - queue wait "
                    + "plus execution - and is part of the idempotency identity: the same key with a different "
                    + "deadline answers 409 IDEMPOTENCY_CONFLICT, while the same effective deadline (explicit or "
                    + "taken from the configured server default) still deduplicates to one job. When no deadline "
                    + "applies the response carries no deadlineAt and the pre-existing duplicate-submission "
                    + "behaviour is unchanged. The idempotencyKey is scoped to the resolved caller identity, so the "
                    + "same key submitted by a different client never replays, conflicts with or overwrites "
                    + "another client's job")
    public ResponseEntity<ApiResponse<BatchHashJobResponse>> submit(@Valid @RequestBody BatchHashRequest request,
            HttpServletRequest httpServletRequest) {
        // The per-client admission quota is charged to the identity the rate limiter resolves, so a
        // caller can never be throttled under one identity and quota-charged under another.
        String clientKey = ClientKeyResolver.resolve(httpServletRequest, rateLimitProperties);
        return ResponseEntity.status(HttpStatus.ACCEPTED)
                .body(ApiResponse.success(jobService.submit(request, clientKey), "Batch hash job accepted"));
    }

    @GetMapping
    @Operation(summary = "List recent batch hash jobs",
            description = "Returns a bounded, newest-first list of job snapshots; an optional status filter "
                    + "accepts QUEUED/RUNNING/CANCELLING/COMPLETED/FAILED/CANCELLED, limit defaults to 20 and is clamped "
                    + "to 1..100, an empty registry or a filter that matches nothing answers 200 with an empty "
                    + "data array (never 404), and an unknown status value answers 400 BAD_REQUEST. Each element "
                    + "carries the additive deadlineAt (createdAt + the effective deadline) when a bound applies, "
                    + "and JOB_DEADLINE_EXCEEDED is distinct from EXECUTION_LEASE_EXPIRED")
    public ApiResponse<List<BatchHashJobResponse>> list(
            @RequestParam(required = false) JobStatus status,
            @RequestParam(defaultValue = "20") int limit) {
        return ApiResponse.success(jobService.listJobs(status, limit), "Job list retrieved");
    }

    @GetMapping("/{jobId}")
    @Operation(summary = "Poll batch hash job status",
            description = "Returns the current job snapshot; 404 when the id is unknown or was evicted. "
                    + "A RUNNING job carries an executionLeaseExpiresAt/lastHeartbeatAt lease that its "
                    + "worker renews before hashing each item; a job whose lease lapses is moved to FAILED "
                    + "with error EXECUTION_LEASE_EXPIRED, after which POST /api/v1/utils/jobs/{jobId}/retry "
                    + "starts attempt+1. When utiltools.jobs.max-auto-failovers > 0 the reaper instead redrives "
                    + "such a job automatically as attempt+1 (keeping its checkpoint and deadlineAt) until that "
                    + "budget is spent, and the snapshot's additive autoFailovers reports how many redrives "
                    + "happened. A job submitted with deadlineSeconds (or bound by the configured "
                    + "server default) also reports the additive deadlineAt = createdAt + effective deadline; "
                    + "a job that passes it is moved to FAILED with error JOB_DEADLINE_EXCEEDED even while its "
                    + "lease is live, completedItems reports the durably hashed item count and results stays null, "
                    + "and the same retry starts attempt+1 with a fresh deadline and resumes at the first "
                    + "unprocessed index. A "
                    + "DELETE on a RUNNING job moves it to CANCELLING, which the worker "
                    + "honours at its next checkpoint (completedItems stays 0 and results stay null while the job "
                    + "is CANCELLING); a CANCELLING job whose lease lapses is reaped straight to CANCELLED. "
                    + "Hashing is checkpointed and isolated per item: completedItems reports how many "
                    + "items are durably hashed (0..itemCount) - the checkpoint size, not a contiguous leading "
                    + "prefix, because a per-item hash failure is recorded and the remaining items are still "
                    + "hashed - results stays null until the job is COMPLETED, and a retry skips every index "
                    + "already recorded as succeeded or failed instead of rehashing it")
    public ApiResponse<BatchHashJobResponse> status(@PathVariable String jobId) {
        return ApiResponse.success(jobService.getJob(jobId), "Job status retrieved");
    }

    @GetMapping("/quarantine-status")
    @Operation(summary = "Batch-hash quarantine status",
            description = "Read-only operator aggregate of the batch-hash background workflow: the configured "
                    + "utiltools.jobs.max-auto-failovers budget, whether automatic lease-expiry failover is "
                    + "enabled, how many non-terminal jobs have spent that budget, how many jobs are FAILED with "
                    + "error EXECUTION_LEASE_EXPIRED, how many are QUEUED, and how many rows are retained. An "
                    + "empty registry answers 200 with zero counts (never 404). Pure read: no job row, "
                    + "checkpoint, deadline or lease is touched")
    @io.swagger.v3.oas.annotations.responses.ApiResponses({
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200",
                    description = "Aggregate counts of the auto-failover quarantine; counts only, no job rows")
    })
    public ApiResponse<JobsQuarantineStatusResponse> quarantineStatus() {
        return ApiResponse.success(jobService.quarantineStatus(), "Job quarantine status retrieved");
    }

    @GetMapping("/redrives")
    @Operation(summary = "List accepted operator redrives",
            description = "Read-only operator view of the bounded, in-memory redrive log: accepted "
                    + "POST /api/v1/utils/jobs/{jobId}/redrive records only, newest first, capped by limit "
                    + "(clamped to 1..100, default 20). The log holds the newest "
                    + "100 records - the oldest is dropped first - and dies with the process. Every element is "
                    + "payload-free (jobId, previousAttempt, newAttempt, previousMaxAttempts, newMaxAttempts, "
                    + "redrives, redrivenAt): no item text, secretKey, fingerprint or request body is exposed. An "
                    + "empty log answers 200 with an empty list (never 404). The literal path is matched before "
                    + "GET /{jobId}, so it is never shadowed by a job id lookup")
    @io.swagger.v3.oas.annotations.responses.ApiResponses({
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200",
                    description = "Accepted redrive records, newest first, at most the clamped limit")
    })
    public ApiResponse<List<JobRedriveRecord>> redrives(
            @RequestParam(name = "limit", defaultValue = "20") int limit) {
        return ApiResponse.success(jobService.redriveLog(limit), "Job redrives retrieved");
    }

    @GetMapping("/restarts")
    @Operation(summary = "List accepted operator restarts",
            description = "Read-only operator view of the bounded, in-memory restart log: accepted "
                    + "POST /api/v1/utils/jobs/{jobId}/restart records only, newest first, capped by limit "
                    + "(clamped to 1..100, default 20). The log holds the newest "
                    + "100 records - the oldest is dropped first - and dies with the process. Every element is "
                    + "payload-free (jobId, previousAttempt, newAttempt, previousMaxAttempts, newMaxAttempts, "
                    + "restarts, reason, restartedAt): no item text, secretKey, fingerprint, digest or request "
                    + "body is exposed; reason is only the operator's own validated 1..200-character string. An "
                    + "empty log answers 200 with an empty list (never 404). The literal path is matched before "
                    + "GET /{jobId}, so it is never shadowed by a job id lookup")
    @io.swagger.v3.oas.annotations.responses.ApiResponses({
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200",
                    description = "Accepted restart records, newest first, at most the clamped limit")
    })
    public ApiResponse<List<JobRestartRecord>> restarts(
            @RequestParam(name = "limit", defaultValue = "20") int limit) {
        return ApiResponse.success(jobService.restartLog(limit), "Job restarts retrieved");
    }

    @GetMapping("/force-cancels")
    @Operation(summary = "List winning operator force-cancels",
            description = "Read-only operator view of the bounded, in-memory force-cancel log: winning "
                    + "POST /api/v1/utils/jobs/{jobId}/force-cancel transitions only, newest first, capped by "
                    + "limit (clamped to 1..100, default 20). The log holds the newest 100 records - the oldest "
                    + "is dropped first - and dies with the process. Every element is payload-free (jobId, "
                    + "attempt, previousStatus, status, redrives, autoFailovers, reason, forcedAt): no hashed "
                    + "content, digest list, dedup key, secret or client key is exposed. An empty log answers 200 "
                    + "with an empty list (never 404). The literal path is matched before GET /{jobId}, so it is "
                    + "never shadowed by a job id lookup, and the read mutates no job row, counter or log entry")
    @io.swagger.v3.oas.annotations.responses.ApiResponses({
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200",
                    description = "Winning force-cancel records, newest first, at most the clamped limit")
    })
    public ApiResponse<List<JobForceCancelRecord>> forceCancels(
            @RequestParam(name = "limit", defaultValue = "20") int limit) {
        return ApiResponse.success(jobService.forceCancelLog(limit), "Job force-cancels retrieved");
    }

    @PostMapping("/{jobId}/force-cancel")
    @Operation(summary = "Force-cancel a stuck CANCELLING batch hash job",
            description = "Operator-fenced finalization for a job that DELETE /api/v1/utils/jobs/{jobId} moved "
                    + "RUNNING -> CANCELLING and whose worker is wedged (a stalled hash behind a live, renewed "
                    + "lease): until something terminalizes it, the job keeps its per-client quota charge, its "
                    + "global reserved-capacity unit and its per-client running slot. The body carries "
                    + "expectedAttempt (the attempt the operator observed, 1-based) and a reason of 1..200 "
                    + "printable characters. The route reuses the same single-winner CANCELLING -> CANCELLED "
                    + "writer as the worker checkpoint, the lease reaper and the shutdown drain, so only one of "
                    + "them can ever win: the winner clears the lease, the digests and the checkpoint, records the "
                    + "CANCELLED attempt, closes the pending attempt's BATCH_HASH journal entry once and releases "
                    + "the per-client quota, the reserved capacity unit and the running slot exactly once, and "
                    + "appends one payload-free record to GET /api/v1/utils/jobs/force-cancels. Only a job that is "
                    + "CANCELLING at expectedAttempt is finalized and answers 200 with the CANCELLED snapshot (the "
                    + "job is terminal on return, hence 200 rather than 202); an already CANCELLED job at the same "
                    + "attempt answers 200 idempotently without a second record or a second release. 400 "
                    + "VALIDATION_ERROR for an absent, null or non-positive expectedAttempt or an absent, blank, "
                    + "oversized or control-bearing reason, 404 JOB_NOT_FOUND for an unknown or evicted id, and "
                    + "409 JOB_CANCELLATION_CONFLICT for a stale expectedAttempt (checked first) or a QUEUED, "
                    + "RUNNING, COMPLETED or FAILED job; every refusal leaves the snapshot, the counters, the "
                    + "audit journal and the log byte-identical")
    @io.swagger.v3.oas.annotations.responses.ApiResponses({
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200",
                    description = "CANCELLED with the finalized job snapshot; the transition released the "
                            + "quota, the reserved capacity unit and the running slot exactly once and appended "
                            + "one force-cancel record (an already CANCELLED job at the same attempt answers 200 "
                            + "with no record and no release)"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400",
                    description = "VALIDATION_ERROR - expectedAttempt is missing, null or below 1, or reason is "
                            + "missing, blank, longer than 200 characters or contains a control character"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404",
                    description = "JOB_NOT_FOUND - unknown or already evicted job id"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "409",
                    description = "JOB_CANCELLATION_CONFLICT - stale expectedAttempt or a QUEUED, RUNNING, "
                            + "COMPLETED or FAILED job; nothing is mutated and nothing is logged")
    })
    public ResponseEntity<ApiResponse<BatchHashJobResponse>> forceCancel(@PathVariable String jobId,
            @Valid @RequestBody JobForceCancelRequest request) {
        // 200, not 202: the job is terminal on return - the shared writer has already written CANCELLED.
        return ResponseEntity.ok(ApiResponse.success(
                jobService.forceCancel(jobId, request.expectedAttempt(), request.reason()),
                "Job force-cancelled"));
    }

    @PostMapping("/{jobId}/pause")
    @Operation(summary = "Pause a batch hash job",
            description = "Operator-fenced pause of one job: it preserves the checkpoint prefix and the per-item "
                    + "success/failure indices, clears the execution lease and heartbeat, releases the global "
                    + "reserved-capacity unit and the per-client running slot exactly once and keeps the per-client "
                    + "quota charge. A QUEUED job answers 202 with status PAUSED immediately: its lane entry is "
                    + "withdrawn and its capacity released. A RUNNING job answers 202 with status PAUSING and its "
                    + "worker stops at the next item boundary before hashing another item, then moves "
                    + "PAUSING -> PAUSED; completion, failure, deadline expiry, cancellation and the drain may each "
                    + "still win from PAUSING. The body carries expectedAttempt (the attempt the operator observed, "
                    + "1-based) and a reason of 1..200 printable characters; the reason is validated and never "
                    + "stored, journalled or echoed. 400 VALIDATION_ERROR for an absent, null or non-positive "
                    + "expectedAttempt or an absent, blank, oversized or control-bearing reason, 404 JOB_NOT_FOUND "
                    + "for an unknown or evicted id, and 409 JOB_PAUSE_CONFLICT for a stale expectedAttempt "
                    + "(checked first) or a job that is neither QUEUED nor RUNNING; every refusal leaves the "
                    + "snapshot, the checkpoint, the quota counters and the audit journal unchanged")
    @io.swagger.v3.oas.annotations.responses.ApiResponses({
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "202",
                    description = "PAUSING (RUNNING job, worker stops at the next item boundary) or PAUSED "
                            + "(QUEUED job, paused immediately) with the current job snapshot"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400",
                    description = "VALIDATION_ERROR - expectedAttempt is missing, null or below 1, or reason is "
                            + "missing, blank, longer than 200 characters or contains a control character"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404",
                    description = "JOB_NOT_FOUND - unknown or already evicted job id"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "409",
                    description = "JOB_PAUSE_CONFLICT - stale expectedAttempt or a job that is neither QUEUED "
                            + "nor RUNNING; nothing is mutated")
    })
    public ResponseEntity<ApiResponse<BatchHashJobResponse>> pause(@PathVariable String jobId,
            @Valid @RequestBody JobPauseRequest request) {
        // 202, not 200: pause is not terminal, and a RUNNING job is only PAUSING until its worker reaches
        // the item boundary.
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(ApiResponse.success(
                jobService.pause(jobId, request.expectedAttempt(), request.reason()),
                "Job pause accepted"));
    }

    @PostMapping("/{jobId}/resume")
    @Operation(summary = "Resume a paused batch hash job",
            description = "Operator-fenced resume of a PAUSED job: under the registry lock the existing global "
                    + "and per-client admission gates are re-checked and one global reserved-capacity unit is "
                    + "reserved, then the same attempt (attempt number unchanged) is re-enqueued into the same "
                    + "client lane as QUEUED and deadlineAt is shifted by the paused duration. The body carries "
                    + "expectedAttempt (1-based) and a reason of 1..200 printable characters; the reason is "
                    + "validated and never stored, journalled or echoed. 400 VALIDATION_ERROR on the same terms as "
                    + "pause, 404 JOB_NOT_FOUND for an unknown or evicted id, 409 JOB_PAUSE_CONFLICT for a stale "
                    + "expectedAttempt (checked first) or a job that is not PAUSED, 409 JOB_ADMISSION_SUSPENDED "
                    + "when the global or the relevant per-client admission gate is closed, and 429 QUEUE_FULL "
                    + "when the reserved-capacity bound or the lane refuses the admission; every refusal leaves "
                    + "the job PAUSED with identical snapshot, pausedAt, deadlineAt, checkpoint, quota and no "
                    + "leaked lane entry or capacity reservation")
    @io.swagger.v3.oas.annotations.responses.ApiResponses({
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "202",
                    description = "QUEUED at the same attempt in the same client lane, with deadlineAt shifted "
                            + "by the paused duration and pausedAt cleared"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400",
                    description = "VALIDATION_ERROR - expectedAttempt is missing, null or below 1, or reason is "
                            + "missing, blank, longer than 200 characters or contains a control character"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404",
                    description = "JOB_NOT_FOUND - unknown or already evicted job id"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "409",
                    description = "JOB_PAUSE_CONFLICT - stale expectedAttempt or a job that is not PAUSED; "
                            + "JOB_ADMISSION_SUSPENDED - the global or per-client admission gate is closed"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "429",
                    description = "QUEUE_FULL - the reserved-capacity bound or the client lane refused the "
                            + "admission; the job stays PAUSED")
    })
    public ResponseEntity<ApiResponse<BatchHashJobResponse>> resume(@PathVariable String jobId,
            @Valid @RequestBody JobResumeRequest request) {
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(ApiResponse.success(
                jobService.resume(jobId, request.expectedAttempt(), request.reason()),
                "Job resume accepted"));
    }

    @DeleteMapping("/{jobId}")
    @Operation(summary = "Cancel a batch hash job",
            description = "Cancellation is cooperative. A QUEUED job is withdrawn immediately (QUEUED -> CANCELLED); "
                    + "a RUNNING job is moved to CANCELLING and answers 200 with status CANCELLING, its worker stops "
                    + "at the next checkpoint and terminalizes CANCELLED (the lease reaper or the shutdown drain does "
                    + "it if the worker never returns). A repeated DELETE on a CANCELLING or CANCELLED job is "
                    + "idempotent and returns the current snapshot, a CANCELLING job that also passes its "
                    + "deadline still ends CANCELLED (a withdrawal beats a deadline), a COMPLETED/FAILED job returns "
                    + "409 JOB_CANCELLATION_CONFLICT, and an unknown or evicted id returns 404 JOB_NOT_FOUND. A "
                    + "CANCELLING job never auto-failovers even when utiltools.jobs.max-auto-failovers > 0")
    public ApiResponse<BatchHashJobResponse> cancel(@PathVariable String jobId) {
        return ApiResponse.success(jobService.cancel(jobId), "Job cancelled");
    }

    @PostMapping("/{jobId}/retry")
    @Operation(summary = "Retry a failed batch hash job",
            description = "Only FAILED -> QUEUED is allowed; returns 202 with the requeued snapshot, "
                    + "409 JOB_RETRY_CONFLICT for a QUEUED/RUNNING/COMPLETED/CANCELLED job or an exhausted "
                    + "attempt budget, 404 JOB_NOT_FOUND for an unknown or evicted id, and 429 QUEUE_FULL "
                    + "when the retry is rejected by a saturated queue. Manual retry stays the recovery path for "
                    + "any FAILED job and is never needed for an attempt that was redriven automatically by "
                    + "utiltools.jobs.max-auto-failovers (it neither increments nor resets autoFailovers)")
    public ResponseEntity<ApiResponse<BatchHashJobResponse>> retry(@PathVariable String jobId) {
        return ResponseEntity.status(HttpStatus.ACCEPTED)
                .body(ApiResponse.success(jobService.retry(jobId), "Job retried"));
    }

    @PostMapping("/{jobId}/retry-failed")
    @Operation(summary = "Rehash the failed items of a failed batch hash job",
            description = "Recovery for a FAILED job with error BATCH_ITEM_HASH_FAILED, whose failed indices both "
                    + "the worker and POST /api/v1/utils/jobs/{jobId}/retry deliberately skip. The body carries "
                    + "expectedAttempt (the generation the operator observed, 1-based): on acceptance only the "
                    + "failed-item evidence is cleared, the succeeded checkpoint prefix is preserved, attempt is "
                    + "advanced by one and the job is requeued as QUEUED into the same client lane. Returns 202 with "
                    + "the requeued snapshot, 400 VALIDATION_ERROR for a missing or non-positive expectedAttempt, 404 "
                    + "JOB_NOT_FOUND for an unknown or evicted id, 409 JOB_RETRY_CONFLICT for a stale "
                    + "expectedAttempt, a non-FAILED job, a FAILED job without failed items, a FAILED job with any "
                    + "other error code, or an exhausted attempt budget (the whole snapshot is left byte-identical), "
                    + "and 429 QUEUE_FULL or JOB_QUOTA_EXCEEDED when the requeue is refused by a saturated queue or "
                    + "the client's active-job ceiling (the FAILED snapshot is restored exactly and no attempt is "
                    + "consumed). The old FAILED attempt history row is preserved unchanged")
    @io.swagger.v3.oas.annotations.responses.ApiResponses({
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "202",
                    description = "Requeued as QUEUED with attempt+1; failedItems and itemErrors cleared, "
                            + "checkpoint preserved"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400",
                    description = "VALIDATION_ERROR - expectedAttempt is missing, null or below 1"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404",
                    description = "JOB_NOT_FOUND - unknown or already evicted job id"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "409",
                    description = "JOB_RETRY_CONFLICT - stale expectedAttempt, non-FAILED job, no failed items, "
                            + "another error code or an exhausted attempt budget; nothing is mutated"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "429",
                    description = "QUEUE_FULL or JOB_QUOTA_EXCEEDED - the rehash is refused and the FAILED "
                            + "snapshot is restored exactly, with no attempt consumed")
    })
    public ResponseEntity<ApiResponse<BatchHashJobResponse>> retryFailedItems(@PathVariable String jobId,
            @Valid @RequestBody JobRetryFailedItemsRequest request) {
        return ResponseEntity.status(HttpStatus.ACCEPTED)
                .body(ApiResponse.success(
                        jobService.retryFailedItems(jobId, request.expectedAttempt()), "Job failed items requeued"));
    }

    @PostMapping("/{jobId}/redrive")
    @Operation(summary = "Redrive an exhausted failed batch hash job",
            description = "Operator-fenced recovery for the one state POST /{jobId}/retry and "
                    + "POST /{jobId}/retry-failed both refuse: a FAILED job whose attempt budget is spent "
                    + "(attempt >= maxAttempts) and whose utiltools.jobs.max-redrives budget is not. The body "
                    + "carries expectedAttempt (the exhausted generation the operator observed, 1-based): on "
                    + "acceptance maxAttempts is extended to attempt+1, attempt and redrives are incremented, the "
                    + "checkpoint of already-hashed items is preserved, failedItems/itemErrors/results/error/lease/"
                    + "deadline are cleared, a fresh deadline window starts at the redrive instant and the job is "
                    + "requeued as QUEUED into the same client lane. Returns 202 with the requeued snapshot, 400 "
                    + "VALIDATION_ERROR for a missing or non-positive expectedAttempt, 404 JOB_NOT_FOUND for an "
                    + "unknown or evicted id, 409 JOB_RETRY_CONFLICT for a stale expectedAttempt, a non-FAILED job, "
                    + "an unspent attempt budget or a spent redrive budget (the whole snapshot is left "
                    + "byte-identical and nothing is logged), and 429 QUEUE_FULL or JOB_QUOTA_EXCEEDED when "
                    + "admission refuses the requeue (the FAILED snapshot is restored exactly and neither an "
                    + "attempt nor a redrive is consumed). utiltools.jobs.max-redrives=0 disables the route "
                    + "(always 409). Each accepted redrive appends one payload-free record to "
                    + "GET /api/v1/utils/jobs/redrives")
    @io.swagger.v3.oas.annotations.responses.ApiResponses({
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "202",
                    description = "Requeued as QUEUED with attempt+1, maxAttempts+1 and redrives+1; checkpoint "
                            + "preserved, error and failed-item evidence cleared"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400",
                    description = "VALIDATION_ERROR - expectedAttempt is missing, null or below 1"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404",
                    description = "JOB_NOT_FOUND - unknown or already evicted job id"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "409",
                    description = "JOB_RETRY_CONFLICT - stale expectedAttempt, non-FAILED job, unspent attempt "
                            + "budget or spent redrive budget; nothing is mutated"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "429",
                    description = "QUEUE_FULL or JOB_QUOTA_EXCEEDED - the redrive is refused and the FAILED "
                            + "snapshot is restored exactly, with no attempt and no redrive consumed")
    })
    public ResponseEntity<ApiResponse<BatchHashJobResponse>> redrive(@PathVariable String jobId,
            @Valid @RequestBody JobRedriveRequest request) {
        return ResponseEntity.status(HttpStatus.ACCEPTED)
                .body(ApiResponse.success(
                        jobService.redrive(jobId, request.expectedAttempt()), "Job redriven"));
    }

    @PostMapping("/{jobId}/heartbeat")
    @Operation(summary = "Renew a running job's execution lease",
            description = "Extends executionLeaseExpiresAt by utiltools.jobs.execution-lease-seconds and stamps "
                    + "lastHeartbeatAt; 404 JOB_NOT_FOUND for an unknown or evicted id, 409 JOB_RETRY_CONFLICT "
                    + "unless the job is RUNNING, 400 BAD_REQUEST once the lease has already expired (the reaper "
                    + "then fails the attempt and POST /api/v1/utils/jobs/{jobId}/retry starts attempt+1)")
    public ApiResponse<BatchHashJobResponse> heartbeat(@PathVariable String jobId) {
        return ApiResponse.success(jobService.heartbeat(jobId), "Execution lease renewed");
    }

    @PostMapping("/{jobId}/restart")
    @Operation(summary = "Restart a cancelled batch hash job",
            description = "Operator-fenced recovery for the one state no other jobs route can move: "
                    + "CANCELLED, which retry, retry-failed, redrive, pause, resume and heartbeat all refuse. "
                    + "This is the single legal CANCELLED -> QUEUED edge. The body carries expectedAttempt (the "
                    + "cancelled generation the operator observed, 1-based) and reason (1..200 printable "
                    + "characters). On acceptance the job keeps its jobId, idempotency-key mapping, stored "
                    + "request, createdAt and prior attempt-history rows; attempt becomes expectedAttempt+1 as "
                    + "the new generation fence, maxAttempts extends only when the new attempt would otherwise "
                    + "exceed it, the per-job restart counter increments, terminal and progress fields "
                    + "(startedAt, completedAt, error, results, checkpoint, failedItems, itemErrors, lease "
                    + "fields, pausedAt) are cleared, a fresh deadline window starts at the restart instant and "
                    + "the job re-enters the ordinary admission, quota and fair-lane paths. Returns 202 with the "
                    + "requeued snapshot, 400 VALIDATION_ERROR for a missing or non-positive expectedAttempt or a "
                    + "missing, blank, over-long or control-bearing reason (validation runs before any lookup), "
                    + "404 JOB_NOT_FOUND for an unknown or evicted id, 409 JOB_RESTART_CONFLICT for a "
                    + "non-CANCELLED job, a stale expectedAttempt or a spent utiltools.jobs.max-restarts budget "
                    + "(the whole snapshot is left byte-identical, nothing is logged and no budget is "
                    + "consumed), 409 JOB_ADMISSION_SUSPENDED when a global or per-client admission gate is "
                    + "closed (nothing is mutated), and 429 QUEUE_FULL or JOB_QUOTA_EXCEEDED when quota or the "
                    + "lane refuses the requeue (the exact CANCELLED snapshot is restored and every reservation "
                    + "is released exactly once). utiltools.jobs.max-restarts=0 disables the route (always "
                    + "409). Each accepted restart appends one payload-free record to "
                    + "GET /api/v1/utils/jobs/restarts")
    @io.swagger.v3.oas.annotations.responses.ApiResponses({
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "202",
                    description = "Requeued as QUEUED with attempt+1 and restarts+1; jobId, idempotency "
                            + "mapping, stored request and attempt history preserved, terminal and progress "
                            + "fields cleared"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400",
                    description = "VALIDATION_ERROR - expectedAttempt is missing, null or below 1, or reason is "
                            + "missing, blank, over 200 characters or carries a control character"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404",
                    description = "JOB_NOT_FOUND - unknown or already evicted job id"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "409",
                    description = "JOB_RESTART_CONFLICT - non-CANCELLED job, stale expectedAttempt or spent "
                            + "max-restarts budget (nothing is mutated); JOB_ADMISSION_SUSPENDED - a global or "
                            + "per-client admission gate is closed (nothing is mutated)"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "429",
                    description = "QUEUE_FULL or JOB_QUOTA_EXCEEDED - the restart is refused and the CANCELLED "
                            + "snapshot is restored exactly, with no attempt and no restart consumed")
    })
    public ResponseEntity<ApiResponse<BatchHashJobResponse>> restart(@PathVariable String jobId,
            @Valid @RequestBody JobRestartRequest request) {
        return ResponseEntity.status(HttpStatus.ACCEPTED)
                .body(ApiResponse.success(
                        jobService.restart(jobId, request.expectedAttempt(), request.reason()),
                        "Job restarted"));
    }
}
