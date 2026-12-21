package com.example.utiltools.text.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * Request body for {@code POST /api/v1/utils/text/replace}.
 *
 * @param text            the text to search; must be non-blank and at most 100000 characters
 * @param pattern         the literal or regular-expression pattern; must be non-blank and at most 512 characters
 * @param replacement     the replacement string; must be present and at most 100000 characters
 * @param all             {@code true} (default when absent) replaces every match, {@code false} only the first
 * @param literal         {@code true} quotes the pattern and the replacement so both match/insert verbatim
 * @param caseInsensitive {@code true} compiles the pattern with {@link java.util.regex.Pattern#CASE_INSENSITIVE}
 * @param timeoutMs       optional; the wall-clock budget in milliseconds for the regex evaluation,
 *                        {@code 0}..{@code 60000}. Absent, {@code null} and {@code 0} all mean no
 *                        per-request override, i.e. the configured
 *                        {@code utiltools.text.regex-timeout-ms} budget applies. A positive value may
 *                        only <em>tighten</em> that budget — it is clamped to the configured ceiling —
 *                        and an exhausted budget answers {@code 422 REGEX_TIMEOUT} with
 *                        {@code details.timeoutMs} set to the budget that actually applied
 */
public record TextReplaceRequest(
        @NotBlank(message = "text is required")
        @Size(max = 100000, message = "text must be at most 100000 characters")
        String text,

        @NotBlank(message = "pattern is required")
        @Size(max = 512, message = "pattern must be at most 512 characters")
        String pattern,

        @NotNull(message = "replacement is required")
        @Size(max = 100000, message = "replacement must be at most 100000 characters")
        String replacement,

        Boolean all,
        Boolean literal,
        Boolean caseInsensitive,

        @Min(value = 0, message = "timeoutMs must be at least 0")
        @Max(value = 60000, message = "timeoutMs must be at most 60000")
        Integer timeoutMs
) {}
