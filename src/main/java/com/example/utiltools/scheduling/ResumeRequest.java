package com.example.utiltools.scheduling;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * Body of {@code POST /api/v1/utils/maintenance/resume} and
 * {@code POST /api/v1/utils/maintenance/passes/{pass}/resume} (REQ-03): the exact active
 * {@code suspensionId} — the process-wide token on the former route, that pass's own token on the
 * latter. A missing, blank or oversized token is {@code 400 VALIDATION_ERROR}; a well-formed but
 * stale token is {@code 409 PASS_SUSPENSION_CONFLICT} and changes nothing.
 */
public record ResumeRequest(
        @NotBlank(message = "suspensionId is required")
        @Size(max = MaintenancePassGuard.MAX_SUSPENSION_ID_LENGTH,
                message = "suspensionId must be 1..64 characters")
        @Pattern(regexp = PRINTABLE, message = "suspensionId must be 1..64 printable characters")
        String suspensionId
) {

    /** No ISO control characters (REQ-02): {@code \p{Cntrl}} covers {@code 0x00-0x1F} and {@code 0x7F}. */
    static final String PRINTABLE = "[^\\p{Cntrl}]*";
}
