package com.example.utiltools.contact;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * Body of {@code POST /api/v1/utils/contact/submissions/{id}/pause} (REQ-02): the operator states
 * the pre-dispatch attempt generation it believes it is holding ({@code attempt}, required and
 * 1-based) and why ({@code reason}, 1..200 printable non-control characters).
 *
 * <p>The {@code attempt} component is the generation fence: a stale operator view can never pause a
 * newer attempt, because the service refuses any request whose {@code attempt} does not equal the
 * row's current attempt with {@code 409 CONTACT_TRANSITION_CONFLICT}. A missing, {@code null} or
 * non-positive generation, or a missing, blank, oversize or control-character reason, is a
 * {@code 400 VALIDATION_ERROR} before the service is entered, so a refused pause mutates no row,
 * counter, lane entry, dispatch epoch or journal entry (INV-PA-6).</p>
 *
 * <p>The body is exactly {@code {"attempt": 1, "reason": "waiting on the mail relay"}}; the component
 * names and the {@code reason} pattern mirror {@link ContactAbortRequest} verbatim.</p>
 */
public record ContactPauseRequest(
        @NotNull(message = "attempt is required")
        @Min(value = 1, message = "attempt must be 1 or greater")
        Integer attempt,
        @NotBlank(message = "reason is required")
        @Size(max = ContactSubmissionService.MAX_PAUSE_REASON_LENGTH,
                message = "reason must be 1..200 characters")
        @Pattern(regexp = ContactAbortRequest.PRINTABLE,
                message = "reason must be 1..200 printable characters")
        String reason
) {
}
