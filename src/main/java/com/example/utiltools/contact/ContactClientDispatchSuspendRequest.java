package com.example.utiltools.contact;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * Body of {@code POST /api/v1/utils/contact/dispatch/clients} (REQ-01): the operator-supplied
 * selector {@code submissionId} the gate is opened through, plus the operator's reason.
 *
 * <p>Both fields are validated before the gate is touched: a missing, blank, oversized or
 * control-character selector or reason is rejected as {@code 400 VALIDATION_ERROR}, so a refused
 * suspend never opens a gate and never burns an admission. The selector is the only client
 * identity the operator names — the normalized client key is resolved server-side and is never an
 * input (A-01).</p>
 */
public record ContactClientDispatchSuspendRequest(
        @NotBlank(message = "submissionId is required")
        @Size(max = ContactSubmissionService.MAX_CLIENT_SELECTOR_ID_LENGTH,
                message = "submissionId must be 1..64 characters")
        @Pattern(regexp = PRINTABLE, message = "submissionId must be 1..64 printable characters")
        String submissionId,
        @NotBlank(message = "reason is required")
        @Size(max = ContactSubmissionService.MAX_DISPATCH_SUSPENSION_REASON_LENGTH,
                message = "reason must be 1..200 characters")
        @Pattern(regexp = PRINTABLE, message = "reason must be 1..200 printable characters")
        String reason
) {

    /** No ISO control characters (REQ-01): {@code \p{Cntrl}} covers {@code 0x00-0x1F} and {@code 0x7F}. */
    static final String PRINTABLE = "[^\\p{Cntrl}]*";
}
