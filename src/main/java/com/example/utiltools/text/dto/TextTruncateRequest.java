package com.example.utiltools.text.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

/**
 * Request body for {@code POST /api/v1/utils/text/truncate}.
 *
 * <p>{@code text} and {@code ellipsis} carry a code-point bound so a value longer than
 * 1000000 respectively 16 <em>code points</em> answers {@code 400 VALIDATION_ERROR} with
 * {@code "text must be at most 1000000 code points"} /
 * {@code "ellipsis must be at most 16 code points"}. Each bound is an {@link AssertTrue} over
 * {@link String#codePointCount(int, int)} rather than {@link jakarta.validation.constraints.Size}
 * or {@link Max}: Hibernate Validator's {@code @Max} support for a {@link CharSequence} validates
 * the string as a <em>number</em> (it would reject {@code "abc"} outright), and {@code @Size}
 * counts UTF-16 units, so a 500001-code-point astral string would be refused at 1000002 units even
 * though it is inside the documented code-point budget. The same {@code text} bound is enforced
 * authoritatively in {@code TextService#truncate}, which rejects a text over 1000000 code points
 * with {@code 400 BAD_REQUEST} and journals the attempt as {@code FAILED} when bean validation is
 * bypassed.</p>
 *
 * @param text         the text to bound; must be non-blank and at most 1000000 code points
 * @param maxLength    the maximum code-point count of the result, ellipsis included; required, 1..1000000
 * @param ellipsis     optional marker appended when truncation happens; {@code null} defaults to "…"
 *                     and an empty value means no marker; at most 16 code points
 * @param wordBoundary required; {@code true} cuts at the last whitespace before the limit,
 *                     {@code false} hard-cuts
 */
public record TextTruncateRequest(
        @NotBlank(message = "text is required")
        String text,

        @NotNull(message = "maxLength is required")
        @Min(value = 1, message = "maxLength must be at least 1")
        @Max(value = 1000000, message = "maxLength must be at most 1000000")
        Integer maxLength,

        String ellipsis,

        @NotNull(message = "wordBoundary is required")
        Boolean wordBoundary
) {

    /**
     * REQ-01/REQ-02: the documented bounds are <em>code points</em>, not UTF-16 units.
     *
     * <p>Deliberately duplicated in {@code TextService#MAX_TRUNCATE_CODE_POINTS} instead of imported,
     * matching the {@code TextDiffRequest} / {@code TextService#diff} split that keeps the DTO layer free
     * of service dependencies; both copies are pinned to this exact boundary by
     * {@code TextTruncateRequestValidationTest}, so a drift on either side fails that test.</p>
     */
    private static final int MAX_TEXT_CODE_POINTS = 1_000_000;

    private static final int MAX_ELLIPSIS_CODE_POINTS = 16;

    @AssertTrue(message = "text must be at most 1000000 code points")
    @JsonIgnore
    @Schema(hidden = true)
    public boolean isTextWithinCodePointBound() {
        return text == null || text.codePointCount(0, text.length()) <= MAX_TEXT_CODE_POINTS;
    }

    @AssertTrue(message = "ellipsis must be at most 16 code points")
    @JsonIgnore
    @Schema(hidden = true)
    public boolean isEllipsisWithinCodePointBound() {
        return ellipsis == null || ellipsis.codePointCount(0, ellipsis.length()) <= MAX_ELLIPSIS_CODE_POINTS;
    }
}
