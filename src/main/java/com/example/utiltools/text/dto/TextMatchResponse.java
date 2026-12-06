package com.example.utiltools.text.dto;

import java.util.List;

/**
 * Response payload of {@code POST /api/v1/utils/text/matches}, wrapped in the standard
 * {@code ApiResponse} envelope.
 *
 * <p>{@code matches} holds at most the request's {@code limit} entries (default 100, at most 1000) in
 * input order, while {@code totalMatches} counts <em>every</em> non-empty match in the text, so
 * {@code truncated} tells the caller whether the report was cut short. Zero-width matches are skipped
 * entirely: they are neither reported nor counted. {@code matches} is an unmodifiable
 * insertion-ordered list, so a journalled result replays byte-for-byte.</p>
 *
 * @param matches       the reported matches, in input order, at most {@code limit} entries
 * @param totalMatches  the full number of non-empty matches in the text, ignoring {@code limit}
 * @param truncated     {@code true} iff {@code totalMatches} is larger than {@code matches.size()}
 * @param caseSensitive the effective folding rule: {@code false} only when the request sent
 *                      {@code caseInsensitive=true}; an absent flag means case-sensitive and is
 *                      echoed as {@code true}
 */
public record TextMatchResponse(
        List<TextMatchDetail> matches,
        int totalMatches,
        boolean truncated,
        boolean caseSensitive
) {
}
