package com.example.utiltools.scheduling;

import java.time.Instant;

/**
 * Body of {@code POST /api/v1/utils/maintenance/passes/{pass}/suspend} and
 * {@code POST /api/v1/utils/maintenance/passes/{pass}/resume} (REQ-02).
 *
 * <p>{@code suspended} is that one pass's gate state <em>after</em> the call: {@code true} for an
 * accepted per-pass suspend, {@code false} for an accepted per-pass resume. The other components
 * echo the suspended interval; a resume echoes the state it just released, which keeps the response
 * byte-identical to the per-pass gate the caller held the token for. The process-wide gate is never
 * projected here.</p>
 */
public record MaintenancePassSuspensionResponse(
        String pass,
        boolean suspended,
        String suspensionId,
        Instant suspendedAt,
        String reason
) {
}
