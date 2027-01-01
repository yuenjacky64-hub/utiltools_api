package com.example.utiltools.json.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record JsonUnflattenRequest(
        @NotBlank(message = "json content is required")
        @Size(max = 1000000, message = "json content must be at most 1000000 characters")
        String json,
        String separator
) {

    /**
     * Duplicated from JsonService#MAX_SEPARATOR_LENGTH rather than imported, keeping the DTO layer
     * free of service dependencies, matching TextWrapRequest.
     */
    private static final int MAX_SEPARATOR_LENGTH = 8;

    @AssertTrue(message = "separator must not be blank")
    @JsonIgnore
    @Schema(hidden = true)
    public boolean isSeparatorNotBlank() {
        return separator == null || !separator.isBlank();
    }

    @AssertTrue(message = "separator must be at most 8 characters")
    @JsonIgnore
    @Schema(hidden = true)
    public boolean isSeparatorWithinLengthBound() {
        return separator == null || separator.length() <= MAX_SEPARATOR_LENGTH;
    }
}
