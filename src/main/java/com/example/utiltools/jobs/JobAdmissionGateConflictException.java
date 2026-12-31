package com.example.utiltools.jobs;

import java.time.Instant;

/**
 * Raised when the job admission suspension gate cannot be moved as requested (REQ-01): a duplicate
 * suspend while the gate is already closed, a resume whose {@code suspensionId} is not the active
 * token, or a resume while no gate is active.
 *
 * <p>Mapped by {@code GlobalExceptionHandler} to HTTP {@code 409} with error code
 * {@code JOB_ADMISSION_GATE_CONFLICT} and a bounded {@code details.kind} plus
 * {@code details.suspendedAt}. Throwing it is always a no-op on state: the gate snapshot is
 * unchanged and every job row is byte-identical.</p>
 */
public class JobAdmissionGateConflictException extends RuntimeException {

    /** Stable error code surfaced to clients. */
    public static final String ERROR_CODE = "JOB_ADMISSION_GATE_CONFLICT";

    /** Which refusal this is, so the handler can emit a bounded detail string. */
    public enum Kind {
        ALREADY_SUSPENDED,
        TOKEN_MISMATCH,
        NOT_SUSPENDED
    }

    private final Kind kind;
    private final transient Instant suspendedAt;

    private JobAdmissionGateConflictException(String message, Kind kind, Instant suspendedAt) {
        super(message);
        this.kind = kind;
        this.suspendedAt = suspendedAt;
    }

    /** The gate is already closed; the caller must resume it before suspending again. */
    public static JobAdmissionGateConflictException alreadySuspended(Instant suspendedAt) {
        return new JobAdmissionGateConflictException(
                "job admission is already suspended", Kind.ALREADY_SUSPENDED, suspendedAt);
    }

    /** The supplied {@code suspensionId} is not the active token. */
    public static JobAdmissionGateConflictException tokenMismatch(Instant suspendedAt) {
        return new JobAdmissionGateConflictException(
                "suspensionId does not match the active suspension", Kind.TOKEN_MISMATCH,
                suspendedAt);
    }

    /** No gate is active, so there is nothing to resume. */
    public static JobAdmissionGateConflictException notSuspended() {
        return new JobAdmissionGateConflictException(
                "job admission is not suspended", Kind.NOT_SUSPENDED, null);
    }

    public Kind kind() {
        return kind;
    }

    /** When the still-active gate was opened, or {@code null} when no gate is active. */
    public Instant suspendedAt() {
        return suspendedAt;
    }
}
