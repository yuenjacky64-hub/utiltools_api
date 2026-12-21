package com.example.utiltools.resilience;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

/**
 * Body of {@code POST /api/v1/utils/resilience/reset}.
 *
 * <p>The operator states what it observed for the fingerprint named by the
 * {@link Fingerprints#HEADER} header: the machine must be {@code OPEN} and carry exactly
 * {@code expectedConsecutiveFailures} consecutive failures. Both components are required, so a
 * malformed body is a {@code 400 VALIDATION_ERROR} and a stale observation is a
 * {@code 409 PASS_RESET_CONFLICT}. There is no other component — no free text, no target state
 * other than {@code OPEN} — so the endpoint can never be fed an arbitrary message or transition.</p>
 *
 * <p>{@code expectedState} is a {@code String} rather than the enum so an unknown token is a
 * {@code 400 VALIDATION_ERROR} from bean validation instead of a Jackson deserialisation failure.</p>
 */
@Schema(name = "FingerprintResetRequest",
        description = "Operator expectation for resetting one quarantined fingerprint")
public record FingerprintResetRequest(
        @Schema(description = "State the operator observed; must be OPEN", example = "OPEN")
        @NotNull(message = "expectedState must be OPEN")
        @Pattern(regexp = "OPEN", message = "expectedState must be OPEN")
        String expectedState,

        @Schema(description = "Positive consecutive-failure count the operator observed", example = "5")
        @NotNull @Min(1) Integer expectedConsecutiveFailures
) {
}
