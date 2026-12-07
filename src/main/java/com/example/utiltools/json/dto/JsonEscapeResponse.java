package com.example.utiltools.json.dto;

/**
 * Result of {@code POST /api/v1/utils/json/escape}.
 *
 * @param escaped complete JSON string literal, including the surrounding double quotes
 * @param length  code-point count of {@code escaped}
 */
public record JsonEscapeResponse(String escaped, int length) { }
