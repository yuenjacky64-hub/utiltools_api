package com.example.utiltools.json.dto;

/**
 * Result of {@code POST /api/v1/utils/json/unescape}.
 *
 * @param text   decoded text value of the supplied JSON string literal
 * @param length code-point count of {@code text}
 */
public record JsonUnescapeResponse(String text, int length) { }
