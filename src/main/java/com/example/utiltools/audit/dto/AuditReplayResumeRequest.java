package com.example.utiltools.audit.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * Body of {@code POST /api/v1/utils/audit/entries/{id}/replay/resume}.
 *
 * <p>{@code suspensionId} is the fence token minted by the corresponding
 * {@code AUDIT_REPLAY_SUSPEND} journal entry; it is required (a blank value is a
 * {@code 400 VALIDATION_ERROR}) and bounded to 64 characters. {@code reason} is an optional
 * bounded operator note. There is no other component, so the endpoint can never be fed a
 * stored request or result payload.</p>
 */
public record AuditReplayResumeRequest(
        @NotBlank @Size(max = 64) String suspensionId,
        @Size(max = 200) String reason
) {}
