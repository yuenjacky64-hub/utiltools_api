package com.example.utiltools.text.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

/**
 * Request body for {@code POST /api/v1/utils/text/wrap}.
 *
 * <p>{@code text} carries a code-point bound so a value longer than 1000000 <em>code points</em>
 * answers {@code 400 VALIDATION_ERROR} with {@code "text must be at most 1000000 code points"}.
 * The bound is an {@link AssertTrue} over {@link String#codePointCount(int, int)} rather than
 * {@link jakarta.validation.constraints.Size} or {@link Max}: Hibernate Validator's {@code @Max}
 * support for a {@link CharSequence} validates the string as a <em>number</em>, and {@code @Size}
 * counts UTF-16 units, so a 500001-code-point astral string would be refused at 1000002 units even
 * though it is inside the documented code-point budget. The same {@code text} bound is enforced
 * authoritatively in {@code TextService#wrap}, which rejects a text over 1000000 code points with
 * {@code 400 BAD_REQUEST} and journals the attempt as {@code FAILED} when bean validation is
 * bypassed.</p>
 *
 * @param text           the text to reflow; must be non-blank and at most 1000000 code points
 * @param maxLineLength  the maximum code-point count of each emitted line; required, 1..1000000
 * @param breakLongWords required; {@code true} hard-chunks a token longer than {@code maxLineLength}
 *                       at a code-point boundary, {@code false} keeps it intact on its own line; a null
 *                       or absent value answers {@code 400 VALIDATION_ERROR} with
 *                       {@code "breakLongWords is required"}
 */
public record TextWrapRequest(
        @NotBlank(message = "text is required")
        String text,

        @NotNull(message = "maxLineLength is required")
        @Min(value = 1, message = "maxLineLength must be at least 1")
        @Max(value = 1000000, message = "maxLineLength must be at most 1000000")
        Integer maxLineLength,

        @NotNull(message = "breakLongWords is required")
        Boolean breakLongWords
) {

    /**
     * REQ-01: the documented {@code text} bound is <em>code points</em>, not UTF-16 units.
     *
     * <p>Deliberately duplicated in {@code TextService#MAX_WRAP_CODE_POINTS} instead of imported,
     * matching the {@code TextTruncateRequest} / {@code TextService#truncate} split that keeps the DTO
     * layer free of service dependencies.</p>
     */
    private static final int MAX_TEXT_CODE_POINTS = 1_000_000;

    @AssertTrue(message = "text must be at most 1000000 code points")
    @JsonIgnore
    @Schema(hidden = true)
    public boolean isTextWithinCodePointBound() {
        return text == null || text.codePointCount(0, text.length()) <= MAX_TEXT_CODE_POINTS;
    }
}
