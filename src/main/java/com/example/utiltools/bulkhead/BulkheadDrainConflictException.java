package com.example.utiltools.bulkhead;

import java.time.Instant;

/**
 * Raised when the operator drain gate cannot be moved as requested (REQ-04): a duplicate suspend
 * while the gate is already closed, a resume whose {@code drainId} is not the active token, or a
 * resume while no gate is active.
 *
 * <p>Mapped by {@code GlobalExceptionHandler} to HTTP {@code 409} with error code
 * {@code BULKHEAD_DRAIN_CONFLICT} and a bounded {@code details.kind} plus
 * {@code details.drainedAt}. Throwing it is always a no-op on state: the gate snapshot, the
 * counters, the live permits and the quarantine registry are byte-identical afterwards, and a
 * refused suspend never discloses the live {@code drainId}.</p>
 */
public class BulkheadDrainConflictException extends RuntimeException {

    /** Stable error code surfaced to clients. */
    public static final String ERROR_CODE = "BULKHEAD_DRAIN_CONFLICT";

    /** Which refusal this is, so the handler can emit a bounded detail string. */
    public enum Kind {
        /** A gate is already closed; it must be resumed before suspending again. */
        ALREADY_DRAINING,
        /** No gate is active, so there is nothing to resume. */
        NOT_DRAINING,
        /** The supplied {@code drainId} is not the active token (wrong or already retired). */
        TOKEN_MISMATCH
    }

    private final Kind kind;
    private final transient Instant drainedAt;

    private BulkheadDrainConflictException(String message, Kind kind, Instant drainedAt) {
        super(message);
        this.kind = kind;
        this.drainedAt = drainedAt;
    }

    /** The gate is already closed; the caller must resume it before suspending again. */
    public static BulkheadDrainConflictException alreadyDraining(Instant drainedAt) {
        return new BulkheadDrainConflictException(
                "bulkhead is already draining", Kind.ALREADY_DRAINING, drainedAt);
    }

    /** No gate is active, so there is nothing to resume. */
    public static BulkheadDrainConflictException notDraining() {
        return new BulkheadDrainConflictException(
                "bulkhead is not draining", Kind.NOT_DRAINING, null);
    }

    /** The supplied {@code drainId} is not the active token. */
    public static BulkheadDrainConflictException tokenMismatch(Instant drainedAt) {
        return new BulkheadDrainConflictException(
                "drainId does not match the active drain", Kind.TOKEN_MISMATCH, drainedAt);
    }

    public Kind kind() {
        return kind;
    }

    /** When the still-active gate was closed, or {@code null} when no gate is active. */
    public Instant drainedAt() {
        return drainedAt;
    }
}
