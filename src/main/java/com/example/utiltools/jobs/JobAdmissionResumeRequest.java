package com.example.utiltools.jobs;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * Body of {@code POST /api/v1/utils/jobs/admission-gate/resume} (REQ-01): the release token handed
 * out by {@code POST /suspend}. A missing, blank, oversized or control-character token is rejected
 * as {@code 400 VALIDATION_ERROR} before the gate is touched; a well-formed but stale or foreign
 * token answers {@code 409 JOB_ADMISSION_GATE_CONFLICT} with {@code details.kind = TOKEN_MISMATCH}
 * and mutates nothing.
 */
public record JobAdmissionResumeRequest(
        @NotBlank(message = "suspensionId is required")
        @Size(max = BatchHashJobService.MAX_ADMISSION_SUSPENSION_ID_LENGTH,
                message = "suspensionId must be 1..64 characters")
        @Pattern(regexp = PRINTABLE, message = "suspensionId must be 1..64 printable characters")
        String suspensionId
) {

    /** No ISO control characters (REQ-01): {@code \p{Cntrl}} covers {@code 0x00-0x1F} and {@code 0x7F}. */
    static final String PRINTABLE = "[^\\p{Cntrl}]*";
}
