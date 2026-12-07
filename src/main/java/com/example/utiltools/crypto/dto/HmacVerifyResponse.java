package com.example.utiltools.crypto.dto;

/**
 * Constant-time HMAC signature verification result.
 *
 * <p>{@code algorithm} is the JCE name actually used ({@code HmacSHA256}, {@code HmacSHA512},
 * {@code HmacSHA1}, {@code HmacMD5}, ...) — the same string {@code CryptoService.hash} reports for an
 * HMAC digest. Neither the {@code secretKey} nor the presented {@code signature} is ever echoed.
 */
public record HmacVerifyResponse(
        String algorithm,
        boolean valid
) {}
