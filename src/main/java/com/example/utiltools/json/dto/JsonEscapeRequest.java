package com.example.utiltools.json.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * Text to encode as a complete, quoted JSON string literal. Blank text is rejected with
 * {@code 400 VALIDATION_ERROR}, and so is any input longer than 1,000,000 characters.
 *
 * @param text raw text, escaped exactly as the shared {@code ObjectMapper} escapes it
 */
public record JsonEscapeRequest(
        @NotBlank @Size(max = 1000000) String text) { }
