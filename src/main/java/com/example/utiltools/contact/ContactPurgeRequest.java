package com.example.utiltools.contact;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

/**
 * Generation fence carried by {@code POST /api/v1/utils/contact/submissions/{id}/purge}
 * (REQ-01): the operator states which {@code DEAD_LETTERED} attempt generation it believes it is
 * reclaiming, so a stale generation left behind by a retry or a redrive can never be purged by a
 * mis-clicked operator view.
 *
 * <p>{@code attempt} is required and 1-based, so an absent, {@code null} or non-positive
 * generation is a 400 {@code VALIDATION_ERROR} before the service sees it. The component name is
 * exactly {@code attempt} - the request body is {@code {"attempt": 2}} - mirroring
 * {@link ContactHeartbeatRequest}.</p>
 */
public record ContactPurgeRequest(@NotNull @Min(1) Integer attempt) {
}
