package com.example.utiltools.crypto.dto;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "Result of a Base45 encode or decode operation")
public record Base45Response(
        @Schema(description = "Normalised action that produced the result", example = "ENCODE")
        String action,
        @Schema(description = "Base45 text for ENCODE, decoded UTF-8 text for DECODE", example = "%69 VD92EX0")
        String result
) {}
