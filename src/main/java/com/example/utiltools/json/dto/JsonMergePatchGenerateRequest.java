package com.example.utiltools.json.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** Two JSON documents to compare: {@code jsonA} is the old side, {@code jsonB} the new side. */
public record JsonMergePatchGenerateRequest(
        @NotBlank(message = "jsonA is required")
        @Size(max = 1000000, message = "jsonA content must be at most 1000000 characters")
        String jsonA,
        @NotBlank(message = "jsonB is required")
        @Size(max = 1000000, message = "jsonB content must be at most 1000000 characters")
        String jsonB
) {}
