package com.example.utiltools.scheduling;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * Body of {@code POST /api/v1/utils/maintenance/suspend} and
 * {@code POST /api/v1/utils/maintenance/passes/{pass}/suspend} (REQ-02): the operator's reason,
 * 1..200 characters. A missing, blank or oversized reason is rejected as {@code 400 VALIDATION_ERROR}
 * before the guard is touched, so a refused suspend never changes the process-wide gate or any
 * per-pass gate.
 */
public record SuspendRequest(
        @NotBlank(message = "reason is required")
        @Size(max = MaintenancePassGuard.MAX_REASON_LENGTH,
                message = "reason must be 1..200 characters")
        @Pattern(regexp = PRINTABLE, message = "reason must be 1..200 printable characters")
        String reason
) {

    /** No ISO control characters (REQ-02): {@code \p{Cntrl}} covers {@code 0x00-0x1F} and {@code 0x7F}. */
    static final String PRINTABLE = "[^\\p{Cntrl}]*";
}
