package com.example.utiltools.text.dto;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * Response payload for {@code POST /api/v1/utils/text/pad}.
 *
 * @param result       the padded text; equal to the requested {@code text} when it already met the
 *                     width, and never longer than 1000000 characters
 * @param alignment    the canonical upper-case form of the requested alignment ({@code LEFT},
 *                     {@code RIGHT} or {@code CENTER})
 * @param paddingAdded the number of pad characters inserted, counted in code points; {@code 0} when
 *                     the text already met {@code targetLength}
 * @param changed      {@code true} exactly when {@code paddingAdded} is greater than 0
 * @param length       the code-point length of {@code result}, which is at least {@code targetLength}
 */
public record TextPadResponse(
        @Schema(description = "the padded text; unchanged when it already met the requested width")
        String result,
        @Schema(description = "canonical upper-case form of the requested alignment")
        String alignment,
        @Schema(description = "code points of padding inserted (0 when the text already met the width)")
        int paddingAdded,
        @Schema(description = "true exactly when padding was inserted")
        boolean changed,
        @Schema(description = "code-point length of result")
        int length
) {}
