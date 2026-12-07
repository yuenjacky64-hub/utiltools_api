package com.example.utiltools.audit.dto;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * Body of {@code POST /api/v1/utils/audit/entries/{id}/replay/reset}.
 *
 * <p>{@code expectedExhaustionCount} is the operator's observed replay-lease exhaustion count and
 * is the reset fence: it is required (a missing value is a {@code 400 VALIDATION_ERROR}) and must be
 * at least 1, so a caller can only clear a quarantine it has actually seen. A stale value is a
 * {@code 409 REPLAY_CONFLICT} from the journal, never a silent reset. {@code reason} is an optional
 * bounded operator note. There is no other component, so the endpoint can never be fed a stored
 * request or result payload.</p>
 */
public record AuditReplayQuarantineResetRequest(
        @NotNull @Min(1) Integer expectedExhaustionCount,
        @Size(max = 200) String reason
) {}
