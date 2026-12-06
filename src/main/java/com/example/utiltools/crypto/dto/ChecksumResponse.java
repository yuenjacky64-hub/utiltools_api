package com.example.utiltools.crypto.dto;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * Result of a CRC32 / CRC32C / Adler32 checksum.
 *
 * <p>Invariants: {@code algorithm} is one of {@code CRC32}, {@code CRC32C}, {@code ADLER32};
 * {@code checksum} is exactly eight uppercase hex digits with leading zeros preserved (e.g. {@code 091E01DE});
 * {@code value} is the unsigned 32-bit checksum widened to {@code long}, so
 * {@code value == Long.parseLong(checksum, 16)} and {@code 0 <= value <= 4294967295}.
 */
@Schema(description = "Result of a CRC32, CRC32C or Adler32 checksum")
public record ChecksumResponse(
        @Schema(description = "Normalised uppercase algorithm", example = "CRC32")
        String algorithm,
        @Schema(description = "Checksum as eight uppercase zero-padded hex digits", example = "CBF43926")
        String checksum,
        @Schema(description = "Unsigned 32-bit checksum as a decimal value", example = "3421780262")
        long value
) {}
