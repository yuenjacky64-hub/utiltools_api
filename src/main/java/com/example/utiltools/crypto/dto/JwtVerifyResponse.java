package com.example.utiltools.crypto.dto;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * Constant-time HMAC JWT signature verification result.
 *
 * <p>{@code algorithm} is the raw {@code header.alg} string that was allowlisted ({@code HS256},
 * {@code HS384} or {@code HS512}), {@code type} is {@code header.typ} or {@code null}, and
 * {@code signatureBytes} is the decoded signature-segment length ({@code 0} for an empty segment).
 * The record deliberately carries no token, no signature value and no secret.
 */
public record JwtVerifyResponse(
        String algorithm,
        String type,
        JsonNode header,
        JsonNode payload,
        boolean valid,
        int signatureBytes
) {}
