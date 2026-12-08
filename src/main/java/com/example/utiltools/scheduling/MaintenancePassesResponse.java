package com.example.utiltools.scheduling;

import com.example.utiltools.resilience.CircuitState;
import com.example.utiltools.resilience.CircuitTrigger;
import java.time.Instant;
import java.util.List;

/**
 * Body of {@code GET /api/v1/utils/maintenance/passes} (REQ-05).
 *
 * <p>One {@link Row} per {@link MaintenancePass}, plus the guard's audit bounds and a bounded list
 * of recent transitions (at most {@link MaintenancePassGuard#MAX_RECENT_TRANSITIONS} rows). The
 * payload is a pure projection of read-only guard accessors — including the configured
 * {@code pass-timeout-ms}, the per-pass timeout count, the last timeout instant and whether an
 * abandoned attempt is still overrunning — so polling it never advances a cooldown, claims a probe
 * lease or moves a counter.</p>
 */
public record MaintenancePassesResponse(
        List<Row> passes,
        int auditSize,
        int auditCapacity,
        List<Transition> recentTransitions,
        /** Process-wide operator gate projection (REQ-05); always present, never mutating. */
        Suspension suspension
) {

    /**
     * The operator suspension gate as read from {@link MaintenancePassGuard#suspension()} (REQ-05).
     * While {@code suspended} is {@code false} the other three components are {@code null}.
     */
    public record Suspension(
            boolean suspended,
            String suspensionId,
            Instant suspendedAt,
            String reason
    ) {
    }

    /** One pass: circuit state, quarantine telemetry, the probe deadline and its execution deadline. */
    public record Row(
            String pass,
            CircuitState state,
            int consecutiveFailures,
            String lastOutcome,
            Instant lastFailureAt,
            Instant lastSuccessAt,
            Instant nextProbeAt,
            long succeeded,
            long failed,
            long skipped,
            /** Configured per-tick execution deadline, {@code utiltools.scheduling.pass-timeout-ms}. */
            long timeoutMs,
            /** Ticks that outlived {@link #timeoutMs()}, counted as failures at the deadline. */
            long timeouts,
            /** When the most recent tick was timed out, or {@code null}. */
            Instant lastTimeoutAt,
            /** Whether a timed-out body for this pass is still alive and blocks new attempts. */
            boolean overrunning,
            /** Identifier of that abandoned attempt ({@code passName-sequence}); null when none. */
            String abandonedAttemptId,
            /** Ticks refused before admission because of {@link #overrunning()} or the attempt cap. */
            long overruns,
            /** Accepted {@code POST /passes/{pass}/reset} transitions for this pass. */
            long resets,
            /** When the last reset was accepted, or {@code null} if never. */
            Instant lastResetAt,
            /** Ticks refused by the process-wide operator gate; a reset never moves it. */
            long suspended,
            /** When the last tick was refused by the gate, or {@code null} if never. */
            Instant lastSuspendedAt,
            /** Accepted {@code POST /passes/{pass}/detach} releases for this pass. */
            long detaches,
            /** When the last detach was accepted, or {@code null} if never. */
            Instant lastDetachAt,
            /** Whether this pass has its own per-pass operator gate (REQ-01); the global gate is separate. */
            boolean passSuspended,
            /** Identifier of that per-pass gate, or {@code null} while {@link #passSuspended()} is false. */
            String passSuspensionId,
            /** When that per-pass gate was opened, or {@code null} while none is registered. */
            Instant passSuspendedAt,
            /** Operator reason carried by that per-pass gate, or {@code null}. */
            String passSuspensionReason,
            /** Ticks refused by this pass's own gate; the process-wide gate never moves it. */
            long passSuspendedTicks,
            /** When the last tick was refused by this pass's own gate, or {@code null} if never. */
            Instant lastPassSuspendedAt
    ) {
    }

    /** One audit row from the guard's bounded {@code AuditTrail}. */
    public record Transition(
            Instant at,
            String pass,
            CircuitState from,
            CircuitState to,
            CircuitTrigger trigger
    ) {
    }
}
