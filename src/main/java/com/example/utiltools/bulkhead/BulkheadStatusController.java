package com.example.utiltools.bulkhead;

import com.example.utiltools.common.ApiResponse;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Read-only window into the process-wide request bulkhead.
 *
 * <p>The endpoint is exempt from {@link RequestBulkheadFilter} through
 * {@code shouldNotFilter} so saturation stays observable exactly when the bulkhead is full; it is
 * <em>not</em> exempt from the rate limiter, which still runs in front of it. It only reads via
 * {@link RequestBulkhead#snapshot()}: it never calls {@code tryAdmit()} and never mutates a counter,
 * and it answers HTTP 200 even when every permit is held. The fairness projection is aggregate only:
 * a lane <em>count</em> and the selector flag, never a client key or a per-client counter.</p>
 */
@RestController
@RequestMapping("/api/v1/utils")
@Tag(name = "Bulkhead Status", description = "Read-only inspection of the process-wide inbound request bulkhead")
public class BulkheadStatusController {

    private final RequestBulkhead bulkhead;

    public BulkheadStatusController(RequestBulkhead bulkhead) {
        this.bulkhead = bulkhead;
    }

    @GetMapping("/bulkhead/status")
    @Operation(summary = "Inspect the process-wide inbound request bulkhead",
            description = "Returns enabled, maxConcurrent, maxWaitMs, active, available, waiting, "
                    + "admittedTotal, rejectedTotal, waitingClients and perClientFairness without "
                    + "admitting, denying or consuming anything")
    public ApiResponse<BulkheadStatusResponse> status() {
        RequestBulkhead.Snapshot snapshot = bulkhead.snapshot();
        return ApiResponse.success(
                new BulkheadStatusResponse(snapshot.enabled(), snapshot.maxConcurrent(),
                        snapshot.maxWaitMs(), snapshot.active(), snapshot.available(),
                        snapshot.waiting(), snapshot.admittedTotal(), snapshot.rejectedTotal(),
                        snapshot.waitingClients(), snapshot.perClientFairness()),
                "Bulkhead status retrieved");
    }
}
