package com.example.utiltools.scheduling;

import java.time.Instant;

/**
 * Body of {@code POST /api/v1/utils/maintenance/suspend} and
 * {@code POST /api/v1/utils/maintenance/resume} (REQ-02 / REQ-03).
 *
 * <p>{@code suspended} is the gate state <em>after</em> the call: {@code true} for an accepted
 * suspend, {@code false} for an accepted resume. The other components echo the suspended interval;
 * a resume echoes the state it just released, which keeps the response byte-identical to the gate
 * the caller held the token for.</p>
 */
public record MaintenanceSuspensionResponse(
        boolean suspended,
        String suspensionId,
        Instant suspendedAt,
        String reason
) {
}
