package com.example.utiltools.crypto.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * CRC32 / CRC32C / Adler32 checksum request over UTF-8 content.
 *
 * <p>{@code algorithm} is matched case-insensitively and the response always echoes the uppercase form.
 * The pattern is whitespace-strict (it is anchored through {@code matches()} semantics), so {@code " crc32 "}
 * is a {@code VALIDATION_ERROR} over HTTP, while {@code CryptoService.checksum} rejects surrounding
 * whitespace with {@link IllegalArgumentException} for direct callers — the same posture as {@code HexRequest}.
 *
 * <p>Known asymmetry, inherited from {@link HexRequest}: {@code content} uses {@code @NotBlank}, which is
 * trim-based, so whitespace-only content is rejected here as a {@code VALIDATION_ERROR} while a direct
 * service call with {@code ""} or {@code " "} computes over exactly those UTF-8 bytes. The upper bound
 * (8192) is enforced both here and by the service guard.
 */
@Schema(description = "CRC32, CRC32C or Adler32 checksum request")
public record ChecksumRequest(
        @Schema(description = "CRC32, CRC32C or ADLER32 (case-insensitive)", example = "CRC32")
        @NotBlank(message = "algorithm is required")
        @Pattern(regexp = "(?i)CRC32|CRC32C|ADLER32",
                message = "algorithm must be one of CRC32, CRC32C or ADLER32")
        String algorithm,
        @Schema(description = "UTF-8 text to checksum", example = "123456789")
        @NotBlank(message = "content is required")
        @Size(max = 8192, message = "content must be at most 8192 characters")
        String content
) {}
