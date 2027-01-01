package com.example.utiltools.contact;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * Body of {@code POST /api/v1/utils/contact/submissions/{id}/deadline/extend} (REQ-01): the
 * operator states the failed generation it believes it is reviving ({@code attempt}, required and
 * 1-based), how far the total-life bound moves ({@code extensionSeconds}, 1..3600) and why
 * ({@code reason}, 1..200 printable non-control characters).
 *
 * <p>The {@code attempt} component is the generation fence: a stale operator view can never
 * revive a newer attempt, because the service refuses any request whose {@code attempt} does not
 * equal the row's current attempt with {@code 409 CONTACT_TRANSITION_CONFLICT}. A missing,
 * {@code null} or non-positive generation, a missing or out-of-range extension, or a missing,
 * blank, oversize or control-character reason, is a {@code 400 VALIDATION_ERROR} before the
 * service is entered, so a refused extension mutates no row, counter, lane entry, journal entry
 * or extension record (T-EX-3).</p>
 *
 * <p>The body is exactly {@code {"attempt": 1, "extensionSeconds": 60, "reason": "venue
 * re-opened"}}; the component names mirror {@link ContactHeartbeatRequest} and
 * {@link ContactAbortRequest}, whose {@code reason} pattern is copied verbatim here.</p>
 */
public record ContactDeadlineExtendRequest(
        @NotNull(message = "attempt is required")
        @Min(value = 1, message = "attempt must be 1 or greater")
        Integer attempt,
        @NotNull(message = "extensionSeconds is required")
        @Min(value = 1, message = "extensionSeconds must be 1 or greater")
        @Max(value = ContactSubmissionService.MAX_DEADLINE_SECONDS,
                message = "extensionSeconds must be 3600 or less")
        Integer extensionSeconds,
        @NotBlank(message = "reason is required")
        @Size(max = ContactSubmissionService.MAX_DEADLINE_EXTENSION_REASON_LENGTH,
                message = "reason must be 1..200 characters")
        @Pattern(regexp = PRINTABLE, message = "reason must be 1..200 printable characters")
        String reason
) {

    /** No ISO control characters (REQ-01): {@code \p{Cntrl}} covers {@code 0x00-0x1F} and {@code 0x7F}. */
    static final String PRINTABLE = "[^\\p{Cntrl}]*";
}
