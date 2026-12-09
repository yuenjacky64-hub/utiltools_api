package com.example.utiltools.audit.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * Body of {@code POST /api/v1/utils/audit/entries/{id}/replay/suspend}.
 *
 * <p>{@code reason} is a required bounded operator note (non-blank, at most 200 characters).
 * There is no other component, so the endpoint can never be fed a stored request or result
 * payload.</p>
 */
public record AuditReplaySuspendRequest(
        @NotNull @NotBlank @Size(max = 200) String reason
) {}
