package com.example.utiltools.contact;

import java.time.Instant;

/**
 * One payload-free operator deadline-extension record (REQ-05): the audited trace a winning
 * {@code POST /api/v1/utils/contact/submissions/{id}/deadline/extend} appends to the bounded
 * in-memory extension log.
 *
 * <p>The record is the whole schema of the extension log: {@code submissionId} is the revived id,
 * {@code previousAttempt} the deadline-failed generation the operator fenced, {@code attempt} the
 * generation the extension admitted ({@code previousAttempt + 1}), {@code previousDeadlineAt} the
 * passed bound that was extended, {@code newDeadlineAt} the fresh {@code now + extensionSeconds}
 * bound, {@code deadlineExtensions} the count the row had spent after this win, {@code reason} the
 * caller's validated operator reason and {@code extendedAt} the instant the record was appended.
 * It deliberately carries no name, email, message, message length, idempotency key or client key,
 * so reading the extension log can never widen the exposure of the submission payload (INV-EX4).
 * A refused extension (409 or 429) appends no record at all, so the log is exactly the set of
 * winning calls.</p>
 */
public record ContactDeadlineExtensionRecord(
        String submissionId,
        int previousAttempt,
        int attempt,
        Instant previousDeadlineAt,
        Instant newDeadlineAt,
        int deadlineExtensions,
        String reason,
        Instant extendedAt) {
}
