package com.example.utiltools.resilience;

public enum CircuitTrigger {
    FAILURE_THRESHOLD_REACHED,
    COOLDOWN_ELAPSED,
    PROBE_FAILED,
    PROBE_SUCCEEDED,
    PROBE_LEASE_EXPIRED,
    /** A non-default fingerprint was isolated into {@code OPEN}; names the fingerprint it belongs to. */
    QUARANTINE,
    /** An operator reset closed an {@code OPEN} pass after matching expected state and failure count. */
    OPERATOR_RESET,
    /**
     * A new fingerprint was refused because the machine map is full and every tracked machine is
     * quarantined; the row names the refused fingerprint and the capacity bound.
     */
    CAPACITY_EXHAUSTED
}
