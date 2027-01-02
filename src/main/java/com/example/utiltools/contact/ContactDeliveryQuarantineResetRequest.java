package com.example.utiltools.contact;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * Body of {@code POST /api/v1/utils/contact/submissions/delivery-quarantine/reset} (REQ-06): the
 * operator names the opaque {@code quarantineId} it wants to close ({@code 1..64} printable
 * characters) and why ({@code reason}, {@code 1..200} printable non-control characters).
 *
 * <p>A missing, blank, oversize or control-character field is a {@code 400 VALIDATION_ERROR}
 * before the service is entered, so a malformed body is never used as an existence check over the
 * quarantine map. The {@code reason} pattern is the one {@link ContactAbortRequest} already uses;
 * neither field can carry a client key, and the reason is never persisted or surfaced.</p>
 */
public record ContactDeliveryQuarantineResetRequest(
        @NotBlank(message = "quarantineId is required")
        @Size(max = ContactSubmissionService.MAX_QUARANTINE_ID_LENGTH,
                message = "quarantineId must be 1..64 characters")
        @Pattern(regexp = PRINTABLE, message = "quarantineId must be 1..64 printable characters")
        String quarantineId,
        @NotBlank(message = "reason is required")
        @Size(max = ContactSubmissionService.MAX_QUARANTINE_REASON_LENGTH,
                message = "reason must be 1..200 characters")
        @Pattern(regexp = PRINTABLE, message = "reason must be 1..200 printable characters")
        String reason
) {

    /** No ISO control characters: {@code \p{Cntrl}} covers {@code 0x00-0x1F} and {@code 0x7F}. */
    static final String PRINTABLE = "[^\\p{Cntrl}]*";
}
