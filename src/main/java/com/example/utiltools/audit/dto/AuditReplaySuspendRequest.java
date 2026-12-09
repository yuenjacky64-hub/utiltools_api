package com.example.utiltools.audit.dto;

import jakarta.validation.constraints.Size;

/**
 * Body of {@code POST /api/v1/utils/audit/entries/{id}/replay/suspend}.
 *
 * <p>{@code reason} is an optional bounded operator note. There is no other component, so the
 * endpoint can never be fed a stored request or result payload.</p>
 */
public record AuditReplaySuspendRequest(
        @Size(max = 200) String reason
) {}
