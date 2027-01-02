package com.example.utiltools.jobs;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * Body of {@code POST /api/v1/utils/jobs/{jobId}/restart} (REQ-01): the operator's generation fence
 * plus the reason the cancelled job is being restarted.
 *
 * <p>{@code expectedAttempt} is required and 1-based, so an absent, {@code null} or non-positive
 * generation is a 400 {@code VALIDATION_ERROR} before the service sees it. {@code reason} follows
 * the repo's canonical operator-reason contract: 1..200 characters and no ISO control character, so
 * an operator string can never forge a log line or split a response header. Component names are
 * exactly {@code expectedAttempt} and {@code reason} - the request body is
 * <code>{"expectedAttempt": 1, "reason": "cancelled by mistake"}</code> - with no defaulting and no
 * alias.</p>
 *
 * @param expectedAttempt the attempt generation the operator observed (1-based fence)
 * @param reason          why the operator is restarting, 1..200 printable characters
 */
public record JobRestartRequest(
        @NotNull @Min(1) Integer expectedAttempt,
        @NotBlank(message = "reason is required")
        @Size(max = 200, message = "reason must be 1..200 characters")
        @Pattern(regexp = JobForceCancelRequest.PRINTABLE,
                message = "reason must be 1..200 printable characters")
        String reason) {
}
