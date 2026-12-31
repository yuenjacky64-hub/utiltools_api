package com.example.utiltools.jobs;

import java.time.Instant;

/**
 * Snapshot of one per-client batch-hash job admission suspension gate (REQ-01), returned by
 * {@code POST /api/v1/utils/jobs/admission-gate/clients},
 * {@code GET /api/v1/utils/jobs/admission-gate/clients} and
 * {@code POST /api/v1/utils/jobs/admission-gate/clients/{suspensionId}/resume}.
 *
 * <p>A live gate reports {@code suspended = true} with the opaque release token, the selector
 * {@code jobId} it was opened through, the opening instant and the operator reason. The resume echo
 * reports {@code suspended = false} once; the token is then dropped, so a replayed token can only
 * ever answer {@code 409 JOB_ADMISSION_GATE_CONFLICT} (REQ-02).</p>
 *
 * <p>No component is a normalized client key and none is derived from it (REQ-06): the gate is
 * addressed in and out only by the opaque token and the operator-supplied selector.</p>
 *
 * @param suspended    whether new admissions for this client are currently refused
 * @param suspensionId the opaque release token, echoed once with {@code suspended = false}
 * @param jobId        the operator-supplied selector job id; never a client key
 * @param suspendedAt  when the gate was opened
 * @param reason       the operator's bounded reason
 */
public record JobClientAdmissionGateResponse(
        boolean suspended,
        String suspensionId,
        String jobId,
        Instant suspendedAt,
        String reason
) {
}
