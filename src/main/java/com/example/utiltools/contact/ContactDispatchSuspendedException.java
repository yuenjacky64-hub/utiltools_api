package com.example.utiltools.contact;

import java.time.Instant;

/**
 * Raised when a contact dispatch admission — a new submit, a retry, a redrive or a due automatic
 * retry — is refused because the process-wide operator gate is closed (REQ-02 / REQ-03).
 *
 * <p>The refusal happens before any admission capacity is reserved, so nothing is mutated by the
 * time this is thrown: no attempt is admitted, no {@code DISPATCHING} status is set, no execution
 * lease is stamped, no {@code CONTACT_SUBMIT} journal entry is opened, no {@code maxAttempts} is
 * extended, no redrive is spent, no idempotency mapping is written and no quota slot is charged
 * (INV-CQ1). An already-admitted {@code QUEUED} / {@code DISPATCHING} attempt is unaffected
 * (REQ-04).</p>
 *
 * <p>Mapped by {@code GlobalExceptionHandler} to HTTP {@code 409} with error code
 * {@code CONTACT_DISPATCH_SUSPENDED}. The body carries only the instant the suspension was opened —
 * never the release token and never the operator's reason.</p>
 */
public class ContactDispatchSuspendedException extends RuntimeException {

    private final transient Instant suspendedAt;

    private ContactDispatchSuspendedException(Instant suspendedAt) {
        super("contact dispatch admissions are suspended");
        this.suspendedAt = suspendedAt;
    }

    /** The gate is closed; {@code suspendedAt} is when the active suspension was opened. */
    public static ContactDispatchSuspendedException suspended(Instant suspendedAt) {
        return new ContactDispatchSuspendedException(suspendedAt);
    }

    /** When the still-active suspension was opened. */
    public Instant suspendedAt() {
        return suspendedAt;
    }
}
