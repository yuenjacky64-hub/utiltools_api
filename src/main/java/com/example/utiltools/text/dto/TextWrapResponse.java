package com.example.utiltools.text.dto;

/**
 * Response payload for a text wrap.
 *
 * @param result            the reflowed text: words separated by one U+0020, lines joined with
 *                          U+000A, never exceeding 1000000 code points
 * @param lineCount         the number of emitted lines; always at least 1 for an accepted request
 * @param longestLineLength the code-point count of the longest emitted line; at most
 *                          {@code maxLineLength} whenever {@code breakLongWords} was {@code true}
 * @param changed           {@code true} when {@code result} differs from the supplied text
 * @param length            the code-point count of {@code result}
 */
public record TextWrapResponse(
        String result,
        int lineCount,
        int longestLineLength,
        boolean changed,
        int length
) {}
