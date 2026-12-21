package com.example.utiltools.scheduling;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import com.example.utiltools.common.ApiResponse;
import com.example.utiltools.resilience.CircuitState;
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
 * Operator endpoint for the shared maintenance scheduler pool.
 *
 * <p>Serving the two {@code GET} routes must not schedule, cancel, or otherwise mutate any maintenance
 * pass (REQ-03 / REQ-05); they only report the configured shape of the pool plus live thread and
 * queue counters from the underlying {@link java.util.concurrent.ThreadPoolExecutor}, and the
 * per-pass quarantine state held by {@link MaintenancePassGuard}.</p>
 *
 * <p>The mutating routes are the operator-fenced pass reset ({@code POST /passes/{pass}/reset}) and
 * the process-wide suspension gate ({@code POST /suspend} / {@code POST /resume}). The reset applies
 * one audited {@code OPEN -> CLOSED} transition (REQ-04) and refuses every other state, a stale
 * failure count, a live probe lease and a pass whose timed-out attempt is still alive. The gate
 * (REQ-02 / REQ-03) is token-fenced: only the exact active {@code suspensionId} reopens the pool,
 * and neither route touches a breaker, a counter or the audit trail.</p>
 */
@Tag(name = "Maintenance Scheduling",
        description = "Status of the shared maintenance scheduler pool plus the operator pass reset")
@RestController
@RequestMapping("/api/v1/utils/maintenance")
public class SchedulerStatusController {

    /** Bound on the pass name echoed in a 400 message. */
    private static final int MAX_PASS_ECHO = 40;

    private final MaintenanceTaskScheduler taskScheduler;
    private final MaintenanceSchedulingProperties properties;
    private final MaintenancePassGuard guard;

    public SchedulerStatusController(MaintenanceTaskScheduler taskScheduler,
                                     MaintenanceSchedulingProperties properties,
                                     MaintenancePassGuard guard) {
        this.taskScheduler = taskScheduler;
        this.properties = properties;
        this.guard = guard;
    }

