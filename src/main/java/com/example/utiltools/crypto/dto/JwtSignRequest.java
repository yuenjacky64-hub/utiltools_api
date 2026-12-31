package com.example.utiltools.crypto.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * HMAC JWT signing request.
 *
 * <p>Bounds mirror {@link JwtVerifyRequest}: {@code secretKey} is the raw UTF-8 HMAC key and is never
 * trimmed, while {@code payload} is the JSON text of the claims object to sign (parsed and re-serialised
 * compactly, member order preserved). {@code algorithm} is optional (default {@code HS256}, accepted
 * case-insensitively as {@code HS256}/{@code HS384}/{@code HS512}) and {@code type} is optional (default
 * {@code JWT}). The same caps are enforced again inside {@code CryptoService.jwtSign} so a direct
 * (non-HTTP) caller cannot push unbounded input into the parse or the MAC.
 *
 * <p>{@code secretKey} is never echoed back and is redacted as {@code "***"} in the served audit-journal
 * request tree.
 */
@Schema(description = "HMAC JWT signing request")
public record JwtSignRequest(
        @Schema(description = "JSON object text of the claims to sign; member order is preserved")
        @NotBlank(message = "payload is required")
        @Size(max = 10000, message = "payload must not exceed 10000 characters")
        String payload,
        @Schema(description = "raw UTF-8 HMAC key, never trimmed; never echoed back and redacted in the journal")
        @NotBlank(message = "secretKey is required")
        @Size(max = 8192, message = "secretKey must be at most 8192 characters")
        String secretKey,
        @Schema(description = "HS256 (default), HS384 or HS512, case-insensitive")
        @Size(max = 16, message = "algorithm must not exceed 16 characters")
        String algorithm,
        @Schema(description = "header.typ value, default JWT")
        @Size(max = 256, message = "type must not exceed 256 characters")
        String type
) {}
