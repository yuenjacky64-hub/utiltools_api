package com.example.utiltools.crypto.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * Constant-time HMAC JWT signature verification request.
 *
 * <p>Bounds mirror {@link JwtDecodeRequest} for the token and {@link HmacVerifyRequest} for the key, and
 * the same caps are enforced again inside {@code CryptoService.jwtVerify} so a direct (non-HTTP) caller
 * cannot push unbounded input into the parse or the MAC. {@code secretKey} is used raw as UTF-8 bytes,
 * never trimmed, and neither field is ever echoed back or stored unredacted in the audit journal.
 */
@Schema(description = "Constant-time HMAC JWT signature verification request")
public record JwtVerifyRequest(
        @Schema(description = "Compact JWS to verify; redacted in the audit journal")
        @NotBlank(message = "token is required")
        @Size(max = 16384, message = "token must not exceed 16384 characters")
        String token,
        @Schema(description = "UTF-8 HMAC key; never echoed back and redacted in the journal")
        @NotBlank(message = "secretKey is required")
        @Size(max = 8192, message = "secretKey must be at most 8192 characters")
        String secretKey
) {}
