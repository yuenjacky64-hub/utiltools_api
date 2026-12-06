package com.example.utiltools.scheduling;

import com.example.utiltools.resilience.CircuitState;
import com.fasterxml.jackson.annotation.JsonIgnore;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

/**
 * Body of {@code POST /api/v1/utils/maintenance/passes/{pass}/reset} (REQ-04).
 *
 * <p>The operator states what it observed: the pass must be {@code OPEN} and carry exactly
 * {@code expectedConsecutiveFailures} consecutive failures. Both components are required, so a
 * malformed body is a {@code 400 VALIDATION_ERROR} and a stale observation is a
 * {@code 409 PASS_RESET_CONFLICT}. There is no other component — no free text, no attempt payload
 * and no target state other than {@code OPEN} — so the endpoint can never be fed an arbitrary
 * message or an arbitrary transition.</p>
 */
@Schema(name = "MaintenancePassResetRequest",
        description = "Operator expectation for resetting one quarantined maintenance pass")
public record PassResetRequest(
        @Schema(description = "State the operator observed; must be OPEN", example = "OPEN")
        @NotNull CircuitState expectedState,

        @Schema(description = "Positive consecutive-failure count the operator observed", example = "3")
        @NotNull @Min(1) Integer expectedConsecutiveFailures
) {

    /** {@code expectedState} is validated here so a non-{@code OPEN} value is a 400, not a 409. */
    @JsonIgnore
    @AssertTrue(message = "expectedState must be OPEN")
    public boolean isExpectedStateOpen() {
        return expectedState == CircuitState.OPEN;
    }
}
