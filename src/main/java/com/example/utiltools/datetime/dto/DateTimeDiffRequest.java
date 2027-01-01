package com.example.utiltools.datetime.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record DateTimeDiffRequest(
        @NotBlank(message = "start datetime is required")
        @Size(max = 256, message = "start must be at most 256 characters")
        String start,
        @NotBlank(message = "end datetime is required")
        @Size(max = 256, message = "end must be at most 256 characters")
        String end
) {}
