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
        List<Transition> recentTransitions
) {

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
            /** Ticks refused before admission because of {@link #overrunning()} or the attempt cap. */
            long overruns,
            /** Accepted {@code POST /passes/{pass}/reset} transitions for this pass. */
            long resets,
            /** When the last reset was accepted, or {@code null} if never. */
            Instant lastResetAt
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
