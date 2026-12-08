package com.example.utiltools.text.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * Request body for {@code POST /api/v1/utils/text/stats}.
 *
 * @param text the text to analyse; must be non-blank and at most 1000000 characters
 */
public record TextStatsRequest(
        @NotBlank(message = "text is required")
        @Size(max = 1000000, message = "text must be at most 1000000 characters")
        String text
) {}
