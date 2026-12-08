package com.example.utiltools.json.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * One JSON document whose structural shape is summarised. Blank content and any input longer than
 * 1,000,000 characters are rejected with {@code 400 VALIDATION_ERROR}, which also keeps megabyte
 * payloads away from the audit journal.
 *
 * @param json the document to summarise, parsed exactly once by the shared {@code ObjectMapper}
 */
public record JsonSummaryRequest(
        @NotBlank(message = "json must not be blank")
        @Size(max = 1000000, message = "json must not exceed 1000000 characters") String json) { }
