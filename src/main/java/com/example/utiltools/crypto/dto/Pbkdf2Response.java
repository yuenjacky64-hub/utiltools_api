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
) {

    /**
     * The journal-safe view: the served shape with the derived key masked.
     *
     * <p>The audit journal publishes whatever result the audited operation returns, so the derived key
     * must never be that value — a password verifier at rest is exactly what the request-side
     * {@code password} redaction exists to prevent. The write path and the replay path both call this
     * method, so replay compares the same projection the entry stored. The caller still receives the
     * unmasked response.
     *
     * @return the same algorithm, iterations and key length with {@code derivedKeyHex} set to {@code "***"}
     */
    public Pbkdf2Response journalView() {
        return new Pbkdf2Response("***", algorithm, iterations, keyLengthBytes);
    }
}
