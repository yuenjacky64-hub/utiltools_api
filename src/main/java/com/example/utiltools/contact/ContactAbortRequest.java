package com.example.utiltools.contact;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * Body of {@code POST /api/v1/utils/contact/submissions/{id}/abort} (REQ-01): the operator states
 * the in-flight attempt generation it believes it is quarantining ({@code attempt}, required and
 * 1-based) and why ({@code reason}, 1..200 printable non-control characters).
 *
 * <p>The {@code attempt} component is the generation fence: a stale operator view can never
 * quarantine a newer attempt, because the service refuses any request whose {@code attempt} does
 * not equal the row's current attempt with {@code 409 CONTACT_TRANSITION_CONFLICT}. A missing,
 * {@code null} or non-positive generation, or a missing, blank, oversize or control-character
 * reason, is a {@code 400 VALIDATION_ERROR} before the service is entered, so a refused abort
 * mutates no row, counter, lane entry, journal entry or abort record (T-AB-6).</p>
 *
 * <p>The body is exactly {@code {"attempt": 2, "reason": "worker wedged"}}; the component names
 * mirror {@link ContactHeartbeatRequest} and {@link ContactDispatchSuspendRequest}, whose
 * {@code reason} pattern is copied verbatim here.</p>
 */
public record ContactAbortRequest(
        @NotNull(message = "attempt is required")
        @Min(value = 1, message = "attempt must be 1 or greater")
        Integer attempt,
        @NotBlank(message = "reason is required")
        @Size(max = ContactSubmissionService.MAX_ABORT_REASON_LENGTH,
                message = "reason must be 1..200 characters")
        @Pattern(regexp = PRINTABLE, message = "reason must be 1..200 printable characters")
        String reason
) {

    /** No ISO control characters (REQ-01): {@code \p{Cntrl}} covers {@code 0x00-0x1F} and {@code 0x7F}. */
    static final String PRINTABLE = "[^\\p{Cntrl}]*";
}
