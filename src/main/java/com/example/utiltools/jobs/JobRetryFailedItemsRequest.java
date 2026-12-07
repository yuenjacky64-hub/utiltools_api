package com.example.utiltools.jobs;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

/**
 * Generation fence carried by {@code POST /api/v1/utils/jobs/{jobId}/retry-failed} (REQ-01): the
 * operator states which failed attempt generation it believes it is rehashing, so a stale operator
 * view left behind by a retry or a rehash can never clear the failed-item evidence of a generation it
 * never observed.
 *
 * <p>{@code expectedAttempt} is required and 1-based, so an absent, {@code null} or non-positive
 * generation is a 400 {@code VALIDATION_ERROR} before the service sees it. The component name is
 * exactly {@code expectedAttempt} - the request body is {@code {"expectedAttempt": 2}} - and there is
 * no other field, no defaulting and no alias.</p>
 */
public record JobRetryFailedItemsRequest(@NotNull @Min(1) Integer expectedAttempt) {
}
