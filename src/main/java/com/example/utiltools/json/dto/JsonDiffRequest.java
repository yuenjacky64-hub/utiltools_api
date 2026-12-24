package com.example.utiltools.json.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record JsonDiffRequest(
        @NotBlank(message = "jsonA content is required")
        @Size(max = 1000000, message = "jsonA content must be at most 1000000 characters")
        String jsonA,
        @NotBlank(message = "jsonB content is required")
        @Size(max = 1000000, message = "jsonB content must be at most 1000000 characters")
        String jsonB
) {}
