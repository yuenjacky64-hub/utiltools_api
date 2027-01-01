package com.example.utiltools.audit.dto;

import com.example.utiltools.common.IsoInstant;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.time.format.DateTimeParseException;

/**
 * Body of {@code POST /api/v1/utils/audit/entries/{id}/replay/backoff/reset}.
 *
 * <p>{@code expectedNextRetryAt} is the operator's observed replay backoff deadline and is the reset
 * fence: it is required, bounded and must parse as an ISO-8601 instant ({@link IsoInstant}). A
 * missing, blank or malformed value is a {@code 400 VALIDATION_ERROR} before the controller body
 * runs, so no journal mutation can happen. A stale or already-elapsed fence is a
 * {@code 409 REPLAY_CONFLICT} from the journal, never a silent clear. {@code reason} is an optional
 * bounded operator note. There is no other component, so the endpoint can never be fed a stored
 * request, result or owner payload.</p>
 */
public record AuditReplayBackoffResetRequest(
        @NotBlank @Size(max = 64) @IsoInstant String expectedNextRetryAt,
        @Size(max = 200) String reason
) {

    /**
     * The fence as an {@link Instant}. The text has already been validated by {@link IsoInstant},
     * so this only parses; an unparsable value (a record built outside the MVC binding path) is
     * reported as an {@link IllegalArgumentException}.
     */
    public Instant fence() {
        try {
            return Instant.parse(expectedNextRetryAt);
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("expectedNextRetryAt must be an ISO-8601 instant");
        }
    }
}
