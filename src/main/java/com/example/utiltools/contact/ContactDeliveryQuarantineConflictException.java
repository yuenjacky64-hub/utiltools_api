package com.example.utiltools.contact;

/**
 * Raised when an operator reset of a delivery quarantine cannot be applied (REQ-06): the named
 * entry is owned by an in-flight {@code HALF_OPEN} probe, or it is not quarantined at all.
 *
 * <p>Mapped by {@code GlobalExceptionHandler} to HTTP {@code 409} with error code
 * {@code CONTACT_DELIVERY_QUARANTINE_CONFLICT} and a bounded {@code details.kind}. Throwing it is
 * always a no-op on state: the entry is left byte-identical.</p>
 */
public class ContactDeliveryQuarantineConflictException extends RuntimeException {

    /** Stable error code surfaced to clients. */
    public static final String ERROR_CODE = "CONTACT_DELIVERY_QUARANTINE_CONFLICT";

    /** Which refusal this is, so the handler can emit a bounded detail string. */
    public enum Kind {
        /** A {@code HALF_OPEN} probe owns the entry, so no operator can reset it out from under it. */
        PROBE_IN_FLIGHT,
        /** The named entry is {@code CLOSED}: there is no quarantine to reset. */
        NOT_QUARANTINED
    }

    private final Kind kind;
    private final String quarantineId;

    private ContactDeliveryQuarantineConflictException(String message, Kind kind,
            String quarantineId) {
        super(message);
        this.kind = kind;
        this.quarantineId = quarantineId;
    }

    /** The entry is owned by an in-flight {@code HALF_OPEN} probe. */
    public static ContactDeliveryQuarantineConflictException probeInFlight(String quarantineId) {
        return new ContactDeliveryQuarantineConflictException(
                "the delivery quarantine is owned by an in-flight probe", Kind.PROBE_IN_FLIGHT,
                quarantineId);
    }

    /** The entry is {@code CLOSED}, so there is nothing to reset. */
    public static ContactDeliveryQuarantineConflictException notQuarantined(String quarantineId) {
        return new ContactDeliveryQuarantineConflictException(
                "the delivery quarantine is not active", Kind.NOT_QUARANTINED, quarantineId);
    }

    public Kind kind() {
        return kind;
    }

    /** The opaque quarantine id the operator named. */
    public String quarantineId() {
        return quarantineId;
    }
}
