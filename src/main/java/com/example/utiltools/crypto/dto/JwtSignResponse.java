package com.example.utiltools.crypto.dto;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * Deterministic HMAC JWT signing result.
 *
 * <p>{@code token} is the compact three-segment unpadded base64url JWT
 * ({@code header.payload.signature}), {@code algorithm} is the normalised {@code HS256}, {@code HS384}
 * or {@code HS512}, {@code type} is the resolved {@code header.typ}, {@code header} is
 * {@code {"alg":"<alg>","typ":"<type>"}} in that key order, {@code payload} is the signed claims object
 * with its member order preserved, and {@code signatureBytes} is the decoded MAC length
 * ({@code 32}, {@code 48} or {@code 64}).
 *
 * <p>The record deliberately carries no {@code secretKey}: the key is a request field only.
 */
public record JwtSignResponse(
        String token,
        String algorithm,
        String type,
        JsonNode header,
        JsonNode payload,
        int signatureBytes
) {}
