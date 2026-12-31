package com.example.utiltools.jobs;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * Body of {@code POST /api/v1/utils/jobs/admission-gate/clients} (REQ-01): the operator-supplied
 * selector {@code jobId} the per-client gate is opened through, plus the operator's reason.
 *
 * <p>Both fields are validated before the gate is touched: a missing, blank, oversized or
 * control-character selector or reason is rejected as {@code 400 VALIDATION_ERROR}, so a refused
 * suspend never opens a gate and never burns an admission. The selector is the only client identity
 * the operator names — the normalized client key is resolved server-side under the job registry
 * lock and is never an input (REQ-06).</p>
 */
public record JobClientAdmissionSuspendRequest(
        @NotBlank(message = "jobId is required")
        @Size(max = BatchHashJobService.MAX_CLIENT_GATE_SELECTOR_JOB_ID_LENGTH,
                message = "jobId must be 1..64 printable characters")
        @Pattern(regexp = PRINTABLE, message = "jobId must be 1..64 printable characters")
        String jobId,
        @NotBlank(message = "reason is required")
        @Size(max = BatchHashJobService.MAX_ADMISSION_SUSPENSION_REASON_LENGTH,
                message = "reason must be 1..200 characters")
        @Pattern(regexp = PRINTABLE, message = "reason must be 1..200 printable characters")
        String reason
) {

    /** No ISO control characters (REQ-01): {@code \p{Cntrl}} covers {@code 0x00-0x1F} and {@code 0x7F}. */
    static final String PRINTABLE = "[^\\p{Cntrl}]*";
}
