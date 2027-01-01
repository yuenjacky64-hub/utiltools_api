package com.example.utiltools.bulkhead;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * Body of {@code POST /api/v1/utils/bulkhead/drain/resume} (REQ-01): the release token handed out
 * by {@code POST /suspend}. A missing, blank, oversized or control-character token is rejected as
 * {@code 400 VALIDATION_ERROR} before the gate is touched; a well-formed but stale or foreign token
 * answers {@code 409 BULKHEAD_DRAIN_CONFLICT} with {@code details.kind = TOKEN_MISMATCH} and mutates
 * nothing.
 */
public record BulkheadDrainResumeRequest(
        @NotBlank(message = "drainId is required")
        @Size(max = 64, message = "drainId must be 1..64 characters")
        @Pattern(regexp = PRINTABLE, message = "drainId must be 1..64 printable characters")
        String drainId
) {

    /** No ISO control characters (REQ-01): {@code \p{Cntrl}} covers {@code 0x00-0x1F} and {@code 0x7F}. */
    static final String PRINTABLE = "[^\\p{Cntrl}]*";
}
