package com.example.utiltools.contact;

import java.time.Instant;

/**
 * One payload-free operator-abort record (REQ-05): the audited trace a winning
 * {@code POST /api/v1/utils/contact/submissions/{id}/abort} appends to the bounded in-memory
 * abort log.
 *
 * <p>The record is the whole schema of the abort log: {@code submissionId} is the quarantined id,
 * {@code attempt} the exact generation that was fenced, {@code previousStatus} the status the row
 * held when the abort won (always {@link ContactStatus#DISPATCHING}), {@code status} the state it
 * moved to (always {@link ContactStatus#DEAD_LETTERED}), {@code redrives} the redrive count the
 * row had spent at abort time, {@code reason} the caller's validated operator reason and
 * {@code abortedAt} the instant the record was appended. It deliberately carries no name, email,
 * message, message length, idempotency key or client key, so reading the abort log can never
 * widen the exposure of the submission payload.</p>
 */
public record ContactAbortRecord(
        String submissionId,
        int attempt,
        ContactStatus previousStatus,
        ContactStatus status,
        int redrives,
        String reason,
        Instant abortedAt) {
}
