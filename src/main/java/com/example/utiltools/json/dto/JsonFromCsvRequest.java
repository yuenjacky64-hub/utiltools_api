package com.example.utiltools.json.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.util.Map;

public record JsonFromCsvRequest(
        @NotBlank(message = "csv content is required")
        @Size(max = 1000000, message = "csv content must be at most 1000000 characters")
        String csv,
        @Pattern(regexp = "(?s)^(?:.|\\\\t)?$", message = "delimiter must be a single character")
        String delimiter,
        Boolean hasHeader,
        Map<String, String> headerMapping
) {

    /** Keeps the pre-existing three-argument call sites source-compatible. */
    public JsonFromCsvRequest(String csv, String delimiter, Boolean hasHeader) {
        this(csv, delimiter, hasHeader, null);
    }
}
