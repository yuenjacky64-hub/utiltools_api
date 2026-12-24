package com.example.utiltools.json.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record JsonValidateRequest(
        @NotBlank(message = "json string is required")
        @Size(max = 1000000, message = "json string must be at most 1000000 characters")
        String json
) {}
