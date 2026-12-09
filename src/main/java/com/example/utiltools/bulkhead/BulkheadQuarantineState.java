package com.example.utiltools.bulkhead;

/**
 * State of one client's quarantine entry in the process-wide bulkhead registry.
 *
 * <p>{@link #CLOSED} is the normal state: the client is admitted (or rejected for capacity) exactly as
 * before quarantine existed. {@link #OPEN} means the client lost its bounded wait
 * {@code utiltools.bulkhead.quarantine-threshold} times in a row, so every attempt now fails fast
 * without inserting a wait lane or consuming a permit. {@link #HALF_OPEN} means exactly one probe has
 * been admitted after the cooldown elapsed: a granted probe closes the entry, a timed-out probe opens
 * it again.</p>
 */
public enum BulkheadQuarantineState {

    /** Normal admission: no quarantine in force. */
    CLOSED,

    /** Fast-fail window: attempts are refused until {@code nextProbeAt}. */
    OPEN,

    /** One probe attempt is admitted: no other attempt for that client is. */
    HALF_OPEN
}
