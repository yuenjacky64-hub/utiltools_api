package com.example.utiltools.crypto.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * RFC 9285 Base45 encode/decode request.
 *
 * <p>Known asymmetry, inherited from {@link Base58Request} and {@link Base85Request}: {@code content} uses
 * {@code @NotBlank}, which is trim-based, so content made only of NUL characters is rejected here as a
 * {@code VALIDATION_ERROR} even though {@code CryptoService.base45} accepts and round-trips it. The upper bound
 * (8192) is enforced both here and by the service guard, so a direct (non-HTTP) caller cannot bypass it.
 *
 * <p>Documented limit, inherited from the Base58 posture: content whose UTF-16 form carries an unpaired
 * surrogate is not rejected — {@link String#getBytes(java.nio.charset.Charset)} substitutes {@code '?'}
 * (0x3F), so such input round-trips lossily. The {@code decode(encode(x)) == x} guarantee covers valid
 * UTF-8 text.
 */
@Schema(description = "RFC 9285 Base45 encode/decode request")
public record Base45Request(
        @Schema(description = "ENCODE or DECODE (case-insensitive)", example = "ENCODE")
        @NotBlank(message = "action is required: ENCODE or DECODE")
        @Pattern(regexp = "(?i)^(ENCODE|DECODE)$", message = "action must be either ENCODE or DECODE")
        String action,
        @Schema(description = "UTF-8 text to encode, or Base45 text to decode", example = "Hello!!")
        @NotBlank(message = "content is required")
        @Size(max = 8192, message = "content must be at most 8192 characters")
        String content
) {}
