package com.example.utiltools.json.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record JsonMergePatchRequest(
        @NotBlank(message = "json content is required")
        @Size(max = 1000000, message = "json content must be at most 1000000 characters")
        String json,
        @NotBlank(message = "patch content is required")
        @Size(max = 1000000, message = "patch content must be at most 1000000 characters")
        String patch
) {}
