package com.example.utiltools.datetime.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.List;

public record DateTimeBusinessDaysRequest(
        @NotBlank(message = "input datetime or timestamp is required")
        @Size(max = 256, message = "input must be at most 256 characters")
        String input,
        @Size(max = 64, message = "targetTimeZone must be at most 64 characters")
        String targetTimeZone,
        @NotNull(message = "amount is required")
        @Min(value = -10000, message = "amount must be between -10000 and 10000")
        @Max(value = 10000, message = "amount must be between -10000 and 10000")
        Integer amount,
        @Size(max = 128, message = "customPattern must be at most 128 characters")
        String customPattern,
        @Size(max = 366, message = "holidays must contain at most 366 entries")
        List<String> holidays
) {}
