package com.example.utiltools.text.dto;

/**
 * One reported match of {@code POST /api/v1/utils/text/matches}: the matched text plus its
 * half-open code-point span in the request's own {@code text}.
 *
 * <p>The span is half-open — {@code startCodePoint} is inclusive, {@code endCodePoint} exclusive —
 * and both are counted in Unicode code points, not UTF-16 units, so a supplementary character counts
 * as one position and a client can slice the original text with them unchanged:
 * {@code value.codePointCount(0, value.length()) == endCodePoint - startCodePoint} for every detail.</p>
 *
 * <p>Zero-width matches are never reported (see {@code TextService.matches}), so {@code value} is
 * never the empty string and {@code endCodePoint} is always greater than {@code startCodePoint}.</p>
 *
 * @param value          the matched text, exactly as it appears in the request's {@code text}
 * @param startCodePoint inclusive start of the match in the request's {@code text}, in code points
 * @param endCodePoint   exclusive end of the match in the request's {@code text}, in code points
 */
public record TextMatchDetail(
        String value,
        int startCodePoint,
        int endCodePoint
) {
}
