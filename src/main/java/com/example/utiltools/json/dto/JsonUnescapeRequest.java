package com.example.utiltools.json.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * Exactly one JSON string token to decode. Non-string values, malformed escapes and trailing
 * tokens are rejected with {@code 400 BAD_REQUEST}; blank input and input longer than 1,000,000
 * characters are rejected with {@code 400 VALIDATION_ERROR}.
 *
 * @param json a single quoted JSON string literal
 */
public record JsonUnescapeRequest(
        @NotBlank @Size(max = 1000000) String json) { }
