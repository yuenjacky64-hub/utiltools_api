package com.example.utiltools.contact;

/**
 * Raised when an operator reset names a delivery quarantine that is not tracked (REQ-06): the id
 * is unknown, the entry was evicted, or the feature is disabled ({@code
 * utiltools.contact.delivery-quarantine-threshold=0}), in which case no entry is ever tracked.
 *
 * <p>Every one of those cases answers the same {@code 404} with the same body, so the route is no
 * existence oracle over the client identities. Mapped by {@code GlobalExceptionHandler} to HTTP
 * {@code 404} with error code {@code CONTACT_DELIVERY_QUARANTINE_NOT_FOUND}.</p>
 */
public class ContactDeliveryQuarantineNotFoundException extends RuntimeException {

    /** Stable error code surfaced to clients. */
    public static final String ERROR_CODE = "CONTACT_DELIVERY_QUARANTINE_NOT_FOUND";

    public ContactDeliveryQuarantineNotFoundException() {
        super("contact delivery quarantine not found");
    }
}
