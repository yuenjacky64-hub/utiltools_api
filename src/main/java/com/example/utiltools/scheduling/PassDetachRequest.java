package com.example.utiltools.scheduling;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * Body of {@code POST /api/v1/utils/maintenance/passes/{pass}/detach} (REQ-04).
 *
 * <p>The operator names the exact abandoned attempt it observed through
 * {@code GET /passes} ({@code abandonedAttemptId}) and states why it is detaching. A missing,
 * blank, oversized or non-printable component is a {@code 400 VALIDATION_ERROR} before the guard is
 * touched, so a malformed body can never release a slot; a well-formed body naming a stale token or
 * a pass with no abandoned attempt is a {@code 409 PASS_RESET_CONFLICT} with no state change.</p>
 *
 * <p>{@code reason} is validated and dropped: it is never stored, echoed or journaled, because the
 * maintenance guard owns only its bounded in-memory {@code AuditTrail} (REQ-06).</p>
 */
@Schema(name = "MaintenancePassDetachRequest",
        description = "Operator fence naming the abandoned maintenance pass attempt to release")
public record PassDetachRequest(
        @Schema(description = "Identifier of the abandoned attempt as last reported by GET /passes",
                example = "CONTACT_REAP_SCHEDULED-7")
        @NotBlank(message = "expectedAttemptId is required")
        @Size(max = MaintenancePassGuard.MAX_ATTEMPT_ID_LENGTH,
                message = "expectedAttemptId must be 1..64 characters")
        @Pattern(regexp = PRINTABLE, message = "expectedAttemptId must be 1..64 printable characters")
        String expectedAttemptId,

        @Schema(description = "Why the attempt is being detached, 1..200 printable characters",
                example = "body ignores interruption, recycling the pass")
        @NotBlank(message = "reason is required")
        @Size(max = MaintenancePassGuard.MAX_REASON_LENGTH,
                message = "reason must be 1..200 characters")
        @Pattern(regexp = SuspendRequest.PRINTABLE, message = "reason must be 1..200 printable characters")
        String reason
) {

    /** No ISO control characters (REQ-04): {@code \p{Cntrl}} covers {@code 0x00-0x1F} and {@code 0x7F}. */
    static final String PRINTABLE = "[^\\p{Cntrl}]*";
}
