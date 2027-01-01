package com.example.utiltools.crypto.dto;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * AES-GCM authenticated decryption result.
 *
 * <p>{@code plaintext} is the decrypted content as strictly decoded UTF-8 (never a lossy
 * {@code new String(bytes, UTF_8)} substitution), {@code algorithm} and {@code keyBits} report the key
 * size that was used, {@code ivBase64} is the canonical re-encoding of the validated IV (so a
 * non-canonical stored IV is normalised, not echoed raw) and {@code aadBytes} is the UTF-8 byte length of
 * the AAD the caller presented ({@code 0} when absent). The key is never echoed.
 */
public record AesDecryptResponse(
        @Schema(description = "Decrypted UTF-8 plaintext", example = "attack at dawn")
        String plaintext,
        @Schema(description = "Effective algorithm derived from the key size: AES-128-GCM, AES-192-GCM or AES-256-GCM",
                example = "AES-128-GCM")
        String algorithm,
        @Schema(description = "Key size in bits: 128, 192 or 256", example = "128")
        int keyBits,
        @Schema(description = "Canonical standard Base64 of the 12-byte IV that was used")
        String ivBase64,
        @Schema(description = "UTF-8 byte length of the additional authenticated data (0 when absent)", example = "0")
        int aadBytes
) {

    /**
     * The journal-safe view: the served shape with the decrypted plaintext masked.
     *
     * <p>The audit journal publishes whatever result the audited operation returns, so the plaintext must
     * never be that value — republishing decrypted data into the audit trail is exactly what the
     * request-side redaction of the ciphertext's key material exists to prevent. The caller still
     * receives the unmasked response.
     *
     * @return the same algorithm, key size, IV and AAD length with {@code plaintext} set to {@code "***"}
     */
    public AesDecryptResponse journalView() {
        return new AesDecryptResponse("***", algorithm, keyBits, ivBase64, aadBytes);
    }
}
