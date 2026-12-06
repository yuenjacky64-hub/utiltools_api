package com.example.utiltools.text.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * Request body for {@code POST /api/v1/utils/text/matches}.
 *
 * <p>Every bound here is bean validation, so a violation is answered {@code 400 VALIDATION_ERROR}
 * while MVC resolves {@code @Valid} and is <em>not</em> journalled. A pattern that is well formed but
 * does not compile, and an exhausted regex budget, are raised by {@code TextService.matches} instead:
 * they answer {@code 400 BAD_REQUEST} / {@code 422 REGEX_TIMEOUT} and <em>are</em> journalled as a
 * {@code FAILED} {@code TEXT_REGEX_MATCHES} entry.</p>
 *
 * @param text            the text to search; must be non-blank and at most 100000 characters
 * @param pattern         the regular expression whose matches are reported; must be non-blank and at
 *                        most 512 characters
 * @param caseInsensitive optional; {@code true} compiles the pattern with
 *                        {@link java.util.regex.Pattern#CASE_INSENSITIVE} and
 *                        {@link java.util.regex.Pattern#UNICODE_CASE}, so matching is case-insensitive
 *                        and Unicode-aware. Absent or {@code false} means case-sensitive matching;
 *                        the request text is never rewritten, so the reported offsets always index the
 *                        caller's own text
 * @param limit           optional; the maximum number of matches to report, {@code 1}..{@code 1000}.
 *                        Absent or {@code null} means {@code 100}. The scan always runs to the end of
 *                        the text, so {@code totalMatches} is complete even when the report is
 *                        truncated
 * @param timeoutMs       optional; the wall-clock budget in milliseconds for the regex evaluation,
 *                        {@code 0}..{@code 60000}. Absent, {@code null} and {@code 0} all mean no
 *                        per-request override, i.e. the configured
 *                        {@code utiltools.text.regex-timeout-ms} budget applies. A positive value may
 *                        only <em>tighten</em> that budget — it is clamped to the configured ceiling —
 *                        and an exhausted budget answers {@code 422 REGEX_TIMEOUT} with
 *                        {@code details.timeoutMs} set to the budget that actually applied
 */
public record TextMatchRequest(
        @NotBlank(message = "text is required")
        @Size(max = 100000, message = "text must be at most 100000 characters")
        String text,

        @NotBlank(message = "pattern is required")
        @Size(max = 512, message = "pattern must be at most 512 characters")
        String pattern,

        Boolean caseInsensitive,

        @Min(value = 1, message = "limit must be at least 1")
        @Max(value = 1000, message = "limit must be at most 1000")
        Integer limit,

        @Min(value = 0, message = "timeoutMs must be at least 0")
        @Max(value = 60000, message = "timeoutMs must be at most 60000")
        Integer timeoutMs
) {
}
