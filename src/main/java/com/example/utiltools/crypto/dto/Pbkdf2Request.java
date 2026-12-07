package com.example.utiltools.crypto.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * Password-based key derivation (PBKDF2) request.
 *
 * <p>Every bound is mirrored by a guard in {@code CryptoService.pbkdf2}, so a direct caller cannot bypass
 * validation. {@code algorithm} is optional: absent or {@code null} means {@code SHA-256}, and because
 * {@code @Pattern} skips {@code null} but rejects the empty string, a present-but-empty value is a
 * validation failure rather than a silent default; the accepted spelling is case-insensitive.
 */
@Schema(description = "PBKDF2-HMAC-SHA256/SHA-512 key derivation request")
public record Pbkdf2Request(
        @Schema(description = "Password material; never echoed back and redacted in the journal", example = "password")
        @NotBlank(message = "password is required")
        @Size(max = 8192, message = "password must be at most 8192 characters")
        String password,
        @Schema(description = "Salt, hashed as its UTF-8 bytes; never echoed back", example = "salt")
        @NotBlank(message = "salt is required")
        @Size(max = 8192, message = "salt must be at most 8192 characters")
        String salt,
        @Schema(description = "PBKDF2 iteration count", example = "100000")
        @NotNull(message = "iterations is required")
        @Min(value = 1, message = "iterations must be between 1 and 1000000")
        @Max(value = 1000000, message = "iterations must be between 1 and 1000000")
        Integer iterations,
        @Schema(description = "Derived key length in bytes; the hex result is twice this long", example = "32")
        @NotNull(message = "keyLengthBytes is required")
        @Min(value = 16, message = "keyLengthBytes must be between 16 and 128")
        @Max(value = 128, message = "keyLengthBytes must be between 16 and 128")
        Integer keyLengthBytes,
        @Schema(description = "PBKDF2 PRF, case-insensitive; absent means SHA-256", example = "SHA-256")
        @Pattern(regexp = "(?i)^(SHA-256|SHA-512)$", message = "algorithm must be SHA-256 or SHA-512")
        String algorithm
) {}
