package com.example.utiltools.resilience;

import jakarta.validation.constraints.Size;

/**
 * Optional probe payload. Both fields stay optional: a null or blank value falls back to the
 * defaults in {@link ResilienceController}, so no {@code @NotBlank} is declared here. The bounds
 * and messages mirror {@code JsonQueryRequest}.
 */
public record ProbeRequest(
        @Size(max = 1000000, message = "json must be at most 1000000 characters")
        String json,
        @Size(max = 4096, message = "jsonPath must be at most 4096 characters")
        String jsonPath) {}
