package com.example.utiltools.crypto.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * RFC 6238 TOTP generation or verification request.
 *
 * <p>{@code secret} is a Base32 shared key: case-insensitive, padding optional, decoded to raw bytes before
 * it becomes the HMAC key, so a key whose bytes are not valid UTF-8 still works. It is never echoed back and
 * the audit journal stores it as {@code ***} through the shared sensitive-field list.
 *
 * <p>{@code code} is only meaningful for {@code VERIFY}; the service rejects a missing or wrong-length code
 * with {@code 400 BAD_REQUEST} rather than answering a verdict. {@code timestampEpochSeconds} defaults to the
 * service clock, which is why the journalled operation is classified non-deterministic.
 */
@Schema(description = "RFC 6238 TOTP generation or verification request")
public record TotpRequest(
        @Schema(description = "GENERATE one code for a time step, or VERIFY a presented code", example = "GENERATE")
        @NotBlank(message = "action is required (GENERATE or VERIFY)")
        @Pattern(regexp = "(?i)^(GENERATE|VERIFY)$", message = "action must be GENERATE or VERIFY")
        String action,
        @Schema(description = "Base32 shared secret (case-insensitive, padding optional); redacted in the journal",
                example = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ")
        @NotBlank(message = "secret is required")
        @Size(max = 512, message = "secret must be at most 512 characters")
        String secret,
        @Schema(description = "HMAC hash function of the TOTP, case-insensitive; defaults to SHA1", example = "SHA1")
        @Pattern(regexp = "(?i)^(SHA1|SHA256|SHA512)$", message = "Unsupported TOTP algorithm. Supported: SHA1, SHA256, SHA512")
        String algorithm,
        @Schema(description = "Number of decimal digits in the code (6..8); defaults to 6", example = "6")
        @Min(value = 6, message = "digits must be between 6 and 8")
        @Max(value = 8, message = "digits must be between 6 and 8")
        Integer digits,
        @Schema(description = "Time step in seconds (1..300); defaults to 30", example = "30")
        @Min(value = 1, message = "periodSeconds must be between 1 and 300")
        @Max(value = 300, message = "periodSeconds must be between 1 and 300")
        Integer periodSeconds,
        @Schema(description = "Accepted +/- time steps around the current one for VERIFY (0..10); defaults to 1",
                example = "1")
        @Min(value = 0, message = "windowSteps must be between 0 and 10")
        @Max(value = 10, message = "windowSteps must be between 0 and 10")
        Integer windowSteps,
        @Schema(description = "Unix epoch seconds to evaluate instead of the current clock instant; must be >= 0",
                example = "59")
        @Min(value = 0, message = "timestampEpochSeconds must be non-negative")
        Long timestampEpochSeconds,
        @Schema(description = "Presented code for VERIFY: exactly digits ASCII digits", example = "94287082")
        @Size(max = 8, message = "code must be at most 8 characters")
        String code
) {}
