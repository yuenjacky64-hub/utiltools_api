package com.example.utiltools.crypto.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * RFC 4648 hexadecimal encode/decode request.
 *
 * <p>Known asymmetry, inherited from {@link Base58Request}: {@code content} uses {@code @NotBlank}, which is
 * trim-based, so content made only of NUL characters is rejected here as a {@code VALIDATION_ERROR} even
 * though {@code CryptoService.hex} accepts and round-trips it. The upper bound (8192) is enforced both here
 * and by the service guard.
 */
@Schema(description = "RFC 4648 hexadecimal encode/decode request")
public record HexRequest(
        @Schema(description = "ENCODE or DECODE (case-insensitive)", example = "ENCODE")
        @NotBlank(message = "action is required: ENCODE or DECODE")
        @Pattern(regexp = "(?i)^(ENCODE|DECODE)$", message = "action must be either ENCODE or DECODE")
        String action,
        @Schema(description = "UTF-8 text to encode, or hexadecimal text to decode", example = "Hello World")
        @NotBlank(message = "content is required")
        @Size(max = 8192, message = "content must be at most 8192 characters")
        String content
) {}
