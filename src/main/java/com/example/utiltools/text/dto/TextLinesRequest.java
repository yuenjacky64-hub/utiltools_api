package com.example.utiltools.text.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

/**
 * Request body for {@code POST /api/v1/utils/text/lines}.
 *
 * <p>{@code text} carries a code-point bound so a value longer than 1000000 <em>code points</em>
 * answers {@code 400 VALIDATION_ERROR} with {@code "text must be at most 1000000 code points"}.
 * The bound is an {@link AssertTrue} over {@link String#codePointCount(int, int)} rather than
 * {@link jakarta.validation.constraints.Size} or {@code @Max}, exactly as in {@link TextWrapRequest}:
 * {@code @Size} counts UTF-16 units, so a 500001-code-point astral string would be refused at
 * 1000002 units even though it is inside the documented code-point budget. The same bound is
 * enforced authoritatively in {@code TextService#lines}, which journals the rejected attempt as
 * {@code FAILED} when bean validation is bypassed.</p>
 *
 * <p>The joined <em>result</em> is bounded separately, in UTF-16 units, at 1000000 characters
 * ({@code TextService#MAX_RESULT_CHARS}); that bound is reachable, because 600000 astral code
 * points pass the code-point budget above yet join to 1200000 characters and answer
 * {@code 400 BAD_REQUEST}. Astral-heavy input can therefore be refused while inside the
 * code-point budget.</p>
 *
 * @param text          the text block to operate on; must be non-blank and at most 1000000 code points
 * @param operation     one of {@code TRIM, REMOVE_EMPTY, DEDUPE, SORT_ASC, SORT_DESC}; a
 *                      case-sensitive token on the wire, echoed upper-cased
 * @param caseSensitive required; {@code true} compares lines exactly, {@code false} compares their
 *                      {@code Locale.ROOT}-lowercased form for {@code DEDUPE}, {@code SORT_ASC} and
 *                      {@code SORT_DESC}; a null or absent value answers
 *                      {@code 400 VALIDATION_ERROR} with {@code "caseSensitive is required"}
 */
public record TextLinesRequest(
        @NotBlank(message = "text is required")
        String text,

        @NotBlank(message = "operation is required")
        @Pattern(regexp = "\\b(TRIM|REMOVE_EMPTY|DEDUPE|SORT_ASC|SORT_DESC)\\b",
                message = "Supported operations: TRIM, REMOVE_EMPTY, DEDUPE, SORT_ASC, SORT_DESC")
        String operation,

        @NotNull(message = "caseSensitive is required")
        Boolean caseSensitive
) {

    /**
     * REQ-01: the documented {@code text} bound is <em>code points</em>, not UTF-16 units.
     *
     * <p>Deliberately duplicated in {@code TextService#MAX_TEXT_LINES_CODE_POINTS} instead of
     * imported, matching the {@link TextWrapRequest} / {@code TextService#wrap} split that keeps the
     * DTO layer free of service dependencies.</p>
     */
    private static final int MAX_TEXT_CODE_POINTS = 1_000_000;

    @AssertTrue(message = "text must be at most 1000000 code points")
    @JsonIgnore
    @Schema(hidden = true)
    public boolean isTextWithinCodePointBound() {
        return text == null || text.codePointCount(0, text.length()) <= MAX_TEXT_CODE_POINTS;
    }
}
