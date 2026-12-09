package com.example.utiltools.resilience;

/**
 * Refusal vocabulary of the per-fingerprint operator reset,
 * {@link CircuitBreaker#reset(String, CircuitState, int)} (REQ-03).
 *
 * <p>Every refusal is raised <em>before</em> the breaker writes an audit row or mutates a machine,
 * so a stale or hostile expectation can never close a fingerprint and can never forge a transition
 * row. The message is assembled only from the normalised fingerprint (at most
 * {@value #MAX_FINGERPRINT_LENGTH} characters, control characters stripped),
 * {@link CircuitState#name()} values and {@code int} counters, then clamped to
 * {@value #MAX_MESSAGE_LENGTH} characters: no {@link Throwable}, no attempt-body text and no caller
 * free text is ever interpolated.</p>
 *
 * <p>This is the fingerprint route's own vocabulary: its reason tokens are
 * {@code UNKNOWN_PASS}, {@code STATE_MISMATCH}, {@code COUNT_MISMATCH} and {@code LIVE_PROBE}. The
 * maintenance-pass route keeps {@link PassResetConflictException}; the guard that drives both
 * translates this exception instead of duplicating the checks.</p>
 */
public final class FingerprintResetConflictException extends RuntimeException {

    /** Hard bound on the whole message; mirrors the breaker's 200-char audit reason bound. */
    public static final int MAX_MESSAGE_LENGTH = 200;

    /** Bound on the echoed fingerprint inside the message. */
    public static final int MAX_FINGERPRINT_LENGTH = 40;

    /** Why the reset was refused; the stable token returned in the 409 details. */
    public enum Reason {
        /** No machine is tracked for that fingerprint; nothing was created or evicted. */
        UNKNOWN_PASS,
        /** The machine is not {@code OPEN} (or the caller expected something else than {@code OPEN}). */
        STATE_MISMATCH,
        /** The machine moved since the operator read its consecutive-failure count. */
        COUNT_MISMATCH,
        /** A {@code HALF_OPEN} probe is in flight under its live lease; the reset cannot pre-empt it. */
        LIVE_PROBE
    }

    private final String fingerprint;
    private final CircuitState actualState;
    private final int actualConsecutiveFailures;
    private final CircuitState expectedState;
    private final int expectedConsecutiveFailures;
    private final Reason reason;

    private FingerprintResetConflictException(String message, String fingerprint,
                                              CircuitState actualState,
                                              int actualConsecutiveFailures,
                                              CircuitState expectedState,
                                              int expectedConsecutiveFailures,
                                              Reason reason) {
        super(clamp(message));
        this.fingerprint = fingerprint;
        this.actualState = actualState;
        this.actualConsecutiveFailures = actualConsecutiveFailures;
        this.expectedState = expectedState;
        this.expectedConsecutiveFailures = expectedConsecutiveFailures;
        this.reason = reason;
    }

    /** Normalised fingerprint the refused reset named; never attempts to open a row. */
    public String fingerprint() {
        return fingerprint;
    }

    /** The live circuit state of that fingerprint, or {@code null} when it is unknown. */
    public CircuitState actualState() {
        return actualState;
    }

    public int actualConsecutiveFailures() {
        return actualConsecutiveFailures;
    }

    /** The state the caller expected, or {@code null} when the request did not settle on one. */
    public CircuitState expectedState() {
        return expectedState;
    }

    public int expectedConsecutiveFailures() {
        return expectedConsecutiveFailures;
    }

    /** Stable refusal token returned as {@code details.reason} in the 409 body. */
    public Reason reason() {
        return reason;
    }

    /** No machine is tracked for that fingerprint; nothing was created or evicted. */
    public static FingerprintResetConflictException unknownPass(String fingerprint) {
        String key = bounded(fingerprint);
        return new FingerprintResetConflictException("pass reset refused: unknown pass " + key,
                key, null, 0, CircuitState.OPEN, 0, Reason.UNKNOWN_PASS);
    }

    /** A HALF_OPEN probe is in flight under its live lease; the reset cannot pre-empt it. */
    public static FingerprintResetConflictException liveProbe(String fingerprint, CircuitState actual,
                                                              int actualFailures) {
        String key = bounded(fingerprint);
        return new FingerprintResetConflictException(
                "pass reset refused: " + key + " has a live HALF_OPEN probe lease", key, actual,
                actualFailures, CircuitState.OPEN, 0, Reason.LIVE_PROBE);
    }

    /** The fingerprint is not {@code OPEN} (or the caller expected something else than {@code OPEN}). */
    public static FingerprintResetConflictException stateMismatch(String fingerprint,
                                                                 CircuitState actual,
                                                                 int actualFailures,
                                                                 CircuitState expected) {
        String key = bounded(fingerprint);
        return new FingerprintResetConflictException("pass reset refused: " + key + " is "
                + stateName(actual) + " with " + actualFailures + " consecutive failures, not "
                + stateName(expected), key, actual, actualFailures, expected, 0,
                Reason.STATE_MISMATCH);
    }

    /** The fingerprint moved (failed or recovered again) since the operator read its failure count. */
    public static FingerprintResetConflictException countMismatch(String fingerprint,
                                                                  CircuitState actual,
                                                                  int actualFailures,
                                                                  int expectedFailures) {
        String key = bounded(fingerprint);
        return new FingerprintResetConflictException("pass reset refused: " + key + " expected "
                + expectedFailures + " consecutive failures but found " + actualFailures, key, actual,
                actualFailures, CircuitState.OPEN, expectedFailures, Reason.COUNT_MISMATCH);
    }

    /** Bounded echo: at most {@value #MAX_FINGERPRINT_LENGTH} printable characters. */
    private static String bounded(String fingerprint) {
        String raw = fingerprint == null ? "" : fingerprint;
        StringBuilder printable = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            printable.append(Character.isISOControl(c) ? '?' : c);
        }
        String cleaned = printable.toString().trim();
        return cleaned.length() <= MAX_FINGERPRINT_LENGTH
                ? cleaned
                : cleaned.substring(0, MAX_FINGERPRINT_LENGTH);
    }

    private static String stateName(CircuitState state) {
        return state == null ? "null" : state.name();
    }

    private static String clamp(String message) {
        return message.length() <= MAX_MESSAGE_LENGTH
                ? message
                : message.substring(0, MAX_MESSAGE_LENGTH);
    }
}
