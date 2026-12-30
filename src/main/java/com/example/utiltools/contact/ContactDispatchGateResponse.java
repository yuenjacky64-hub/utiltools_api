package com.example.utiltools.contact;

import java.time.Instant;

/**
 * Snapshot of the process-wide contact dispatch suspension gate (REQ-01), returned by
 * {@code GET /api/v1/utils/contact/dispatch} and by both gate moves ({@code POST /suspend} /
 * {@code POST /resume}).
 *
 * <p>A closed gate reports {@code suspended = true} with the release token, the opening instant
 * and the operator reason. {@code POST /resume} echoes the released interval exactly once with
 * {@code suspended = false}; the token is then dropped, so a later {@code GET} reports
 * {@code suspended = false} with all three components {@code null} and a replayed token can only
 * ever answer {@code 409 CONTACT_DISPATCH_GATE_CONFLICT}.</p>
 *
 * @param suspended     whether new contact dispatch admissions are currently refused
 * @param suspensionId  the release token while suspended or on the resume echo, {@code null} on a
 *                      released {@code GET}
 * @param suspendedAt   when the suspension was opened, {@code null} on a released {@code GET}
 * @param reason        the operator's bounded reason, {@code null} on a released {@code GET}
 */
public record ContactDispatchGateResponse(
        boolean suspended,
        String suspensionId,
        Instant suspendedAt,
        String reason
) {
}
