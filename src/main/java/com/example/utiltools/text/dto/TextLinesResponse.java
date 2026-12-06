package com.example.utiltools.text.dto;

/**
 * Response payload for a line-oriented text operation.
 *
 * @param operation         the canonical (upper-case) operation that was applied
 * @param result            the resulting text block: the surviving lines joined with a single U+000A,
 *                          with no trailing newline unless the trailing empty line survived;
 *                          never longer than 1000000 characters
 * @param inputLineCount    the number of lines in the normalized input; a trailing newline counts as a
 *                          trailing empty line, so {@code "a\nb\n"} is three lines and {@code "a\nb"} two
 * @param outputLineCount   the number of lines in {@code result}; always at least 1
 * @param removedEmptyLines the lines dropped by {@code REMOVE_EMPTY} (a line counts when its stripped
 *                          form is empty); {@code 0} for every other operation
 * @param removedDuplicates the lines dropped by {@code DEDUPE} (the first occurrence is always kept);
 *                          {@code 0} for every other operation
 * @param changed           {@code true} when {@code result} differs from the caller's original,
 *                          pre-normalization {@code text}
 * @param length            the code-point count of {@code result}
 */
public record TextLinesResponse(
        String operation,
        String result,
        int inputLineCount,
        int outputLineCount,
        int removedEmptyLines,
        int removedDuplicates,
        boolean changed,
        int length
) {}
