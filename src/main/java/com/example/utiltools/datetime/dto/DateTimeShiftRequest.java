package com.example.utiltools.datetime.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public record DateTimeShiftRequest(
        @NotBlank(message = "input datetime or timestamp is required")
        @Size(max = 256, message = "input must be at most 256 characters")
        String input,
        @Size(max = 64, message = "targetTimeZone must be at most 64 characters")
        String targetTimeZone,
        @NotNull(message = "amount is required")
        Long amount,
        @NotBlank(message = "unit is required")
        @Pattern(regexp = "(?i)YEARS|MONTHS|WEEKS|DAYS|HOURS|MINUTES|SECONDS",
                 message = "unit must be one of YEARS, MONTHS, WEEKS, DAYS, HOURS, MINUTES, SECONDS")
        String unit,
        @Size(max = 128, message = "customPattern must be at most 128 characters")
        String customPattern
) {

    @AssertTrue(message = "amount must not be zero")
    @JsonIgnore
    @Schema(hidden = true)
    public boolean isAmountNonZero() {
        return amount == null || amount != 0L;
    }
}
