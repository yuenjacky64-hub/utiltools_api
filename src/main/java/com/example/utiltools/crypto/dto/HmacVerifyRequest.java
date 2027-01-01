package com.example.utiltools.crypto.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * Constant-time HMAC signature verification request.
 *
 * <p>The supported algorithm set and its aliases are copied verbatim from {@link HashRequest}, so
 * verification can never accept a wider algorithm family than {@code POST /crypto/hash} produces.
 *
 * <p>Known asymmetry, inherited from {@link HashRequest}: {@code content} uses {@code @NotBlank}, which is
 * trim-based, so content made only of NUL characters is rejected here as a {@code VALIDATION_ERROR} even
 * though {@code CryptoService.hash} accepts it. {@code signature} is trimmed before the strict hex decode;
 * {@code secretKey} is used raw, never trimmed.
 */
@Schema(description = "Constant-time HMAC signature verification request")
public record HmacVerifyRequest(
        @Schema(description = "Hash algorithm of the HMAC, case-insensitive", example = "SHA-256")
        @NotBlank(message = "algorithm is required (e.g., SHA-256, SHA-512, MD5)")
        @Pattern(regexp = "(?i)^(SHA-224|SHA224|SHA-256|SHA-384|SHA-512/224|SHA512/224|SHA-512/256|SHA512/256|SHA-512|SHA-1|MD5|SHA384|SHA3-256|SHA3-384|SHA3-512)$",
                message = "Unsupported hash algorithm. Supported: SHA-224, SHA-256, SHA-384, SHA-512, SHA-512/224, SHA-512/256, SHA3-256, SHA3-384, SHA3-512, MD5, SHA-1")
        String algorithm,
        @Schema(description = "UTF-8 text the signature was computed over", example = "what do ya want for nothing?")
        @NotBlank(message = "content is required")
        @Size(max = 8192, message = "content must be at most 8192 characters")
        String content,
        @Schema(description = "UTF-8 HMAC key; never echoed back and redacted in the journal", example = "Jefe")
        @NotBlank(message = "secretKey is required")
        @Size(max = 8192, message = "secretKey must be at most 8192 characters")
        String secretKey,
        @Schema(description = "Even-length hexadecimal HMAC signature (case-insensitive), trimmed before decoding",
                example = "5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843")
        @NotBlank(message = "signature is required")
        @Size(max = 128, message = "signature must be at most 128 characters")
        String signature
) {}
