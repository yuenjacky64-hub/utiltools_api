package com.example.utiltools.contact;

/**
 * Raised when a client already holds {@code utiltools.contact.max-active-submissions-per-client}
 * non-terminal ({@code QUEUED} or {@code DISPATCHING}) contact submissions (REQ-02), so one
 * caller can never occupy the whole {@code workerCount + queueCapacity} gate.
 *
 * <p>Every refusal happens before any registry row, idempotency mapping, pending counter, quota
 * slot or dispatch slot is touched, so the refused call leaves the registry byte-for-byte as it
 * was. What the audit trail sees is per entry point (REQ-04 / DOD-03):</p>
 *
 * <ul>
 *   <li>{@code submit(...)} — refused before any {@code CONTACT_SUBMIT} journal entry exists, so a
 *       rejected submission writes no audit row at all.</li>
 *   <li>{@code retry(...)}, {@code redrive(...)} and the automatic retry — the durable submission is
 *       untouched, but the refused attempt is still audited: exactly one {@code CONTACT_SUBMIT}
 *       entry is opened and immediately closed with {@code CONTACT_QUOTA_EXCEEDED} (or
 *       {@code CONTACT_QUEUE_FULL} when the global gate, not the quota, refused), so no
 *       {@code PENDING} entry is ever left behind.</li>
 * </ul>
 *
 * <p>The message carries only the two bounded integers: no client key, no submission id and no
 * payload fragment, so the 429 body cannot be used to enumerate another client's activity (the
 * {@code JobQuotaExceededException} contract in {@code jobs}).</p>
 *
 * <p>Handled by the dedicated row in {@code GlobalExceptionHandler}:
 * {@code @ExceptionHandler(ContactQuotaExceededException.class) → 429, "CONTACT_QUOTA_EXCEEDED"}.</p>
 */
public class ContactQuotaExceededException extends RuntimeException {

    private final int limit;
    private final int activeSubmissions;

    public ContactQuotaExceededException(int limit, int activeSubmissions) {
        super("Active contact submission quota exceeded: active=" + activeSubmissions
                + ", limit=" + limit);
        this.limit = limit;
        this.activeSubmissions = activeSubmissions;
    }

    /** The configured per-client ceiling that was reached. */
    public int limit() {
        return limit;
    }

    /** The client's non-terminal submission count observed at the refused admission. */
    public int activeSubmissions() {
        return activeSubmissions;
    }
}
