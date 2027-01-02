package com.example.utiltools.contact;

import com.example.utiltools.common.ApiResponse;
import com.example.utiltools.ratelimit.ClientKeyResolver;
import com.example.utiltools.ratelimit.RateLimitProperties;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import jakarta.validation.Valid;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;

/**
 * HTTP intake for the contact form's network seam (REQ-01): six thin routes over
 * {@link ContactSubmissionService}, each wrapped in the standard {@link ApiResponse} envelope with
 * the jobs-style {@code @Operation} + explicit error {@code @ApiResponses} metadata.
 *
 * <p>Every error body is an envelope of {@code ApiResponse.error}, and the error-code constants
 * are the same single-quoted literals the browser form state machine ({@code src/main/resources/
 * static/script.js}) already declares.
 */
@Validated
@RestController
@RequestMapping("/api/v1/utils/contact/submissions")
@Tag(name = "Contact", description = "Server-side intake for the contact form (idempotent, fenced, journaled)")
public class ContactController {

    private final ContactSubmissionService service;
    private final RateLimitProperties rateLimitProperties;

    @Autowired
    public ContactController(ContactSubmissionService service, RateLimitProperties rateLimitProperties) {
        this.service = service;
        this.rateLimitProperties = rateLimitProperties;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.ACCEPTED)
    @Operation(
            summary = "Accept a new contact submission",
            description = "Reserves a slot in the bounded dispatch pool and queues a first attempt. "
                    + "The same idempotency key with the same normalized payload replays the "
                    + "existing snapshot; with a different payload it is 409 "
                    + "CONTACT_IDEMPOTENCY_CONFLICT; a saturated pool is 429 CONTACT_QUEUE_FULL. "
                    + "An optional deadlineSeconds (1..3600) bounds the submission's total lifetime "
                    + "from admission; the snapshot echoes the frozen deadlineAt, omitted when "
                    + "utiltools.contact.default-deadline-seconds=0 and the request sends none. A "
                    + "row that outlives its bound is failed with CONTACT_DEADLINE_EXCEEDED. The "
                    + "idempotency key is scoped to the resolved caller identity: the same key with "
                    + "the same payload from the same caller replays, the same key from a different "
                    + "caller is independent, and CONTACT_IDEMPOTENCY_CONFLICT only ever refers to "
                    + "the caller's own key.",
            responses = {
                    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400",
                            description = "Malformed or oversize payload (VALIDATION_ERROR)",
                            content = @Content(schema = @Schema(implementation = ApiResponse.class))),
                    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "409",
                            description = "CONTACT_IDEMPOTENCY_CONFLICT: the caller's own key reused "
                                    + "with a different payload (keys are scoped to the resolved caller "
                                    + "identity, so another caller's key never conflicts)",
                            content = @Content(schema = @Schema(implementation = ApiResponse.class))),
                    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "429",
                            description = "CONTACT_QUEUE_FULL: no dispatch slot was reservable",
                            content = @Content(schema = @Schema(implementation = ApiResponse.class))),
                    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "429",
                            description = "CONTACT_QUOTA_EXCEEDED: the caller already holds "
                                    + "utiltools.contact.max-active-submissions-per-client "
                                    + "non-terminal submissions",
                            content = @Content(schema = @Schema(implementation = ApiResponse.class))),
                    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "429",
                            description = "CONTACT_PENDING_LIMIT_EXCEEDED: the caller already holds "
                                    + "utiltools.contact.max-pending-submissions-per-client "
                                    + "submissions with a pending dispatch slot",
                            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
            })
    public ResponseEntity<ApiResponse<ContactSubmissionResponse>> submit(
            @Valid @RequestBody ContactSubmissionRequest request,
            HttpServletRequest httpServletRequest) {
        String clientKey = ClientKeyResolver.resolve(httpServletRequest, rateLimitProperties);
        return ResponseEntity.status(HttpStatus.ACCEPTED)
                .body(ApiResponse.success(service.submit(request, clientKey)));
    }

    @GetMapping
    @Operation(
            summary = "List contact submissions newest first",
            responses = @io.swagger.v3.oas.annotations.responses.ApiResponse(
                    responseCode = "200", description = "Page of submission snapshots"))
    public ResponseEntity<ApiResponse<List<ContactSubmissionResponse>>> list(
            @RequestParam(value = "limit", required = false) Integer limit) {
        return ResponseEntity.ok(ApiResponse.success(service.list(limit)));
    }

    @GetMapping("/purges")
    @Operation(
            summary = "List purge tombstones newest first",
            description = "Read-only, payload-free projection of the bounded purge tombstone log "
                    + "(utiltools.contact.purge-tombstone-capacity, newest first) with an optional "
                    + "limit clamped to 1..100. Each row carries only the purged submission id, the "
                    + "fenced attempt, the prior status, the redrive count and purgedAt: no name, "
                    + "email, message or fingerprint is retained by a purge. Repeated polling "
                    + "mutates nothing and appends no tombstone.",
            responses = {
                    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200",
                            description = "Tombstones newest first with the effective limit and "
                                    + "configured capacity",
                            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
            })
    public ResponseEntity<ApiResponse<ContactPurgeLogResponse>> purges(
            @RequestParam(value = "limit", required = false) Integer limit) {
        return ResponseEntity.ok(ApiResponse.success(service.purgeLog(limit)));
    }

    @GetMapping("/aborts")
    @Operation(
            summary = "List operator-abort records newest first",
            description = "Read-only, payload-free projection of the bounded in-memory abort log "
                    + "(capacity 100 records, newest first, oldest evicted) with an optional limit "
                    + "clamped to 1..100 (default 20). Each row carries only submissionId, attempt, "
                    + "previousStatus, status, redrives, reason and abortedAt: no name, email, "
                    + "message, message length, idempotency key or client key is retained. Repeated "
                    + "polling mutates nothing and appends no record, and the literal aborts segment "
                    + "resolves ahead of GET /{id}.",
            responses = {
                    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200",
                            description = "Abort records newest first with the effective limit and "
                                    + "the fixed capacity",
                            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
            })
    public ResponseEntity<ApiResponse<ContactAbortLogResponse>> abortLog(
            @RequestParam(value = "limit", required = false) Integer limit) {
        return ResponseEntity.ok(ApiResponse.success(service.abortLog(limit)));
    }

    @GetMapping("/deadline-extensions")
    @Operation(
            summary = "List operator deadline-extension records newest first",
            description = "Read-only, payload-free projection of the bounded in-memory "
                    + "deadline-extension log (capacity 100 records, newest first, oldest evicted) "
                    + "with an optional limit clamped to 1..100 (default 20). Each row carries "
                    + "only submissionId, previousAttempt, attempt, previousDeadlineAt, "
                    + "newDeadlineAt, deadlineExtensions, reason and extendedAt: no name, email, "
                    + "message, message length, idempotency key or client key is retained. "
                    + "Repeated polling mutates nothing and appends no record, and the literal "
                    + "deadline-extensions segment resolves ahead of GET /{id}.",
            responses = {
                    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200",
                            description = "Extension records newest first with the effective limit "
                                    + "and the fixed capacity",
                            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
            })
    public ResponseEntity<ApiResponse<ContactDeadlineExtensionLogResponse>> deadlineExtensions(
            @RequestParam(value = "limit", required = false) Integer limit) {
        return ResponseEntity.ok(ApiResponse.success(service.deadlineExtensionLog(limit)));
    }

    @GetMapping("/delivery-quarantine")
    @Operation(
            summary = "Per-client delivery quarantine status",
            description = "Read-only operator projection of the per-client delivery quarantine: the "
                    + "effective utiltools.contact.delivery-quarantine-threshold (0 = disabled), the "
                    + "effective utiltools.contact.delivery-quarantine-cooldown-ms and the bound "
                    + "utiltools.contact.delivery-quarantine-max-tracked-clients, plus bounded aggregate "
                    + "counts (trackedCount, openCount, halfOpenCount, probeInFlightCount, "
                    + "capacityRefusalCount) and the entries. Each entry is keyed only by the opaque "
                    + "quarantineId it carries (state, consecutiveFailures, openedAt, nextProbeAt, "
                    + "halfOpen, probeInFlight, operatorResetCount), oldest first and bounded by "
                    + "maxTrackedClients. Neither the client key nor any submission payload is "
                    + "returned. An empty registry answers 200 with zero counts (never 404). Pure read: "
                    + "no row, quarantine entry, counter or journal entry is created or mutated.",
            responses = {
                    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200",
                            description = "Effective configuration, bounded aggregates and entries",
                            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
            })
    public ResponseEntity<ApiResponse<ContactDeliveryQuarantineStatusResponse>> deliveryQuarantineStatus() {
        return ResponseEntity.ok(ApiResponse.success(service.deliveryQuarantineStatus()));
    }

    @PostMapping("/delivery-quarantine/reset")
    @Operation(
            summary = "Reset one client's delivery quarantine",
            description = "Operator exit from an open per-client delivery quarantine: the named opaque "
                    + "quarantineId is closed, its consecutiveFailures reset to zero and its "
                    + "operatorResetCount incremented. The body is a quarantineId (1..64 printable "
                    + "characters) and a reason (1..200 printable non-control characters); a malformed "
                    + "body is 400 VALIDATION_ERROR before any lookup, so the route is no existence "
                    + "oracle. An unknown, evicted or disabled-feature id is 404 "
                    + "CONTACT_DELIVERY_QUARANTINE_NOT_FOUND; a HALF_OPEN entry owned by an in-flight "
                    + "probe is 409 CONTACT_DELIVERY_QUARANTINE_CONFLICT with details.kind "
                    + "PROBE_IN_FLIGHT and a CLOSED entry is the same 409 with NOT_QUARANTINED, both "
                    + "leaving the entry byte-identical. Success answers 200 with the closed entry "
                    + "only (opaque quarantineId, no client key, no submission payload).",
            responses = {
                    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200",
                            description = "The quarantine entry after the reset",
                            content = @Content(schema = @Schema(implementation = ApiResponse.class))),
                    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404",
                            description = "CONTACT_DELIVERY_QUARANTINE_NOT_FOUND",
                            content = @Content(schema = @Schema(implementation = ApiResponse.class))),
                    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "409",
                            description = "CONTACT_DELIVERY_QUARANTINE_CONFLICT: details.kind is "
                                    + "PROBE_IN_FLIGHT or NOT_QUARANTINED",
                            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
            })
    public ResponseEntity<ApiResponse<ContactDeliveryQuarantineEntryResponse>> resetDeliveryQuarantine(
            @Valid @RequestBody ContactDeliveryQuarantineResetRequest request) {
        return ResponseEntity.ok(ApiResponse.success(
                service.resetDeliveryQuarantine(request.quarantineId(), request.reason())));
    }

    @GetMapping("/{id}")
    @Operation(
            summary = "Get one contact submission by id",
            responses = {
                    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404",
                            description = "CONTACT_SUBMISSION_NOT_FOUND",
                            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
            })
    public ResponseEntity<ApiResponse<ContactSubmissionResponse>> get(
            @PathVariable("id") String id) {
        return ResponseEntity.ok(ApiResponse.success(service.get(id)));
    }

    @PostMapping("/{id}/deadline/extend")
    @Operation(
            summary = "Extend the total-life deadline of a deadline-failed submission",
            description = "The only exit from a submission failed with CONTACT_DEADLINE_EXCEEDED: "
                    + "atomically moves deadlineAt to now + extensionSeconds (1..3600), extends "
                    + "maxAttempts to attempt + 1, re-queues the row as attempt + 1 and re-admits "
                    + "it through the existing dispatch gates, quota, execution lease and "
                    + "CONTACT_SUBMIT journal entry. Legal only while FAILED with "
                    + "CONTACT_DEADLINE_EXCEEDED, at the row's current attempt generation, once "
                    + "deadlineAt has passed, and while the per-submission budget "
                    + "utiltools.contact.max-deadline-extensions (default 1, 0 disables the route) "
                    + "has room left. Exactly one payload-free record with the validated 1..200 "
                    + "character reason is appended to the deadline-extension log on a win; a "
                    + "closed dispatch gate is 409 CONTACT_DISPATCH_SUSPENDED with no journal "
                    + "entry, and a saturated admission is 429 CONTACT_QUEUE_FULL with the exact "
                    + "prior FAILED snapshot restored.",
            responses = {
                    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200",
                            description = "Extended: the re-admitted DISPATCHING snapshot at "
                                    + "attempt + 1 with the fresh future deadlineAt",
                            content = @Content(schema = @Schema(implementation = ApiResponse.class))),
                    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400",
                            description = "Invalid attempt, extensionSeconds or reason "
                                    + "(VALIDATION_ERROR)",
                            content = @Content(schema = @Schema(implementation = ApiResponse.class))),
                    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404",
                            description = "CONTACT_SUBMISSION_NOT_FOUND",
                            content = @Content(schema = @Schema(implementation = ApiResponse.class))),
                    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "409",
                            description = "CONTACT_TRANSITION_CONFLICT: not a deadline-failed "
                                    + "FAILED row, stale attempt generation, the deadline is still "
                                    + "live, or the extension budget is exhausted",
                            content = @Content(schema = @Schema(implementation = ApiResponse.class))),
                    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "409",
                            description = "CONTACT_DISPATCH_SUSPENDED: the process-wide or "
                                    + "per-client dispatch gate is closed",
                            content = @Content(schema = @Schema(implementation = ApiResponse.class))),
                    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "429",
                            description = "CONTACT_QUEUE_FULL or CONTACT_QUOTA_EXCEEDED: no "
                                    + "admission slot was reservable, or the caller is at "
                                    + "utiltools.contact.max-pending-submissions-per-client "
                                    + "(CONTACT_PENDING_LIMIT_EXCEEDED); the FAILED row is unchanged",
                            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
            })
    public ResponseEntity<ApiResponse<ContactSubmissionResponse>> extendDeadline(
            @PathVariable("id") String id,
            @Valid @RequestBody ContactDeadlineExtendRequest request) {
        return ResponseEntity.ok(ApiResponse.success(service.extendDeadline(id,
                request.attempt(), request.extensionSeconds(), request.reason())));
    }

    @PostMapping("/{id}/retry")
    @Operation(
            summary = "Re-queue a FAILED submission as attempt+1",
            responses = {
                    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404",
                            description = "CONTACT_SUBMISSION_NOT_FOUND",
                            content = @Content(schema = @Schema(implementation = ApiResponse.class))),
                    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "409",
                            description = "CONTACT_TRANSITION_CONFLICT: the current status or "
                                    + "attempt budget does not allow a retry",
                            content = @Content(schema = @Schema(implementation = ApiResponse.class))),
                    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "429",
                            description = "CONTACT_QUEUE_FULL or CONTACT_PENDING_LIMIT_EXCEEDED: "
                                    + "retry cannot reserve a dispatch slot",
                            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
            })
    public ResponseEntity<ApiResponse<ContactSubmissionResponse>> retry(
            @PathVariable("id") String id) {
        return ResponseEntity.ok(ApiResponse.success(service.retry(id)));
    }

    @PostMapping("/{id}/redrive")
    @Operation(
            summary = "Redrive a DEAD_LETTERED submission as attempt+1",
            description = "The only way out of the quarantine: legal only from DEAD_LETTERED and "
                    + "only while the per-submission redrive budget "
                    + "(utiltools.contact.max-redrives) is not spent. Atomically extends "
                    + "maxAttempts to attempt+1, re-queues the row as attempt+1/DISPATCHING with a "
                    + "fresh execution lease, and opens a new CONTACT_SUBMIT journal entry; a "
                    + "rejected admission restores the exact prior DEAD_LETTERED snapshot.",
            responses = {
                    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200",
                            description = "Redriven: the requeued DISPATCHING snapshot",
                            content = @Content(schema = @Schema(implementation = ApiResponse.class))),
                    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404",
                            description = "CONTACT_SUBMISSION_NOT_FOUND",
                            content = @Content(schema = @Schema(implementation = ApiResponse.class))),
                    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "409",
                            description = "CONTACT_TRANSITION_CONFLICT: not DEAD_LETTERED, or the "
                                    + "redrive budget is exhausted",
                            content = @Content(schema = @Schema(implementation = ApiResponse.class))),
                    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "429",
                            description = "CONTACT_QUEUE_FULL or CONTACT_PENDING_LIMIT_EXCEEDED: "
                                    + "redrive cannot reserve a dispatch slot; the DEAD_LETTERED "
                                    + "row is unchanged",
                            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
            })
    public ResponseEntity<ApiResponse<ContactSubmissionResponse>> redrive(
            @PathVariable("id") String id) {
        return ResponseEntity.ok(ApiResponse.success(service.redrive(id)));
    }

    @PostMapping("/{id}/purge")
    @Operation(
            summary = "Purge a DEAD_LETTERED submission (operator-only removal)",
            description = "Generation-fenced operator exit that removes exactly one quarantined row: "
                    + "legal only while the submission is DEAD_LETTERED and only for the attempt "
                    + "generation carried in the body. The row and its payload leave the registry, "
                    + "its idempotency key is released (the same key may be submitted again) and "
                    + "exactly one payload-free tombstone is appended to the bounded purge log. "
                    + "Unlike /redrive, which spends the redrive budget, a purge ends the "
                    + "submission. Any live status (QUEUED / DISPATCHING), a retryable FAILED row, "
                    + "a terminal DELIVERED / CANCELLED row or a stale generation is 409 "
                    + "CONTACT_TRANSITION_CONFLICT and leaves the row, its idempotency mapping and "
                    + "the tombstone log unchanged; a second purge of the same id is 404 and writes "
                    + "no second tombstone.",
            responses = {
                    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200",
                            description = "Purged: the tombstone written for the fenced generation",
                            content = @Content(schema = @Schema(implementation = ApiResponse.class))),
                    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400",
                            description = "Missing or non-positive attempt generation "
                                    + "(VALIDATION_ERROR)",
                            content = @Content(schema = @Schema(implementation = ApiResponse.class))),
                    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404",
                            description = "CONTACT_SUBMISSION_NOT_FOUND",
                            content = @Content(schema = @Schema(implementation = ApiResponse.class))),
                    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "409",
                            description = "CONTACT_TRANSITION_CONFLICT: not DEAD_LETTERED, or the "
                                    + "attempt generation is stale",
                            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
            })
    public ResponseEntity<ApiResponse<ContactPurgeRecord>> purge(
            @PathVariable("id") String id,
            @Valid @RequestBody ContactPurgeRequest request) {
        return ResponseEntity.ok(ApiResponse.success(service.purge(id, request.attempt())));
    }

    @PostMapping("/{id}/abort")
    @Operation(
            summary = "Abort an in-flight dispatch attempt into quarantine (operator-only)",
            description = "Generation-fenced post-dispatch operator escape that complements DELETE: "
                    + "DELETE still owns pre-dispatch cancellation of QUEUED rows and of DISPATCHING "
                    + "rows whose worker has not entered the dispatcher, while this route moves "
                    + "exactly one in-flight DISPATCHING attempt matching the body's attempt to "
                    + "DEAD_LETTERED with the bounded error CONTACT_OPERATOR_ABORTED. The winning "
                    + "abort clears the execution lease, withdraws the lane entry, releases the "
                    + "client quota charge and the pendingAttempts slot exactly once, closes that "
                    + "generation's CONTACT_SUBMIT journal entry exactly once with the "
                    + "CONTACT_DEAD_LETTERED detail and interrupts the captured worker thread "
                    + "best-effort; it opens no journal entry of its own and no new operation "
                    + "type. The resulting row is a normal DEAD_LETTERED row for /redrive and "
                    + "/purge. A repeat abort of an operator-aborted row at the same attempt is "
                    + "idempotent (200 with the existing snapshot, no second abort record); a "
                    + "non-DISPATCHING row or a stale attempt generation is 409 "
                    + "CONTACT_TRANSITION_CONFLICT.",
            responses = {
                    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200",
                            description = "Aborted: the DEAD_LETTERED snapshot with "
                                    + "currentAttempt.error = CONTACT_OPERATOR_ABORTED",
                            content = @Content(schema = @Schema(implementation = ApiResponse.class))),
                    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400",
                            description = "Missing or non-positive attempt generation, or an empty, "
                                    + "oversize or control-character reason (VALIDATION_ERROR)",
                            content = @Content(schema = @Schema(implementation = ApiResponse.class))),
                    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404",
                            description = "CONTACT_SUBMISSION_NOT_FOUND",
                            content = @Content(schema = @Schema(implementation = ApiResponse.class))),
                    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "409",
                            description = "CONTACT_TRANSITION_CONFLICT: not DISPATCHING, or a stale "
                                    + "attempt generation",
                            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
            })
    public ResponseEntity<ApiResponse<ContactSubmissionResponse>> abort(
            @PathVariable("id") String id,
            @Valid @RequestBody ContactAbortRequest request) {
        return ResponseEntity.ok(ApiResponse.success(
                service.abort(id, request.attempt(), request.reason())));
    }

    @PostMapping("/{id}/pause")
    @Operation(
            summary = "Hold one pre-dispatch submission out of the dispatch pool (operator-only)",
            description = "Attempt-fenced per-row pause that replaces neither the process-wide nor "
                    + "the per-client dispatch gate: it holds exactly one QUEUED row (or a "
                    + "DISPATCHING row whose worker has not entered the dispatcher) in the "
                    + "non-terminal PAUSED state at the body's attempt generation, spending no "
                    + "attempt. Pause releases the row's pendingAttempts slot exactly once and "
                    + "withdraws its waiting lane entry, clears the heartbeat, execution lease and "
                    + "worker handle, keeps the per-client active quota charge and the open "
                    + "CONTACT_SUBMIT journal entry, stamps pausedAt / pauseReason and bumps the "
                    + "row's dispatch epoch so a hand-off queued before the pause can never "
                    + "deliver. A repeat pause at the same attempt is idempotent (200 with the "
                    + "stored PAUSED snapshot, zero writes); an in-flight dispatch, a terminal row "
                    + "or a stale attempt generation is 409 CONTACT_TRANSITION_CONFLICT and leaves "
                    + "the snapshot, counters, lane ring and epoch byte-identical.",
            responses = {
                    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200",
                            description = "Paused (or already paused at this attempt): the PAUSED "
                                    + "snapshot with pausedAt and pauseReason",
                            content = @Content(schema = @Schema(implementation = ApiResponse.class))),
                    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400",
                            description = "Missing or non-positive attempt generation, or a missing, "
                                    + "blank, oversize or control-character reason "
                                    + "(VALIDATION_ERROR)",
                            content = @Content(schema = @Schema(implementation = ApiResponse.class))),
                    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404",
                            description = "CONTACT_SUBMISSION_NOT_FOUND",
                            content = @Content(schema = @Schema(implementation = ApiResponse.class))),
                    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "409",
                            description = "CONTACT_TRANSITION_CONFLICT: not QUEUED or pre-dispatch "
                                    + "DISPATCHING, an in-flight dispatch, or a stale attempt "
                                    + "generation",
                            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
            })
    public ResponseEntity<ApiResponse<ContactSubmissionResponse>> pause(
            @PathVariable("id") String id,
            @Valid @RequestBody ContactPauseRequest request) {
        return ResponseEntity.ok(ApiResponse.success(
                service.pause(id, request.attempt(), request.reason())));
    }

    @PostMapping("/{id}/resume")
    @Operation(
            summary = "Release one PAUSED submission back into the dispatch pool (operator-only)",
            description = "Attempt-fenced resume of a PAUSED row at the same attempt generation: "
                    + "the row returns to DISPATCHING with a fresh lastHeartbeatAt and "
                    + "executionLeaseExpiresAt, pausedAt / pauseReason are cleared, exactly one "
                    + "pendingAttempts slot is re-taken and the per-client quota is never charged "
                    + "twice (the charge was retained across the pause). The dispatch epoch is "
                    + "bumped again, so the hand-off queued before the pause stays fenced out. If "
                    + "deadlineAt is at or before now, expiry wins over resume: the row fails with "
                    + "CONTACT_DEADLINE_EXCEEDED, its CONTACT_SUBMIT entry is closed exactly once, "
                    + "the quota charge is released exactly once and the route still answers 409 "
                    + "CONTACT_TRANSITION_CONFLICT. The same expiry-wins path applies to the pause "
                    + "window: if pausedAt + utiltools.contact.max-pause-seconds (default 0, "
                    + "disabled) is at or before now the row fails with CONTACT_PAUSE_EXPIRED, its "
                    + "CONTACT_SUBMIT entry is closed and its quota charge released exactly once, "
                    + "nextRetryAt stays null, and the route answers 409 CONTACT_TRANSITION_CONFLICT "
                    + "with the FAILED snapshot - checked before the gates below, so a closed gate "
                    + "or a quarantined client cannot pin an expired pause. Deadline precedence: a "
                    + "row past both bounds reports CONTACT_DEADLINE_EXCEEDED. A closed process-wide "
                    + "or per-client dispatch "
                    + "gate is 409 CONTACT_DISPATCH_SUSPENDED and a full pending pool is 429 "
                    + "CONTACT_QUEUE_FULL; a caller at "
                    + "utiltools.contact.max-pending-submissions-per-client is 429 "
                    + "CONTACT_PENDING_LIMIT_EXCEEDED. All three restore a byte-identical PAUSED "
                    + "snapshot.",
            responses = {
                    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200",
                            description = "Resumed: the DISPATCHING snapshot at the same attempt "
                                    + "with the fresh execution lease",
                            content = @Content(schema = @Schema(implementation = ApiResponse.class))),
                    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400",
                            description = "Missing or non-positive attempt generation "
                                    + "(VALIDATION_ERROR)",
                            content = @Content(schema = @Schema(implementation = ApiResponse.class))),
                    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404",
                            description = "CONTACT_SUBMISSION_NOT_FOUND",
                            content = @Content(schema = @Schema(implementation = ApiResponse.class))),
                    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "409",
                            description = "CONTACT_TRANSITION_CONFLICT: not PAUSED, a stale attempt "
                                    + "generation, or a deadline that already expired; or "
                                    + "CONTACT_DISPATCH_SUSPENDED: a closed dispatch gate",
                            content = @Content(schema = @Schema(implementation = ApiResponse.class))),
                    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "429",
                            description = "CONTACT_QUEUE_FULL or CONTACT_PENDING_LIMIT_EXCEEDED: "
                                    + "the pending pool is full or the caller is at its per-client "
                                    + "pending ceiling, so the PAUSED snapshot is restored unchanged",
                            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
            })
    public ResponseEntity<ApiResponse<ContactSubmissionResponse>> resume(
            @PathVariable("id") String id,
            @Valid @RequestBody ContactResumeRequest request) {
        return ResponseEntity.ok(ApiResponse.success(service.resume(id, request.attempt())));
    }

    @PostMapping("/{id}/heartbeat")
    @Operation(
            summary = "Renew the execution lease of a live dispatch attempt",
            description = "Generation-fenced lease renewal: legal only while the submission is "
                    + "DISPATCHING, only for the attempt generation carried in the body, and only "
                    + "while that attempt's execution lease is still alive. On success "
                    + "lastHeartbeatAt and executionLeaseExpiresAt are renewed by the configured "
                    + "lease (utiltools.contact.execution-lease-seconds) and exactly one bounded "
                    + "CONTACT_HEARTBEAT journal entry is written; the attempt's CONTACT_SUBMIT "
                    + "entry stays PENDING. An unknown id is 404 CONTACT_SUBMISSION_NOT_FOUND; a "
                    + "non-DISPATCHING row, a stale generation or a lapsed lease is 409 "
                    + "CONTACT_TRANSITION_CONFLICT and leaves the submission byte-identical.",
            responses = {
                    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200",
                            description = "Renewed: the still-DISPATCHING snapshot with the new "
                                    + "lastHeartbeatAt and executionLeaseExpiresAt",
                            content = @Content(schema = @Schema(implementation = ApiResponse.class))),
                    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400",
                            description = "Missing or non-positive attempt generation "
                                    + "(VALIDATION_ERROR)",
                            content = @Content(schema = @Schema(implementation = ApiResponse.class))),
                    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404",
                            description = "CONTACT_SUBMISSION_NOT_FOUND",
                            content = @Content(schema = @Schema(implementation = ApiResponse.class))),
                    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "409",
                            description = "CONTACT_TRANSITION_CONFLICT: not DISPATCHING, stale "
                                    + "attempt generation, or an expired lease",
                            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
            })
    public ResponseEntity<ApiResponse<ContactSubmissionResponse>> heartbeat(
            @PathVariable("id") String id,
            @Valid @RequestBody ContactHeartbeatRequest request) {
        return ResponseEntity.ok(ApiResponse.success(service.heartbeat(id, request.attempt())));
    }

    @DeleteMapping("/{id}")
    @Operation(
            summary = "Withdraw a contact submission before dispatch starts",
            description = "Terminalizes a QUEUED or not-yet-dispatching submission to CANCELLED "
                    + "with CONTACT_SUBMISSION_CANCELLED. A repeat cancellation is idempotent (200, "
                    + "the existing CANCELLED snapshot); an in-flight dispatch or a terminal "
                    + "DELIVERED / FAILED row is 409 and leaves the row untouched.",
            responses = {
                    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200",
                            description = "Cancelled, or already-cancelled (idempotent) snapshot"),
                    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404",
                            description = "CONTACT_SUBMISSION_NOT_FOUND",
                            content = @Content(schema = @Schema(implementation = ApiResponse.class))),
                    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "409",
                            description = "CONTACT_TRANSITION_CONFLICT: the dispatch is in flight "
                                    + "or the submission is terminal (DELIVERED / FAILED)",
                            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
            })
    public ResponseEntity<ApiResponse<ContactSubmissionResponse>> cancel(
            @PathVariable("id") String id) {
        return ResponseEntity.ok(ApiResponse.success(service.cancel(id)));
    }

    @GetMapping("/quarantine-status")
    @Operation(
            summary = "Contact dead-letter quarantine status",
            description = "Read-only operator aggregate of the contact dispatch workflow: the configured "
                    + "utiltools.contact.max-redrives budget, the DEAD_LETTERED count, how many of those "
                    + "rows have spent that redrive budget, how many rows are QUEUED or DISPATCHING, and "
                    + "the pending dispatch gate (workers + queue capacity). "
                    + "maxPendingSubmissionsPerClient is the effective "
                    + "utiltools.contact.max-pending-submissions-per-client per-client pending ceiling "
                    + "(0 = no per-client pending budget). An empty registry answers "
                    + "200 with zero counts (never 404). purgedCount is the tombstone count of the purge "
                    + "log, read from the same registry snapshot, so the DEAD_LETTERED and purged "
                    + "populations reconcile. Pure read: no row, pendingAttempts counter or "
                    + "CONTACT_SUBMIT journal entry is created, no tombstone is appended and nothing is "
                    + "dispatched; no pause expiry is triggered by the read. maxPauseSeconds is the "
                    + "effective utiltools.contact.max-pause-seconds bound on how long a submission "
                    + "may stay PAUSED (0 = no pause-expiry bound). counts only, no name, email or "
                    + "message is returned.",
            responses = {
                    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200",
                            description = "Aggregate counts of the dead-letter quarantine",
                            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
            })
    public ResponseEntity<ApiResponse<ContactQuarantineStatusResponse>> quarantineStatus() {
        return ResponseEntity.ok(ApiResponse.success(service.quarantineStatus()));
    }
}