    @Operation(summary = "Live status of the shared maintenance scheduler pool")
    @io.swagger.v3.oas.annotations.responses.ApiResponses({
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200",
                description = "Scheduler status snapshot")
    })
    @GetMapping("/scheduler")
    public ApiResponse<Map<String, Object>> schedulerStatus() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("poolSize", properties.poolSize());
        body.put("threadNamePrefix", properties.threadNamePrefix());
        body.put("awaitTerminationSeconds", properties.awaitTerminationSeconds());
        body.put("passTimeoutMs", properties.passTimeoutMs());
        body.put("activeThreadCount", taskScheduler.activeCount());
        body.put("completedTaskCount", taskScheduler.completedTaskCount());
        body.put("queueDepth", taskScheduler.queueDepth());
        return ApiResponse.success(body);
    }

    @Operation(summary = "Per-pass quarantine state, counters and recent breaker transitions")
    @io.swagger.v3.oas.annotations.responses.ApiResponses({
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200",
                description = "One row per maintenance pass, plus the bounded recent transitions")
    })
    @GetMapping("/passes")
    public ApiResponse<MaintenancePassesResponse> maintenancePasses() {
        List<MaintenancePassesResponse.Row> rows = guard.snapshot().stream()
                .map(SchedulerStatusController::row)
                .toList();
        List<MaintenancePassesResponse.Transition> recent = guard
                .recentTransitions(MaintenancePassGuard.MAX_RECENT_TRANSITIONS).stream()
                .map(e -> new MaintenancePassesResponse.Transition(e.timestamp(), e.fingerprint(),
                        e.from(), e.to(), e.trigger()))
                .toList();
        MaintenancePassGuard.SuspensionSnapshot gate = guard.suspension();
        return ApiResponse.success(new MaintenancePassesResponse(rows, guard.auditSize(),
                guard.auditCapacity(), recent, new MaintenancePassesResponse.Suspension(
                        gate.suspended(), gate.suspensionId(), gate.suspendedAt(), gate.reason())));
    }

    @Operation(summary = "Reset one quarantined maintenance pass from OPEN to CLOSED",
            description = "Single-winner operator reset: the pass must still be OPEN with exactly the "
                    + "expected consecutive-failure count, must not hold a live probe lease and must "
                    + "not have a live timed-out attempt. A successful reset records one "
                    + "OPERATOR_RESET audit row and increments the pass's resets counter; any "
                    + "mismatch is a bounded 409 PASS_RESET_CONFLICT with no state change.")
    @io.swagger.v3.oas.annotations.responses.ApiResponses({
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200",
                description = "The pass is CLOSED; the updated pass row is returned"),
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400",
                description = "VALIDATION_ERROR for a malformed body, BAD_REQUEST for an unknown pass"),
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "409",
                description = "PASS_RESET_CONFLICT: not OPEN, stale failure count, live probe lease "
                        + "or a live timed-out attempt")
    })
    @PostMapping("/passes/{pass}/reset")
    public ApiResponse<MaintenancePassesResponse.Row> resetPass(@PathVariable("pass") String pass,
            @Valid @RequestBody PassResetRequest request) {
        MaintenancePass target = resolvePass(pass);
        MaintenancePassGuard.PassSnapshot snapshot = guard.reset(target, CircuitState.OPEN,
                request.expectedConsecutiveFailures());
        return ApiResponse.success(row(snapshot));
    }

    @Operation(summary = "Detach one wedged abandoned attempt from its maintenance pass",
            description = "Operator-fenced release of the exact abandoned attempt named by "
                    + "expectedAttemptId: the pass's abandoned slot is compare-and-cleared, that "
                    + "attempt's slot unit is released exactly once and the pass's detaches counter "
                    + "moves. The breaker state, failure counters and audit trail are untouched, so "
                    + "the operator's audited step remains the following reset. A stale token or a "
                    + "pass with no abandoned attempt is a bounded 409 PASS_RESET_CONFLICT with no "
                    + "state change.")
    @io.swagger.v3.oas.annotations.responses.ApiResponses({
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200",
                description = "The attempt is detached; the updated pass row is returned"),
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400",
                description = "VALIDATION_ERROR for a malformed body, BAD_REQUEST for an unknown pass"),
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "409",
                description = "PASS_RESET_CONFLICT: NO_ABANDONED_ATTEMPT or ATTEMPT_ID_MISMATCH")
    })
    @PostMapping("/passes/{pass}/detach")
    public ApiResponse<MaintenancePassesResponse.Row> detachAbandonedAttempt(
            @PathVariable("pass") String pass,
            @Valid @RequestBody PassDetachRequest request) {
        MaintenancePass target = resolvePass(pass);
        MaintenancePassGuard.PassSnapshot snapshot = guard.detachAbandoned(target,
                request.expectedAttemptId(), request.reason());
        return ApiResponse.success(row(snapshot));
    }

    @Operation(summary = "Suspend every scheduled maintenance pass process-wide",
            description = "Closes the operator gate: every tick arriving afterwards records "
                    + "Outcome.SUSPENDED without invoking its body and without touching the breaker, "
                    + "the counters or the audit trail. A body already running is not interrupted. A "
                    + "second suspend while a gate is active is 409 PASS_SUSPENSION_CONFLICT with no "
                    + "state change.")
    @io.swagger.v3.oas.annotations.responses.ApiResponses({
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200",
                description = "The gate is active; suspensionId, suspendedAt and reason are returned"),
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400",
                description = "VALIDATION_ERROR for a blank, oversized or non-printable reason"),
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "409",
                description = "PASS_SUSPENSION_CONFLICT: a gate is already active")
    })
    @PostMapping("/suspend")
    public ApiResponse<MaintenanceSuspensionResponse> suspend(
            @Valid @RequestBody SuspendRequest request) {
        MaintenancePassGuard.SuspensionSnapshot gate = guard.suspend(request.reason());
        return ApiResponse.success(toResponse(gate), "maintenance passes suspended");
    }

    @Operation(summary = "Resume maintenance passes with the active suspension token",
            description = "Releases the operator gate only when the exact active suspensionId is "
                    + "echoed. No circuit, cooldown, probe lease or counter is reset, so a pass that "
                    + "was OPEN before the suspension is still OPEN afterwards. A missing or stale "
                    + "token, or a resume with no gate active, is 409 PASS_SUSPENSION_CONFLICT and "
                    + "leaves the gate and every pass row byte-identical.")
    @io.swagger.v3.oas.annotations.responses.ApiResponses({
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200",
                description = "The gate is released; the released interval is echoed"),
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400",
                description = "VALIDATION_ERROR for a blank, oversized or non-printable token"),
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "409",
                description = "PASS_SUSPENSION_CONFLICT: stale token, or no gate active")
    })
    @PostMapping("/resume")
    public ApiResponse<MaintenanceSuspensionResponse> resume(
            @Valid @RequestBody ResumeRequest request) {
        MaintenancePassGuard.SuspensionSnapshot gate = guard.resume(request.suspensionId());
        return ApiResponse.success(toResponse(gate), "maintenance passes resumed");
    }

    @Operation(summary = "Suspend one scheduled maintenance pass on its own",
            description = "Closes this pass's own gate: after this returns every tick for the pass "
                    + "records Outcome.SUSPENDED without invoking its body and without touching the "
                    + "breaker, the counters or the audit trail. The other seven passes and the "
                    + "process-wide gate are untouched; while the process-wide gate is active no "
                    + "per-pass gate can be opened. A second suspend of the same pass, or a pass whose "
                    + "timed-out attempt is still alive, is 409 PASS_SUSPENSION_CONFLICT with no "
                    + "state change.")
    @io.swagger.v3.oas.annotations.responses.ApiResponses({
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200",
                description = "The pass is suspended; pass, suspensionId, suspendedAt and reason are returned"),
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400",
                description = "VALIDATION_ERROR for a blank, oversized or non-printable reason, "
                        + "BAD_REQUEST for an unknown pass"),
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "409",
                description = "PASS_SUSPENSION_CONFLICT: PASS_ALREADY_SUSPENDED, PASS_ATTEMPT_ALIVE "
                        + "or PROCESS_WIDE_GATE_ACTIVE")
    })
    @PostMapping("/passes/{pass}/suspend")
    public ApiResponse<MaintenancePassSuspensionResponse> suspendPass(
            @PathVariable("pass") String pass, @Valid @RequestBody SuspendRequest request) {
        MaintenancePass target = resolvePass(pass);
        return ApiResponse.success(toResponse(guard.suspend(target, request.reason())),
                "maintenance pass suspended");
    }

    @Operation(summary = "Resume one scheduled maintenance pass with its own suspension token",
            description = "Releases this pass's own gate only when the exact per-pass suspensionId is "
                    + "echoed. No circuit, cooldown, probe lease or counter is reset, so a pass that "
                    + "was OPEN before the suspension is still OPEN afterwards, and the other seven "
                    + "passes plus the process-wide gate are untouched. A missing or stale token, or "
                    + "a pass with no per-pass gate, is 409 PASS_SUSPENSION_CONFLICT and leaves every "
                    + "pass row byte-identical.")
    @io.swagger.v3.oas.annotations.responses.ApiResponses({
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200",
                description = "The pass is resumed; the released per-pass interval is echoed"),
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400",
                description = "VALIDATION_ERROR for a blank, oversized or non-printable token, "
                        + "BAD_REQUEST for an unknown pass"),
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "409",
                description = "PASS_SUSPENSION_CONFLICT: TOKEN_MISMATCH, NOT_SUSPENDED or "
                        + "PROCESS_WIDE_GATE_ACTIVE")
    })
    @PostMapping("/passes/{pass}/resume")
    public ApiResponse<MaintenancePassSuspensionResponse> resumePass(
            @PathVariable("pass") String pass, @Valid @RequestBody ResumeRequest request) {
        MaintenancePass target = resolvePass(pass);
        return ApiResponse.success(toResponse(guard.resume(target, request.suspensionId())),
                "maintenance pass resumed");
    }

    /** Enum-name lookup that never echoes the raw path value (REQ-04). */
    private MaintenancePass resolvePass(String pass) {
        try {
            return MaintenancePass.valueOf(pass.trim().toUpperCase(Locale.ROOT));
        } catch (RuntimeException unknown) {
            throw new IllegalArgumentException("unknown maintenance pass: " + boundedEcho(pass));
        }
    }

    /** Path echo bound: at most {@value #MAX_PASS_ECHO} printable characters. */
    private static String boundedEcho(String pass) {
        if (pass == null) {
            return "";
        }
        StringBuilder printable = new StringBuilder(MAX_PASS_ECHO);
        for (int i = 0; i < pass.length() && printable.length() < MAX_PASS_ECHO; i++) {
            char c = pass.charAt(i);
            printable.append(Character.isISOControl(c) ? '?' : c);
        }
        return printable.toString();
    }

    /** Projection shared by {@code POST /suspend} and {@code POST /resume}. */
    private static MaintenanceSuspensionResponse toResponse(
            MaintenancePassGuard.SuspensionSnapshot gate) {
        return new MaintenanceSuspensionResponse(gate.suspended(), gate.suspensionId(),
                gate.suspendedAt(), gate.reason());
    }

    /** Projection shared by {@code POST /passes/{pass}/suspend} and {@code POST /passes/{pass}/resume}. */
    private static MaintenancePassSuspensionResponse toResponse(
            MaintenancePassGuard.PassSuspensionSnapshot gate) {
        return new MaintenancePassSuspensionResponse(gate.pass().name(), gate.suspended(),
                gate.suspensionId(), gate.suspendedAt(), gate.reason());
    }

    /** Projection shared by {@code GET /passes} and the reset response. */
    private static MaintenancePassesResponse.Row row(MaintenancePassGuard.PassSnapshot p) {
        return new MaintenancePassesResponse.Row(p.pass().name(), p.state(),
                p.consecutiveFailures(), p.lastOutcome().name(), p.lastFailureAt(),
                p.lastSuccessAt(), p.nextProbeAt(), p.succeeded(), p.failed(), p.skipped(),
                p.timeoutMs(), p.timeouts(), p.lastTimeoutAt(), p.overrunning(),
                p.abandonedAttemptId(), p.overruns(), p.resets(), p.lastResetAt(), p.suspended(),
                p.lastSuspendedAt(), p.detaches(), p.lastDetachAt(), p.passSuspended(),
                p.passSuspensionId(), p.passSuspendedAt(), p.passSuspensionReason(),
                p.passSuspendedTicks(), p.lastPassSuspendedAt());
    }
}
