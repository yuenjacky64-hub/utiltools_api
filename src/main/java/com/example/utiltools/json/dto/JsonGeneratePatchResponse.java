package com.example.utiltools.json.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

/** The ordered RFC 6902 operations that turn {@code jsonA} into {@code jsonB}. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record JsonGeneratePatchResponse(
        List<JsonPatchOperation> operations,
        int operationCount,
        String summary
) {}
