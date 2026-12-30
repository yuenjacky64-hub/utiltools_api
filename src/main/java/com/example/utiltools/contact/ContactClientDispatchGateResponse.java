package com.example.utiltools.contact;

import java.time.Instant;

/**
 * Snapshot of one per-client contact dispatch suspension gate (REQ-01), returned by
 * {@code POST /api/v1/utils/contact/dispatch/clients},
 * {@code GET /api/v1/utils/contact/dispatch/clients} and
 * {@code POST /api/v1/utils/contact/dispatch/clients/{suspensionId}/resume}.
 *
 * <p>A live gate reports {@code suspended = true} with the opaque release token, the selector
 * {@code submissionId} it was opened through, the opening instant and the operator reason. The
 * resume echo reports {@code suspended = false} once; the token is then dropped, so a replayed
 * token can only ever answer {@code 409 CONTACT_DISPATCH_GATE_CONFLICT} (REQ-02).</p>
 *
 * <p>No component is a normalized client key and none is derived from it (A-01): the gate is
 * addressed in and out only by the opaque token and the operator-supplied selector.</p>
 *
 * @param suspended    whether new admissions for this client are currently refused
 * @param suspensionId the opaque release token, echoed once with {@code suspended = false}
 * @param submissionId the operator-supplied selector submission id; never a client key
 * @param suspendedAt  when the gate was opened
 * @param reason       the operator's bounded reason
 */
public record ContactClientDispatchGateResponse(
        boolean suspended,
        String suspensionId,
        String submissionId,
        Instant suspendedAt,
        String reason
) {
}
