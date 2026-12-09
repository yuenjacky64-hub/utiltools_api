package com.example.utiltools.bulkhead;

/**
 * Why a quarantine entry moved between two {@link BulkheadQuarantineState} values.
 *
 * <p>Serialised as its {@link #name()}. Registry eviction is a bookkeeping event, not a state
 * transition, so it deliberately has no trigger token: an evicted client simply stops being tracked.</p>
 */
public enum BulkheadQuarantineTrigger {

    /** {@code consecutiveFailures} reached the configured threshold: {@code CLOSED -> OPEN}. */
    TIMEOUT_THRESHOLD,

    /** The cooldown elapsed and exactly one probe was admitted: {@code OPEN -> HALF_OPEN}. */
    PROBE_GRANTED,

    /** The half-open probe was granted a permit: {@code HALF_OPEN -> CLOSED}. */
    PROBE_SUCCEEDED,

    /** The half-open probe timed out or was interrupted: {@code HALF_OPEN -> OPEN}. */
    PROBE_TIMED_OUT,

    /** An operator reset cleared the entry under a full fence: {@code OPEN/HALF_OPEN -> CLOSED}. */
    OPERATOR_RESET
}
