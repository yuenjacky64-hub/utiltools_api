package com.example.utiltools.crypto.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * AES-GCM authenticated decryption request.
 *
 * <p>All three Base64 fields are standard (padded) Base64: {@code ciphertextBase64} carries the ciphertext
 * bytes followed by the 16-byte GCM tag and must decode to between 16 and 8208 bytes,
 * {@code keyBase64} must decode to 16, 24 or 32 bytes and {@code ivBase64} to exactly 12 bytes. The
 * character caps here are mirrored by decoded-length guards in {@code CryptoService}, so a direct
 * (non-HTTP) caller cannot bypass them.
 *
 * <p>{@code aad} must repeat the exact AAD used on encrypt; any mismatch — like a tampered ciphertext,
 * tag or IV, or a wrong key — collapses to one normalized {@code 400 BAD_REQUEST}. The key is never
 * echoed and the journal stores it as {@code ***}.
 */
@Schema(description = "AES-GCM authenticated decryption request")
public record AesDecryptRequest(
        @Schema(description = "Standard Base64 of the ciphertext bytes followed by the 16-byte GCM tag")
        @NotBlank(message = "ciphertextBase64 is required")
        @Size(max = 16384, message = "ciphertextBase64 must be at most 16384 characters")
        String ciphertextBase64,
        @Schema(description = "Standard Base64 AES key decoding to 16, 24 or 32 bytes; redacted in the journal",
                example = "MDEyMzQ1Njc4OWFiY2RlZg==")
        @NotBlank(message = "keyBase64 is required")
        @Size(max = 256, message = "keyBase64 must be at most 256 characters")
        String keyBase64,
        @Schema(description = "Standard Base64 of the 12-byte IV returned by /crypto/aes/encrypt")
        @NotBlank(message = "ivBase64 is required")
        @Size(max = 64, message = "ivBase64 must be at most 64 characters")
        String ivBase64,
        @Schema(description = "Optional UTF-8 additional authenticated data; must match the value used on encrypt",
                example = "header:v1")
        @Size(max = 4096, message = "aad must be at most 4096 characters")
        String aad
) {}
