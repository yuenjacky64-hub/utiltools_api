package com.example.utiltools.contact;

/**
 * Raised when a client already holds {@code utiltools.contact.max-active-submissions-per-client}
 * non-terminal ({@code QUEUED} or {@code DISPATCHING}) contact submissions (REQ-02): a further
 * submit, retry, redrive or automatic retry for that client is refused before any registry row,
 * idempotency mapping, pending counter or {@code CONTACT_SUBMIT} journal entry is touched, so one
 * caller can never occupy the whole {@code workerCount + queueCapacity} gate.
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
