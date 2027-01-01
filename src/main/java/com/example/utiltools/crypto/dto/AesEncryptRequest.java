package com.example.utiltools.crypto.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Null;
import jakarta.validation.constraints.Size;

/**
 * AES-GCM authenticated encryption request.
 *
 * <p>{@code plaintext} uses {@code @NotNull}, never {@code @NotBlank}: the empty string is a valid
 * plaintext and must round-trip through {@code aesEncrypt} / {@code aesDecrypt}. The character caps
 * ({@code 8192} / {@code 4096}) are mirrored by byte-length guards in {@code CryptoService}, so a direct
 * (non-HTTP) caller cannot bypass them with multi-byte text.
 *
 * <p>{@code keyBase64} is standard (padded) Base64 decoding to exactly 16, 24 or 32 bytes — the AES-128,
 * AES-192 and AES-256 key sizes. It is never echoed in a response and the audit journal stores it as
 * {@code ***}.
 *
 * <p>{@code ivBase64} is deliberately a component even though the server always generates the IV: a
 * caller-supplied nonce would be catastrophic for GCM, so the field exists to be refused. Bean validation
 * rejects it with {@code 400 VALIDATION_ERROR} and the service refuses it again with
 * {@code 400 BAD_REQUEST} for a direct caller.
 */
@Schema(description = "AES-GCM authenticated encryption request")
public record AesEncryptRequest(
        @Schema(description = "UTF-8 plaintext to encrypt (the empty string is valid); redacted in the journal",
                example = "attack at dawn")
        @NotNull(message = "plaintext is required")
        @Size(max = 8192, message = "plaintext must be at most 8192 characters")
        String plaintext,
        @Schema(description = "Optional UTF-8 additional authenticated data (not encrypted, but authenticated)",
                example = "header:v1")
        @Size(max = 4096, message = "aad must be at most 4096 characters")
        String aad,
        @Schema(description = "Standard Base64 AES key decoding to 16, 24 or 32 bytes; redacted in the journal",
                example = "MDEyMzQ1Njc4OWFiY2RlZg==")
        @NotBlank(message = "keyBase64 is required")
        @Size(max = 256, message = "keyBase64 must be at most 256 characters")
        String keyBase64,
        @Schema(description = "Must be omitted: the server generates a fresh 12-byte IV for every call",
                nullable = true)
        @Null(message = "ivBase64 must not be supplied on encrypt: the server generates a fresh 12-byte IV for every call")
        String ivBase64
) {}
