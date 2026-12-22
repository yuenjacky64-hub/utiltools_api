package com.example.utiltools.bulkhead;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.NotNull;

/**
 * Body of {@code POST /api/v1/utils/bulkhead/quarantine/{quarantineId}/reset}.
 *
 * <p>{@code expectedState} is a {@code String} rather than the enum so an unknown token is a
 * {@code 400 VALIDATION_ERROR} from bean validation instead of a Jackson deserialisation failure, and
 * {@code expectedConsecutiveFailures} is a boxed {@code Integer} rather than a primitive {@code int},
 * so an omitted or explicit {@code null} counter is a {@code 400 VALIDATION_ERROR} from bean validation
 * decided before any {@code quarantineId} lookup, while a present counter keeps the reset fenced on the
 * exact value the operator saw.</p>
 *
 * @param expectedState              {@code CLOSED}, {@code OPEN} or {@code HALF_OPEN}: the state the operator believes is live
 * @param expectedConsecutiveFailures the failure counter the operator believes is live; required
 */
public record BulkheadQuarantineResetRequest(
        @NotBlank(message = "expectedState is required")
        @NotNull(message = "expectedState is required")
        @Pattern(regexp = "CLOSED|OPEN|HALF_OPEN",
                message = "expectedState must be one of CLOSED, OPEN, HALF_OPEN")
        String expectedState,

        @NotNull(message = "expectedConsecutiveFailures is required")
        @Min(value = 0, message = "expectedConsecutiveFailures must be >= 0")
        @Max(value = Integer.MAX_VALUE, message = "expectedConsecutiveFailures is out of range")
        Integer expectedConsecutiveFailures
) {
}
