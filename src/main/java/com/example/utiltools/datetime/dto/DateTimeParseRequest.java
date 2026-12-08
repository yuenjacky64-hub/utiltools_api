package com.example.utiltools.datetime.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * Custom-pattern parse request. {@code input} is the caller's raw date-time text, parsed with
 * {@code pattern} (a {@code java.time} pattern on the default SMART resolver); a blank or absent
 * {@code timeZone} resolves to UTC and stays authoritative — a pattern that carries its own
 * offset or zone is rejected with a 400 so the request zone is never contradicted.
 */
public record DateTimeParseRequest(
        @NotBlank(message = "input datetime is required")
        @Size(max = 256, message = "input must be at most 256 characters")
        String input,
        @NotBlank(message = "pattern is required")
        @Size(max = 128, message = "pattern must be at most 128 characters")
        String pattern,
        @Size(max = 64, message = "timeZone must be at most 64 characters")
        String timeZone
) {}
