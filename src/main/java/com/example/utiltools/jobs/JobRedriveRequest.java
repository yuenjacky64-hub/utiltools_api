package com.example.utiltools.jobs;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

/**
 * Generation fence carried by {@code POST /api/v1/utils/jobs/{jobId}/redrive} (REQ-02): the operator
 * states which exhausted attempt generation it is redriving, so a stale operator view can never
 * extend the attempt budget of a job that has moved on (or was redriven by another operator) since
 * the view was taken.
 *
 * <p>{@code expectedAttempt} is required and 1-based, so an absent, {@code null} or non-positive
 * generation is a 400 {@code VALIDATION_ERROR} before the service sees it. The component name is
 * exactly {@code expectedAttempt} - the request body is {@code {"expectedAttempt": 3}} - and there
 * is no other field, no defaulting and no alias.</p>
 */
public record JobRedriveRequest(@NotNull @Min(1) Integer expectedAttempt) {
}
