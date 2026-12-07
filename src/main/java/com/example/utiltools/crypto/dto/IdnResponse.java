package com.example.utiltools.crypto.dto;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * Both representations of an IDN domain. {@code ascii} is the Punycode form
 * ({@code IDN.toASCII} with STD3 ASCII rules) and {@code unicode} the Unicode form
 * ({@code IDN.toUnicode}); {@code result} is whichever of the two the requested action selected.
 */
@Schema(description = "IDN conversion result carrying both the ASCII/Punycode and the Unicode form")
public record IdnResponse(
        @Schema(description = "Normalized uppercase action that was applied", example = "ENCODE")
        String action,
        @Schema(description = "Trimmed domain as supplied by the caller", example = "münchen.de")
        String input,
        @Schema(description = "ASCII/Punycode form for ENCODE, Unicode form for DECODE",
                example = "xn--mnchen-3ya.de")
        String result,
        @Schema(description = "ASCII/Punycode form of the input", example = "xn--mnchen-3ya.de")
        String ascii,
        @Schema(description = "Unicode form of the input", example = "münchen.de")
        String unicode,
        @Schema(description = "Whether the input differs from the result", example = "true")
        boolean changed
) {}
