package com.example.utiltools.crypto.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * IDN (internationalized domain name) Unicode/Punycode conversion request.
 *
 * <p>Known asymmetry, inherited from {@link Base58Request}: {@code domain} uses {@code @NotBlank}, which is
 * trim-based, so a whitespace-only domain is rejected here as a {@code VALIDATION_ERROR} and never reaches
 * {@code CryptoService.idn}, which trims the domain again before conversion.
 */
@Schema(description = "IDN (internationalized domain name) Unicode/Punycode conversion request")
public record IdnRequest(
        @Schema(description = "ENCODE (Unicode -> Punycode) or DECODE (Punycode -> Unicode), case-insensitive",
                example = "ENCODE")
        @NotBlank(message = "action is required: ENCODE or DECODE")
        @Pattern(regexp = "(?i)^(ENCODE|DECODE)$", message = "action must be either ENCODE or DECODE")
        String action,
        @Schema(description = "Domain name to convert; trimmed before conversion", example = "münchen.de")
        @NotBlank(message = "domain is required")
        @Size(max = 1024, message = "domain must be at most 1024 characters")
        String domain
) {}
