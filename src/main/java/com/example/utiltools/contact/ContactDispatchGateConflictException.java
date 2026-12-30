package com.example.utiltools.contact;

import java.time.Instant;

/**
 * Raised when the contact dispatch suspension gate cannot be moved as requested (REQ-01): a
 * duplicate suspend while the gate is already closed, a resume whose {@code suspensionId} is not
 * the active token, or a resume while no gate is active.
 *
 * <p>Mapped by {@code GlobalExceptionHandler} to HTTP {@code 409} with error code
 * {@code CONTACT_DISPATCH_GATE_CONFLICT} and a bounded {@code details.kind} plus
 * {@code details.suspendedAt}. Throwing it is always a no-op on state: the gate snapshot is
 * unchanged and every submission row is byte-identical.</p>
 */
public class ContactDispatchGateConflictException extends RuntimeException {

    /** Stable error code surfaced to clients. */
    public static final String ERROR_CODE = "CONTACT_DISPATCH_GATE_CONFLICT";

    /** Which refusal this is, so the handler can emit a bounded detail string. */
    public enum Kind {
        ALREADY_SUSPENDED,
        TOKEN_MISMATCH,
        NOT_SUSPENDED,
        /** REQ-05: a per-client gate cannot be opened while the process-wide gate is active. */
        PROCESS_WIDE_GATE_ACTIVE,
        /** REQ-05: the bounded per-client gate map is full; nothing is evicted. */
        CLIENT_GATE_CAPACITY_EXCEEDED
    }

    private final Kind kind;
    private final transient Instant suspendedAt;

    private ContactDispatchGateConflictException(String message, Kind kind, Instant suspendedAt) {
        super(message);
        this.kind = kind;
        this.suspendedAt = suspendedAt;
    }

    /** The gate is already closed; the caller must resume it before suspending again. */
    public static ContactDispatchGateConflictException alreadySuspended(Instant suspendedAt) {
        return new ContactDispatchGateConflictException(
                "contact dispatch is already suspended", Kind.ALREADY_SUSPENDED, suspendedAt);
    }

    /** The supplied {@code suspensionId} is not the active token. */
    public static ContactDispatchGateConflictException tokenMismatch(Instant suspendedAt) {
        return new ContactDispatchGateConflictException(
                "suspensionId does not match the active suspension", Kind.TOKEN_MISMATCH,
                suspendedAt);
    }

    /** No gate is active, so there is nothing to resume. */
    public static ContactDispatchGateConflictException notSuspended() {
        return new ContactDispatchGateConflictException(
                "contact dispatch is not suspended", Kind.NOT_SUSPENDED, null);
    }

    /**
     * REQ-05: the process-wide gate is live, so no per-client gate may be opened under it. The
     * carried instant is the process-wide gate's own opening instant, which the
     * {@code GET /api/v1/utils/contact/dispatch} route already publishes.
     */
    public static ContactDispatchGateConflictException processWideGateActive(Instant suspendedAt) {
        return new ContactDispatchGateConflictException(
                "a per-client gate cannot be opened while the process-wide gate is suspended",
                Kind.PROCESS_WIDE_GATE_ACTIVE, suspendedAt);
    }

    /**
     * REQ-05: the per-client gate map is at its bounded capacity, so the request is refused
     * instead of evicting a live gate. No instant is carried: the refusal belongs to no gate.
     */
    public static ContactDispatchGateConflictException clientGateCapacityExceeded(
            int maxClientDispatchGates) {
        return new ContactDispatchGateConflictException(
                "the per-client dispatch gate capacity is exhausted: "
                        + "utiltools.contact.max-client-dispatch-gates=" + maxClientDispatchGates,
                Kind.CLIENT_GATE_CAPACITY_EXCEEDED, null);
    }

    public Kind kind() {
        return kind;
    }

    /** When the still-active gate was opened, or {@code null} when no gate is active. */
    public Instant suspendedAt() {
        return suspendedAt;
    }
}
