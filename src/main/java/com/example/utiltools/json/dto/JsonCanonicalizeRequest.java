package com.example.utiltools.json.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * One JSON document to serialize in the RFC 8785 JSON Canonicalization Scheme (JCS) form. Blank
 * content and any input longer than 1,000,000 characters are rejected with
 * {@code 400 VALIDATION_ERROR}, which also keeps megabyte payloads away from the audit journal.
 *
 * @param json the document to canonicalize, parsed exactly once by the shared {@code ObjectMapper}
 */
public record JsonCanonicalizeRequest(
        @NotBlank(message = "json string is required")
        @Size(max = 1000000, message = "json string must be at most 1000000 characters")
        String json) { }
