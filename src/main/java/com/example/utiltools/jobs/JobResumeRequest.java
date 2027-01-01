package com.example.utiltools.jobs;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * Body of {@code POST /api/v1/utils/jobs/{jobId}/resume} (REQ-02): the operator's generation fence
 * plus the reason the paused job is being re-admitted.
 *
 * <p>Identical validation contract to {@link JobPauseRequest}: {@code expectedAttempt} is required
 * and 1-based (absent, {@code null} or non-positive is a 400 {@code VALIDATION_ERROR}), and
 * {@code reason} is 1..200 characters with no ISO control character. Component names are exactly
 * {@code expectedAttempt} and {@code reason} - the request body is
 * <code>{"expectedAttempt": 3, "reason": "capacity is free again"}</code> - with no defaulting and no
 * alias. The reason is validated and then discarded: it is never stored, snapshotted, journalled or
 * echoed.</p>
 *
 * @param expectedAttempt the attempt generation the operator observed (1-based fence)
 * @param reason          why the operator is resuming, 1..200 printable characters
 */
public record JobResumeRequest(
        @NotNull @Min(1) Integer expectedAttempt,
        @NotBlank(message = "reason is required")
        @Size(max = 200, message = "reason must be 1..200 characters")
        @Pattern(regexp = PRINTABLE, message = "reason must be 1..200 printable characters")
        String reason) {

    /** No ISO control characters (REQ-02): {@code \p{Cntrl}} covers {@code 0x00-0x1F} and {@code 0x7F}. */
    static final String PRINTABLE = "[^\\p{Cntrl}]*";
}
