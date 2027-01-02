package com.example.utiltools.contact;

/**
 * Raised when a client already holds {@code utiltools.contact.max-pending-submissions-per-client}
 * contact submissions that carry a pending dispatch slot (REQ-02, this task), so one caller can
 * never occupy the whole {@code workerCount + queueCapacity} pending gate while other clients still
 * have room.
 *
 * <p>Every refusal happens before any registry row, idempotency mapping, pending counter, quota
 * slot or dispatch slot is touched, so the refused call leaves the registry byte-for-byte as it
 * was. What the audit trail sees is per entry point (REQ-04 / DOD-04):</p>
 *
 * <ul>
 *   <li>{@code submit(...)} — refused before any {@code CONTACT_SUBMIT} journal entry exists, so a
 *       rejected submission writes no audit row at all.</li>
 *   <li>{@code retry(...)}, {@code redrive(...)} and {@code extendDeadline(...)} — the durable
 *       submission is untouched, and the refused attempt is recorded like a quota refusal: exactly
 *       one {@code CONTACT_SUBMIT} entry is opened and immediately closed with
 *       {@code CONTACT_PENDING_LIMIT_EXCEEDED}.</li>
 *   <li>{@code resume(...)} and the automatic retry — refused with no journal entry at all; the
 *       {@code PAUSED} / {@code FAILED} row is restored byte-identically.</li>
 * </ul>
 *
 * <p>The message carries only the two bounded integers: no client key, no submission id and no
 * payload fragment, so the 429 body cannot be used to enumerate another client's activity (the
 * {@link ContactQuotaExceededException} contract).</p>
 *
 * <p>Handled by the dedicated row in {@code GlobalExceptionHandler}:
 * {@code @ExceptionHandler(ContactPendingLimitExceededException.class) → 429,
 * "CONTACT_PENDING_LIMIT_EXCEEDED"}.</p>
 */
public class ContactPendingLimitExceededException extends RuntimeException {

    private final int limit;
    private final int pending;

    public ContactPendingLimitExceededException(int limit, int pending) {
        super("Pending contact submission limit exceeded: pending=" + pending
                + ", limit=" + limit);
        this.limit = limit;
        this.pending = pending;
    }

    /** The configured per-client pending ceiling that was reached. */
    public int limit() {
        return limit;
    }

    /** The client's pending-slot count observed at the refused admission. */
    public int pending() {
        return pending;
    }
}
