package com.example.utiltools.bulkhead;

/**
 * Thrown when a fenced reset matches the id but not the live state, counter or probe generation.
 *
 * <p>The message is a bounded template (never echoed from the request body) and the accessors expose
 * only bounded scalars, so the resulting {@code 409} details stay identity-free.</p>
 */
public class BulkheadQuarantineConflictException extends RuntimeException {

    /** Why the fence refused the reset. */
    public enum Reason {
        /** The live state is not the state the operator expected. */
        STATE_MISMATCH,
        /** The live consecutive-failure counter is not the counter the operator expected. */
        COUNT_MISMATCH,
        /** A {@code HALF_OPEN} probe is in flight, so the entry may not be cleared. */
        LIVE_PROBE
    }

    private final String quarantineId;
    private final BulkheadQuarantineState actualState;
    private final int actualConsecutiveFailures;
    private final int expectedConsecutiveFailures;
    private final Reason reason;

    public BulkheadQuarantineConflictException(String quarantineId, BulkheadQuarantineState actualState,
                                               int actualConsecutiveFailures,
                                               int expectedConsecutiveFailures, Reason reason) {
        super(buildMessage(reason, actualState, actualConsecutiveFailures));
        this.quarantineId = quarantineId;
        this.actualState = actualState;
        this.actualConsecutiveFailures = actualConsecutiveFailures;
        this.expectedConsecutiveFailures = expectedConsecutiveFailures;
        this.reason = reason;
    }

    private static String buildMessage(Reason reason, BulkheadQuarantineState actualState,
                                       int actualConsecutiveFailures) {
        String message = "Quarantine reset refused: " + reason
                + " (live state " + actualState
                + ", consecutiveFailures " + actualConsecutiveFailures + ")";
        return message.length() <= 200 ? message : message.substring(0, 200);
    }

    public String quarantineId() {
        return quarantineId;
    }

    public BulkheadQuarantineState actualState() {
        return actualState;
    }

    public int actualConsecutiveFailures() {
        return actualConsecutiveFailures;
    }

    public int expectedConsecutiveFailures() {
        return expectedConsecutiveFailures;
    }

    public Reason reason() {
        return reason;
    }
}
