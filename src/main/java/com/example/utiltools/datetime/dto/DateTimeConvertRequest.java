package com.example.utiltools.datetime.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public record DateTimeConvertRequest(
        @NotBlank(message = "input datetime or timestamp is required")
        @Size(max = 256, message = "input must be at most 256 characters")
        String input,
        @Size(max = 64, message = "targetTimeZone must be at most 64 characters")
        String targetTimeZone,
        @Size(max = 128, message = "customPattern must be at most 128 characters")
        String customPattern,
        @Pattern(regexp = "(?i)^\\s*(EPOCH_SECONDS|EPOCH_MILLIS|ISO_8601)?\\s*$",
                 message = "inputFormat must be one of EPOCH_SECONDS, EPOCH_MILLIS, ISO_8601")
        @Size(max = 32, message = "inputFormat must be at most 32 characters")
        String inputFormat
) {}
