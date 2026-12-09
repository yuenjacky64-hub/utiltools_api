package com.example.utiltools.bulkhead;

/**
 * Thrown when a reset names a {@code quarantineId} the registry cannot resolve.
 *
 * <p>Unknown, already-reset and already-closed ids are indistinguishable on purpose: the reset is
 * idempotent-safe in the sense that a replayed request cannot flip a live entry, it only learns that the
 * id no longer resolves.</p>
 */
public class BulkheadQuarantineNotFoundException extends RuntimeException {

    private final String quarantineId;

    public BulkheadQuarantineNotFoundException(String quarantineId) {
        super("No quarantine entry for the supplied quarantineId");
        this.quarantineId = quarantineId;
    }

    public String quarantineId() {
        return quarantineId;
    }
}
