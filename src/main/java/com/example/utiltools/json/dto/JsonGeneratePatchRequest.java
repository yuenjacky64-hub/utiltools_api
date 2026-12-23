package com.example.utiltools.json.dto;

import jakarta.validation.constraints.NotBlank;

/** Two JSON documents to compare: {@code jsonA} is the old side, {@code jsonB} the new side. */
public record JsonGeneratePatchRequest(
        @NotBlank(message = "jsonA is required")
        String jsonA,
        @NotBlank(message = "jsonB is required")
        String jsonB
) {}
