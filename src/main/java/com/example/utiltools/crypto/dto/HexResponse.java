package com.example.utiltools.crypto.dto;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "Result of a hexadecimal encode or decode operation")
public record HexResponse(
        @Schema(description = "Normalised action that produced the result", example = "ENCODE")
        String action,
        @Schema(description = "Uppercase hex for ENCODE, decoded UTF-8 text for DECODE", example = "48656C6C6F20576F726C64")
        String result
) {}
