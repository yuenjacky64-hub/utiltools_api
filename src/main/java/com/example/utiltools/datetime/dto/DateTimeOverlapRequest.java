package com.example.utiltools.datetime.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record DateTimeOverlapRequest(
        @NotBlank(message = "startA is required")
        @Size(max = 256, message = "startA must be at most 256 characters")
        String startA,
        @NotBlank(message = "endA is required")
        @Size(max = 256, message = "endA must be at most 256 characters")
        String endA,
        @NotBlank(message = "startB is required")
        @Size(max = 256, message = "startB must be at most 256 characters")
        String startB,
        @NotBlank(message = "endB is required")
        @Size(max = 256, message = "endB must be at most 256 characters")
        String endB
) {}
