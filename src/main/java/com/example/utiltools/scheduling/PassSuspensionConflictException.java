package com.example.utiltools.scheduling;

import java.time.Instant;

/**
 * Raised when the operator gate cannot be moved as requested (REQ-02 / REQ-03): a duplicate suspend
 * while a gate is active, a resume with a missing or stale token, or a resume with no gate active.
 *
 * <p>Mapped by {@code GlobalExceptionHandler} to HTTP {@code 409} with error code
 * {@value #ERROR_CODE}. Throwing it is always a no-op on state: the gate is unchanged and every
 * pass row — including the {@code AUDIT_CAPACITY} audit trail — is byte-identical.</p>
 */
public class PassSuspensionConflictException extends RuntimeException {

    /** Stable error code surfaced to clients. */
    public static final String ERROR_CODE = "PASS_SUSPENSION_CONFLICT";

    /** Which refusal this is, so the handler can emit a bounded detail string. */
    public enum Kind {
        ALREADY_SUSPENDED,
        TOKEN_MISMATCH,
        NOT_SUSPENDED,
        /** That one pass already has its own gate (REQ-01 per-pass routes). */
        PASS_ALREADY_SUSPENDED,
        /** That one pass still has a live abandoned attempt, so its gate must not be closed. */
        PASS_ATTEMPT_ALIVE,
        /** The process-wide gate is active and therefore governs all eight passes. */
        PROCESS_WIDE_GATE_ACTIVE
    }

    private final Kind kind;
    private final transient Instant suspendedAt;

    private PassSuspensionConflictException(String message, Kind kind, Instant suspendedAt) {
        super(message);
        this.kind = kind;
        this.suspendedAt = suspendedAt;
    }

    /** A gate is already active; the caller must resume it before suspending again. */
    public static PassSuspensionConflictException alreadySuspended(Instant suspendedAt) {
        return new PassSuspensionConflictException(
                "maintenance passes are already suspended", Kind.ALREADY_SUSPENDED, suspendedAt);
    }

    /** The supplied {@code suspensionId} is not the active one. */
    public static PassSuspensionConflictException tokenMismatch(Instant suspendedAt) {
        return new PassSuspensionConflictException(
                "suspensionId does not match the active suspension", Kind.TOKEN_MISMATCH, suspendedAt);
    }

    /** No gate is active, so there is nothing to resume. */
    public static PassSuspensionConflictException notSuspended() {
        return new PassSuspensionConflictException(
                "maintenance passes are not suspended", Kind.NOT_SUSPENDED, null);
    }

    /** That pass already has its own per-pass gate (REQ-01). */
    public static PassSuspensionConflictException passAlreadySuspended(Instant suspendedAt) {
        return new PassSuspensionConflictException(
                "pass is already suspended", Kind.PASS_ALREADY_SUSPENDED, suspendedAt);
    }

    /** That pass's timed-out attempt is still alive, so closing its gate would hide the danger. */
    public static PassSuspensionConflictException passAttemptAlive() {
        return new PassSuspensionConflictException(
                "pass has a live abandoned attempt; detach it before suspending",
                Kind.PASS_ATTEMPT_ALIVE, null);
    }

    /** The process-wide gate is active, so per-pass gate state cannot be moved. */
    public static PassSuspensionConflictException processWideGateActive(Instant suspendedAt) {
        return new PassSuspensionConflictException(
                "the process-wide gate is active", Kind.PROCESS_WIDE_GATE_ACTIVE, suspendedAt);
    }

    public Kind kind() {
        return kind;
    }

    /** When the still-active gate was opened, or {@code null} when no gate is active. */
    public Instant suspendedAt() {
        return suspendedAt;
    }
}
