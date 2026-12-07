package com.example.utiltools.crypto.dto;

/**
 * Password-based key derivation result.
 *
 * <p>{@code derivedKeyHex} is the lowercase hexadecimal form of the derived key, so its length is exactly
 * twice {@code keyLengthBytes}. {@code algorithm} is the effective JCE transform
 * ({@code PBKDF2WithHmacSHA256} or {@code PBKDF2WithHmacSHA512}), echoed so a caller that omitted the
 * optional PRF still sees which one was used. Neither the password nor the salt is echoed.
 */
public record Pbkdf2Response(
        String derivedKeyHex,
        String algorithm,
        int iterations,
        int keyLengthBytes
) {}
