package com.example.utiltools.contact;

/**
 * Raised when a non-idempotent contact admission — submit, retry, redrive, deadline extension, a
 * resume or a due automatic retry — is refused because the caller's delivery identity is under an
 * open delivery quarantine (REQ-03 / REQ-04).
 *
 * <p>The fence runs before any admission capacity is reserved, so a refusal is side-effect free:
 * no row, idempotency mapping, attempt generation, journal entry, quota charge, pending slot,
 * redrive budget, lane entry or delivery-quarantine entry is created or mutated. An
 * already-admitted attempt is unaffected.</p>
 *
 * <p>Mapped by {@code GlobalExceptionHandler} to HTTP {@code 429} with error code
 * {@code CONTACT_DELIVERY_QUARANTINED} and a {@code Retry-After} header in whole seconds. The body
 * carries only the opaque {@code quarantineId}, the bounded {@code retryAfterSeconds} and the
 * effective {@code threshold} — never the client key, a submission id or any payload.</p>
 */
public class ContactDeliveryQuarantinedException extends RuntimeException {

    /** Stable error code surfaced to clients. */
    public static final String ERROR_CODE = "CONTACT_DELIVERY_QUARANTINED";

    private final String quarantineId;
    private final int retryAfterSeconds;
    private final int threshold;

    private ContactDeliveryQuarantinedException(String quarantineId, int retryAfterSeconds,
            int threshold) {
        super("contact delivery is quarantined for this client: try again later");
        this.quarantineId = quarantineId;
        this.retryAfterSeconds = retryAfterSeconds;
        this.threshold = threshold;
    }

    /**
     * The client's delivery quarantine is open (or a half-open probe is in flight), so the
     * admission is refused.
     *
     * @param quarantineId opaque quarantine token, never derived from the client key
     * @param retryAfterSeconds whole seconds until the next probe is eligible, at least 1
     * @param threshold the effective consecutive-failure threshold that opened the quarantine
     */
    public static ContactDeliveryQuarantinedException quarantined(String quarantineId,
            int retryAfterSeconds, int threshold) {
        return new ContactDeliveryQuarantinedException(quarantineId, retryAfterSeconds, threshold);
    }

    /** The opaque quarantine id of the refusing entry. */
    public String quarantineId() {
        return quarantineId;
    }

    /** Whole seconds until the client may be admitted again (the {@code Retry-After} value). */
    public int retryAfterSeconds() {
        return retryAfterSeconds;
    }

    /** The effective {@code utiltools.contact.delivery-quarantine-threshold}. */
    public int threshold() {
        return threshold;
    }
}
