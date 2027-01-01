package com.example.utiltools.crypto.dto;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * AES-GCM encryption result.
 *
 * <p>{@code ivBase64} is the canonical standard Base64 encoding of the fresh 12-byte IV the server drew
 * from {@code SecureRandom} for this call, and {@code ciphertextBase64} is the standard Base64 encoding of
 * the ciphertext bytes followed by the 16-byte authentication tag — the one value a caller feeds back to
 * {@code /crypto/aes/decrypt}. {@code algorithm} is {@code AES-128-GCM}, {@code AES-192-GCM} or
 * {@code AES-256-GCM} with {@code keyBits} 128, 192 or 256, {@code tagBits} is always 128 and
 * {@code aadBytes} is the UTF-8 byte length of the supplied AAD ({@code 0} when absent).
 *
 * <p>Neither the key nor the plaintext is echoed.
 */
@Schema(description = "AES-GCM authenticated encryption result")
public record AesEncryptResponse(
        @Schema(description = "Standard Base64 of the fresh 12-byte IV generated for this call")
        String ivBase64,
        @Schema(description = "Standard Base64 of the ciphertext bytes followed by the 16-byte GCM tag")
        String ciphertextBase64,
        @Schema(description = "Effective algorithm derived from the key size: AES-128-GCM, AES-192-GCM or AES-256-GCM",
                example = "AES-128-GCM")
        String algorithm,
        @Schema(description = "Key size in bits: 128, 192 or 256", example = "128")
        int keyBits,
        @Schema(description = "Authentication tag size in bits: always 128", example = "128")
        int tagBits,
        @Schema(description = "UTF-8 byte length of the additional authenticated data (0 when absent)", example = "0")
        int aadBytes
) {}
