package com.example.utiltools.contact;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;

/**
 * Snapshot of a contact submission as returned by every {@code /api/v1/utils/contact/submissions}
 * route and wrapped unchanged in the standard {@code ApiResponse} envelope:
 *
 * <ul>
 *   <li>{@code id} — the submission identifier</li>
 *   <li>{@code status} — the current {@link ContactStatus} of the attempt below</li>
 *   <li>{@code name} / {@code email} / {@code message} — the trimmed payload the submission was
 *       registered with; preserved untouched on {@code FAILED} so a later retry re-sends exactly
 *       what was first submitted (REQ-07)</li>
 *   <li>{@code idempotencyKey} — the caller key when one was supplied; omitted from JSON when
 *       absent</li>
 *   <li>{@code attempt} — the 1-based attempt number of the {@code currentAttempt}; this is the
 *       generation that fences every worker write</li>
 *   <li>{@code maxAttempts} — the retry budget; {@code retry} is legal only while
 *       {@code attempt < maxAttempts} and the status is {@code FAILED}</li>
 *   <li>{@code currentAttempt} — the full {@link ContactAttempt} record of the attempt below</li>
 *   <li>{@code deadlineAt} — the total-life bound ({@code admittedAt + deadlineSeconds}) when one
 *       applies; set at admission and moved only by an operator deadline extension
 *       ({@code POST /{id}/deadline/extend}), never by retry, redrive or heartbeat, omitted from
 *       JSON when no bound applies</li>
 *   <li>{@code pausedAt} / {@code pauseReason} — operator pause bookkeeping (REQ-05): stamped by
 *       {@code POST /{id}/pause}, present only while the row is {@code PAUSED} and omitted from
 *       JSON otherwise (cleared on resume and on any terminal transition). Neither field carries
 *       any payload or client-key data.</li>
 * </ul>
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ContactSubmissionResponse(
        String id,
        ContactStatus status,
        String name,
        String email,
        String message,
        String idempotencyKey,
        int attempt,
        int maxAttempts,
        ContactAttempt currentAttempt,
        Instant deadlineAt,
        Instant pausedAt,
        String pauseReason
) {

    /**
     * Backward-compatible constructor for the call sites that predate the operator pause: such a
     * snapshot carries no pause bookkeeping and serializes exactly as before.
     */
    public ContactSubmissionResponse(String id, ContactStatus status, String name, String email,
            String message, String idempotencyKey, int attempt, int maxAttempts,
            ContactAttempt currentAttempt, Instant deadlineAt) {
        this(id, status, name, email, message, idempotencyKey, attempt, maxAttempts,
                currentAttempt, deadlineAt, null, null);
    }

    /**
     * Backward-compatible constructor for the call sites that predate the total-life bound: such a
     * snapshot carries no {@code deadlineAt} and serializes exactly as before.
     */
    public ContactSubmissionResponse(String id, ContactStatus status, String name, String email,
            String message, String idempotencyKey, int attempt, int maxAttempts,
            ContactAttempt currentAttempt) {
        this(id, status, name, email, message, idempotencyKey, attempt, maxAttempts,
                currentAttempt, null);
    }
}
