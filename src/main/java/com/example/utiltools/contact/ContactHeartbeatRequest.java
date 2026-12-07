package com.example.utiltools.contact;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

/**
 * Generation fence carried by {@code POST /api/v1/utils/contact/submissions/{id}/heartbeat}
 * (REQ-01): the caller states which attempt generation it believes it is renewing, so a late
 * heartbeat from a superseded attempt cannot extend the current attempt's execution lease.
 *
 * <p>{@code attempt} is required and 1-based, so an absent, {@code null} or non-positive
 * generation is a 400 {@code VALIDATION_ERROR} before the service sees it (T-6). The component
 * name is exactly {@code attempt} - the request body is {@code {"attempt": 2}}.</p>
 */
public record ContactHeartbeatRequest(@NotNull @Min(1) Integer attempt) {
}
