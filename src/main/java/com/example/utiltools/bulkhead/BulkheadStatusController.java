package com.example.utiltools.bulkhead;

import com.example.utiltools.common.ApiResponse;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;

import jakarta.validation.Valid;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Read-only window into the process-wide request bulkhead plus the quarantine operator routes.
 *
 * <p>The endpoints are exempt from {@link RequestBulkheadFilter} through {@code shouldNotFilter} so
 * saturation stays observable, and the list/reset routes stay reachable, exactly when the bulkhead is
 * full or the caller is quarantined; they are <em>not</em> exempt from the rate limiter, which still
 * runs in front of them. {@code status} and {@code quarantine} only read via
 * {@link RequestBulkhead#snapshot()} / {@link RequestBulkhead#quarantineListing()}: they never call
 * {@code admit()} and never mutate a counter, and they answer HTTP 200 even when every permit is held.
 * Every projection is aggregate or keyed by an opaque {@code quarantineId}: a lane <em>count</em>, the
 * selector flag and a random id, never a client key.</p>
 */
@RestController
@RequestMapping("/api/v1/utils")
@Tag(name = "Bulkhead Status", description = "Inspection and quarantine control for the process-wide inbound request bulkhead")
public class BulkheadStatusController {

    private final RequestBulkhead bulkhead;

    public BulkheadStatusController(RequestBulkhead bulkhead) {
        this.bulkhead = bulkhead;
    }

    @GetMapping("/bulkhead/status")
    @Operation(summary = "Inspect the process-wide inbound request bulkhead",
            description = "Returns enabled, maxConcurrent, maxWaitMs, active, available, waiting, "
                    + "admittedTotal, rejectedTotal, waitingClients, perClientFairness and the "
                    + "quarantine aggregates plus maxConcurrentPerClient without admitting, denying "
                    + "or consuming anything")
    public ApiResponse<BulkheadStatusResponse> status() {
        RequestBulkhead.Snapshot snapshot = bulkhead.snapshot();
        return ApiResponse.success(
                new BulkheadStatusResponse(snapshot.enabled(), snapshot.maxConcurrent(),
                        snapshot.maxWaitMs(), snapshot.active(), snapshot.available(),
                        snapshot.waiting(), snapshot.admittedTotal(), snapshot.rejectedTotal(),
                        snapshot.waitingClients(), snapshot.perClientFairness(),
                        snapshot.quarantinedClients(), snapshot.halfOpenClients(),
                        snapshot.trackedClients(), snapshot.operatorResetCount(),
                        snapshot.maxConcurrentPerClient(), snapshot.draining(),
                        snapshot.drainId(), snapshot.drainedAt(), snapshot.drainReason()),
                "Bulkhead status retrieved");
    }

    @GetMapping("/bulkhead/drain")
    @Operation(summary = "Read the operator drain gate",
            description = "Returns draining, drainId, drainedAt and reason plus the live active, "
                    + "waiting and maxConcurrent counts; read-only, so it mutates nothing, consumes "
                    + "nothing and grants nothing")
    public ApiResponse<BulkheadDrainGateResponse> drainGate() {
        return ApiResponse.success(bulkhead.drainGate(), "Bulkhead drain gate retrieved");
    }

    @PostMapping("/bulkhead/drain/suspend")
    @Operation(summary = "Close the operator drain gate",
            description = "Requires a 1..200 printable non-control reason, fails every parked waiter "
                    + "promptly and quarantine-safely, keeps active permits valid, and returns the "
                    + "closed gate snapshot with its one-time drainId; 409 BULKHEAD_DRAIN_CONFLICT "
                    + "with details.kind = ALREADY_DRAINING while a gate is active")
    public ApiResponse<BulkheadDrainGateResponse> suspendDrain(
            @Valid @RequestBody BulkheadDrainSuspendRequest request) {
        return ApiResponse.success(bulkhead.suspendDrain(request.reason()),
                "Bulkhead drain gate closed");
    }

    @PostMapping("/bulkhead/drain/resume")
    @Operation(summary = "Reopen the operator drain gate",
            description = "Requires the exact live one-time drainId; clears the gate and token without "
                    + "touching active permits, quarantine state or counters, and reopens admission "
                    + "immediately; 409 BULKHEAD_DRAIN_CONFLICT with details.kind = NOT_DRAINING when "
                    + "no gate is active and TOKEN_MISMATCH for a wrong or retired token")
    public ApiResponse<BulkheadDrainGateResponse> resumeDrain(
            @Valid @RequestBody BulkheadDrainResumeRequest request) {
        return ApiResponse.success(bulkhead.resumeDrain(request.drainId()),
                "Bulkhead drain gate reopened");
    }

    @GetMapping("/bulkhead/quarantine")
    @Operation(summary = "List quarantined bulkhead clients",
            description = "Returns the effective threshold and cooldown, the aggregate counts, the "
                    + "quarantined clients keyed by opaque quarantineId and the newest-first bounded "
                    + "transition log; read-only")
    public ApiResponse<BulkheadQuarantineListResponse> quarantine() {
        return ApiResponse.success(bulkhead.quarantineListing(), "Bulkhead quarantine retrieved");
    }

    @PostMapping("/bulkhead/quarantine/{quarantineId}/reset")
    @Operation(summary = "Reset one bulkhead quarantine entry",
            description = "Fenced on quarantineId, expectedState, expectedConsecutiveFailures and any "
                    + "live HALF_OPEN probe: 404 for an unknown id, 409 with details.reason in "
                    + "{STATE_MISMATCH, COUNT_MISMATCH, LIVE_PROBE} when a fence refuses")
    public ApiResponse<BulkheadQuarantineResetResponse> resetQuarantine(
            @PathVariable String quarantineId,
            @Valid @RequestBody BulkheadQuarantineResetRequest request) {
        BulkheadQuarantineState expectedState =
                BulkheadQuarantineState.valueOf(request.expectedState());
        return ApiResponse.success(
                bulkhead.resetQuarantine(quarantineId, expectedState,
                        request.expectedConsecutiveFailures()),
                "Bulkhead quarantine reset");
    }
}
