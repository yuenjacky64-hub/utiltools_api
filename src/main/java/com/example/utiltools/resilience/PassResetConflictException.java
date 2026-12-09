package com.example.utiltools.resilience;

/**
 * Refusal vocabulary of the maintenance-pass reset route (REQ-02 / REQ-05).
 *
 * <p>{@link CircuitBreaker#reset(String, CircuitState, int)} now refuses with
 * {@link FingerprintResetConflictException}; {@code MaintenancePassGuard#reset} translates that
 * refusal one-for-one into these constants so the pass route's {@code 409 PASS_RESET_CONFLICT}
 * tokens ({@code NOT_OPEN}, {@code FAILURE_COUNT_MISMATCH}, {@code PROBE_LEASE_LIVE}) are unchanged.
 * The detach constants ({@code ATTEMPT_ALIVE}, {@code NO_ABANDONED_ATTEMPT},
 * {@code ATTEMPT_ID_MISMATCH}) are produced only by the guard.
 *
 * <p>Every refusal is raised <em>before</em> the breaker writes an audit row or mutates a machine,
 * so a stale or hostile expectation can never close a fingerprint and can never forge a transition
 * row. The message is assembled only from the normalised fingerprint (at most
 * {@value #MAX_PASS_LENGTH} characters, control characters stripped), {@link CircuitState#name()}
 * values and {@code int} counters, then clamped to {@value #MAX_MESSAGE_LENGTH} characters: no
 * {@link Throwable}, no attempt-body text and no caller free text is ever interpolated.</p>
 */
public final class PassResetConflictException extends RuntimeException {

    /** Hard bound on the whole message; mirrors the breaker's 200-char audit reason bound. */
    public static final int MAX_MESSAGE_LENGTH = 200;

    /** Bound on the echoed pass name inside the message. */
    public static final int MAX_PASS_LENGTH = 40;

    /** Why a reset was refused; the stable token returned in the 409 details. */
    public enum Reason {
        UNKNOWN_PASS,
        PROBE_LEASE_LIVE,
        NOT_OPEN,
        FAILURE_COUNT_MISMATCH,
        ATTEMPT_ALIVE,
        /** A detach found no live abandoned attempt to release (UTILTOOLS-178). */
        NO_ABANDONED_ATTEMPT,
        /** A detach named an attempt id that is not the live abandoned attempt (UTILTOOLS-178). */
        ATTEMPT_ID_MISMATCH
    }

    private final String pass;
    private final CircuitState actualState;
    private final int actualConsecutiveFailures;
    private final int expectedConsecutiveFailures;
    private final Reason reason;

    private PassResetConflictException(String message, String pass, CircuitState actualState,
                                       int actualConsecutiveFailures, int expectedConsecutiveFailures,
                                       Reason reason) {
        super(clamp(message));
        this.pass = pass;
        this.actualState = actualState;
        this.actualConsecutiveFailures = actualConsecutiveFailures;
        this.expectedConsecutiveFailures = expectedConsecutiveFailures;
        this.reason = reason;
    }

    /** Normalised fingerprint (or {@link com.example.utiltools.scheduling.MaintenancePass} name). */
    public String pass() {
        return pass;
    }

    /** The live circuit state of that fingerprint, or {@code null} when it is unknown. */
    public CircuitState actualState() {
        return actualState;
    }

    public int actualConsecutiveFailures() {
        return actualConsecutiveFailures;
    }

    public int expectedConsecutiveFailures() {
        return expectedConsecutiveFailures;
    }

    /** Stable refusal token returned as {@code details.reason} in the 409 body. */
    public Reason reason() {
        return reason;
    }

    /** No machine is tracked for that fingerprint; nothing was created or evicted. */
    public static PassResetConflictException unknownPass(String pass) {
        String key = bounded(pass);
        return new PassResetConflictException("pass reset refused: unknown pass " + key, key, null, 0, 0,
                Reason.UNKNOWN_PASS);
    }

    /** A HALF_OPEN probe is in flight under its live lease; the reset cannot pre-empt it. */
    public static PassResetConflictException probeLeaseLive(String pass, CircuitState actual, int actualFailures) {
        String key = bounded(pass);
        return new PassResetConflictException(
                "pass reset refused: " + key + " has a live HALF_OPEN probe lease", key, actual,
                actualFailures, 0, Reason.PROBE_LEASE_LIVE);
    }

    /** The pass is not {@code OPEN} (or the caller expected something else than {@code OPEN}). */
    public static PassResetConflictException notOpen(String pass, CircuitState actual, int actualFailures,
                                                     CircuitState expected) {
        String key = bounded(pass);
        return new PassResetConflictException("pass reset refused: " + key + " is "
                + stateName(actual) + " with " + actualFailures + " consecutive failures, not "
                + stateName(expected), key, actual, actualFailures, 0, Reason.NOT_OPEN);
    }

    /** The pass moved (failed or recovered again) since the operator read its failure count. */
    public static PassResetConflictException failureCountMismatch(String pass, CircuitState actual,
                                                                  int actualFailures, int expectedFailures) {
        String key = bounded(pass);
        return new PassResetConflictException("pass reset refused: " + key + " expected "
                + expectedFailures + " consecutive failures but found " + actualFailures, key, actual,
                actualFailures, expectedFailures, Reason.FAILURE_COUNT_MISMATCH);
    }

    /** A timed-out attempt for the pass is still alive; closing the circuit would hide it. */
    public static PassResetConflictException attemptAlive(String pass, CircuitState actual, int actualFailures) {
        String key = bounded(pass);
        return new PassResetConflictException("pass reset refused: " + key + " still has a live attempt",
                key, actual, actualFailures, 0, Reason.ATTEMPT_ALIVE);
    }

    /** A detach found no abandoned attempt (or it already exited); nothing was released. */
    public static PassResetConflictException noAbandonedAttempt(String pass, CircuitState actual,
                                                                int actualFailures) {
        String key = bounded(pass);
        return new PassResetConflictException(
                "pass detach refused: " + key + " has no abandoned attempt", key, actual,
                actualFailures, 0, Reason.NO_ABANDONED_ATTEMPT);
    }

    /** A detach named a token that is not the live abandoned attempt; nothing was released. */
    public static PassResetConflictException attemptIdMismatch(String pass, CircuitState actual,
                                                               int actualFailures) {
        String key = bounded(pass);
        return new PassResetConflictException(
                "pass detach refused: " + key + " expected attempt id does not match the live attempt",
                key, actual, actualFailures, 0, Reason.ATTEMPT_ID_MISMATCH);
    }

    /** Bounded echo: at most {@value #MAX_PASS_LENGTH} printable characters. */
    private static String bounded(String pass) {
        String raw = pass == null ? "" : pass;
        StringBuilder printable = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            printable.append(Character.isISOControl(c) ? '?' : c);
        }
        String cleaned = printable.toString().trim();
        return cleaned.length() <= MAX_PASS_LENGTH ? cleaned : cleaned.substring(0, MAX_PASS_LENGTH);
    }

    private static String stateName(CircuitState state) {
        return state == null ? "null" : state.name();
    }

    private static String clamp(String message) {
        return message.length() <= MAX_MESSAGE_LENGTH ? message : message.substring(0, MAX_MESSAGE_LENGTH);
    }
}
