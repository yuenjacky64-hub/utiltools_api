package com.example.utiltools.contact;

import java.time.Instant;

/**
 * One payload-free purge tombstone (REQ-03 / REQ-04): the audited trace a legal purge leaves
 * behind after the {@code DEAD_LETTERED} row, its idempotency mapping and its quota charge are
 * gone from the registry.
 *
 * <p>{@code submissionId} is the reclaimed id, {@code attempt} the exact generation that was
 * fenced, {@code priorStatus} the status the row held when the purge was accepted (always
 * {@link ContactStatus#DEAD_LETTERED}), {@code redrives} the redrive budget the row had spent, and
 * {@code purgedAt} the instant the tombstone was appended. The record deliberately carries no
 * name, email, message or fingerprint, so listing the tombstone log cannot widen the exposure of
 * the submission payload.</p>
 */
public record ContactPurgeRecord(
        String submissionId,
        int attempt,
        ContactStatus priorStatus,
        int redrives,
        Instant purgedAt) {
}
