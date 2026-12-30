package com.example.utiltools.contact;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * Body of {@code POST /api/v1/utils/contact/dispatch/resume} (REQ-01): the exact active
 * {@code suspensionId}. A missing, blank or oversized token is {@code 400 VALIDATION_ERROR}; a
 * well-formed but stale or unknown token is {@code 409 CONTACT_DISPATCH_GATE_CONFLICT} and changes
 * nothing.
 */
public record ContactDispatchResumeRequest(
        @NotBlank(message = "suspensionId is required")
        @Size(max = ContactSubmissionService.MAX_DISPATCH_SUSPENSION_ID_LENGTH,
                message = "suspensionId must be 1..64 characters")
        @Pattern(regexp = PRINTABLE, message = "suspensionId must be 1..64 printable characters")
        String suspensionId
) {

    /** No ISO control characters (REQ-01): {@code \p{Cntrl}} covers {@code 0x00-0x1F} and {@code 0x7F}. */
    static final String PRINTABLE = "[^\\p{Cntrl}]*";
}
