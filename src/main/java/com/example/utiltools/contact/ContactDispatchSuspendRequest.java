package com.example.utiltools.contact;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * Body of {@code POST /api/v1/utils/contact/dispatch/suspend} (REQ-01): the operator's reason,
 * 1..200 characters. A missing, blank, oversized or control-character reason is rejected as
 * {@code 400 VALIDATION_ERROR} before the gate is touched, so a refused suspend never closes the
 * gate and never burns an admission.
 */
public record ContactDispatchSuspendRequest(
        @NotBlank(message = "reason is required")
        @Size(max = ContactSubmissionService.MAX_DISPATCH_SUSPENSION_REASON_LENGTH,
                message = "reason must be 1..200 characters")
        @Pattern(regexp = PRINTABLE, message = "reason must be 1..200 printable characters")
        String reason
) {

    /** No ISO control characters (REQ-01): {@code \p{Cntrl}} covers {@code 0x00-0x1F} and {@code 0x7F}. */
    static final String PRINTABLE = "[^\\p{Cntrl}]*";
}
