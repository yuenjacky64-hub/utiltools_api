package com.example.utiltools.resilience;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;

/**
 * Result of {@code POST /api/v1/utils/resilience/reset}: the post-transition snapshot of the one
 * fingerprint that was reset, plus the {@link AuditEntry} the breaker wrote.
 *
 * <p>The counters, {@code resetAt}, {@code probeInFlight} and {@code probeLeaseExpiresAt} are the
 * post-reset constants ({@code 0}/{@code 0}/{@code null}/{@code false}/{@code null}), not a re-read
 * of the machine: a concurrent trip between the reset and a re-read can then never make the
 * {@code 200} body disagree with the transition row it returns.</p>
 */
@Schema(name = "FingerprintResetResponse",
        description = "Post-reset snapshot of one fingerprint and the OPERATOR_RESET row it wrote")
public record FingerprintResetResponse(
        @Schema(description = "Fingerprint that was reset", example = "fp-a")
        String fingerprint,

        @Schema(description = "State after the reset", example = "CLOSED")
        CircuitState state,

        @Schema(description = "Consecutive failures after the reset", example = "0")
        int consecutiveFailures,

        @Schema(description = "Consecutive successes after the reset", example = "0")
        int consecutiveSuccesses,

        @Schema(description = "Cooldown deadline after the reset; always null once CLOSED")
        Instant resetAt,

        @Schema(description = "Whether a HALF_OPEN probe lease is still held", example = "false")
        boolean probeInFlight,

        @Schema(description = "HALF_OPEN probe lease deadline after the reset; always null")
        Instant probeLeaseExpiresAt,

        @Schema(description = "The single OPERATOR_RESET transition row written by the breaker")
        AuditEntry transition
) {}
