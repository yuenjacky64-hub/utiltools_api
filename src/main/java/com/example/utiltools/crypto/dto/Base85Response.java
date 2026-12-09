package com.example.utiltools.crypto.dto;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "Result of a Base85 encode or decode operation")
public record Base85Response(
        @Schema(description = "Normalised action that produced the result", example = "ENCODE")
        String action,
        @Schema(description = "Base85 text for ENCODE, decoded UTF-8 text for DECODE", example = "NM&qnZv")
        String result
) {}
