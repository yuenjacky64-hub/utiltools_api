package com.example.utiltools.contact;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

/**
 * Body of {@code POST /api/v1/utils/contact/submissions/{id}/resume} (REQ-03): the operator states
 * the paused attempt generation it is releasing {@code {"attempt": 1}}.
 *
 * <p>The {@code attempt} component is the generation fence: a resume never spends an attempt, so a
 * stale operator view can never resume a newer attempt — a request whose {@code attempt} does not
 * equal the row's current attempt is refused with {@code 409 CONTACT_TRANSITION_CONFLICT} and
 * restores a byte-identical {@code PAUSED} snapshot (INV-PA-6). A missing, {@code null} or
 * non-positive generation is a {@code 400 VALIDATION_ERROR} before the service is entered.</p>
 */
public record ContactResumeRequest(
        @NotNull(message = "attempt is required")
        @Min(value = 1, message = "attempt must be 1 or greater")
        Integer attempt
) {
}
