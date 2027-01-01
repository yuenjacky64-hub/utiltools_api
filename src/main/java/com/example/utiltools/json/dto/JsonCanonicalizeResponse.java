package com.example.utiltools.json.dto;

/**
 * The RFC 8785 JSON Canonicalization Scheme representation of one document.
 *
 * @param canonicalJson the canonical text: member names sorted by UTF-16 code units, array order
 *                      preserved, no insignificant whitespace, minimal string escaping and
 *                      ECMAScript number formatting
 * @param sizeBytes     the UTF-8 byte length of {@code canonicalJson}
 */
public record JsonCanonicalizeResponse(
        String canonicalJson,
        int sizeBytes
) {}
