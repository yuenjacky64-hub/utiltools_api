package com.example.utiltools.text.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

/**
 * Request body for {@code POST /api/v1/utils/text/pad}.
 *
 * <p>{@code text} carries a code-point bound so a value longer than 1000000 <em>code points</em>
 * answers {@code 400 VALIDATION_ERROR} with {@code "text must be at most 1000000 code points"}.
 * The bound is an {@link AssertTrue} over {@link String#codePointCount(int, int)} rather than
 * {@link jakarta.validation.constraints.Size} or {@link Max}, exactly as in {@link TextWrapRequest}
 * and {@link TextLinesRequest}: {@code @Size} counts UTF-16 units, so a 500001-code-point astral
 * string would be refused at 1000002 units even though it is inside the documented code-point
 * budget. The same bound is enforced authoritatively in {@code TextService#pad}.</p>
 *
 * <p>{@code padCharacter} is the only new validator in the text utility: it must be exactly one
 * <em>well-formed</em> Unicode code point, so {@code ""}, a multi-code-point value such as
 * {@code "ab"} and a lone surrogate such as {@code "\uD83D"} all answer
 * {@code 400 VALIDATION_ERROR} with {@code "padCharacter must be exactly one code point"}. A lone
 * surrogate is reachable: JSON allows {@code "\ud83d"} and {@code codePointCount} reports 1 for it,
 * yet no well-formed UTF-8 encoding exists for it.</p>
 *
 * @param text         the text to align; must be non-blank and at most 1000000 code points
 * @param targetLength the code-point width to align {@code text} to; required, 1..1000000
 * @param alignment    one of {@code LEFT}, {@code RIGHT} or {@code CENTER}, matched
 *                     case-insensitively on the wire and echoed upper-cased in the response
 * @param padCharacter the character used for padding; optional, defaults to U+0020, and must be
 *                     exactly one Unicode code point when present
 */
public record TextPadRequest(
        @NotBlank(message = "text is required")
        String text,

        @NotNull(message = "targetLength is required")
        @Min(value = 1, message = "targetLength must be between 1 and 1000000")
        @Max(value = 1000000, message = "targetLength must be between 1 and 1000000")
        Integer targetLength,

        @NotBlank(message = "alignment is required")
        @Pattern(regexp = "(?i)^(LEFT|RIGHT|CENTER)$",
                message = "Supported alignments: LEFT, RIGHT, CENTER")
        String alignment,

        @Schema(defaultValue = " ")
        String padCharacter
) {

    /**
     * REQ-02: the documented {@code text} bound is <em>code points</em>, not UTF-16 units.
     *
     * <p>Deliberately duplicated in {@code TextService#MAX_TEXT_PAD_CODE_POINTS} instead of
     * imported, matching the {@link TextLinesRequest} / {@code TextService#lines} split that keeps
     * the DTO layer free of service dependencies.</p>
     */
    private static final int MAX_TEXT_CODE_POINTS = 1_000_000;

    @AssertTrue(message = "text must be at most 1000000 code points")
    @JsonIgnore
    @Schema(hidden = true)
    public boolean isTextWithinCodePointBound() {
        return text == null || text.codePointCount(0, text.length()) <= MAX_TEXT_CODE_POINTS;
    }

    /**
     * REQ-02: {@code padCharacter} is optional (a {@code null} value means the U+0020 default), but
     * when present it must be exactly one well-formed Unicode code point.
     *
     * <p>A two-unit value passes only when the pair really is a surrogate pair, so {@code "\uD83D"}
     * (lone high surrogate) and {@code "\uDE42"} (lone low surrogate) are refused; a one-unit value
     * passes only when it is not a surrogate at all.</p>
     */
    @AssertTrue(message = "padCharacter must be exactly one code point")
    @JsonIgnore
    @Schema(hidden = true)
    public boolean isPadCharacterSingleCodePoint() {
        if (padCharacter == null) {
            return true;
        }
        if (padCharacter.codePointCount(0, padCharacter.length()) != 1) {
            return false;
        }
        if (padCharacter.length() == 1) {
            return !Character.isSurrogate(padCharacter.charAt(0));
        }
        return Character.isSurrogatePair(padCharacter.charAt(0), padCharacter.charAt(1));
    }
}
