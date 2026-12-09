package com.example.utiltools.bulkhead;

import java.time.Instant;

/**
 * One quarantined client as the operator route reports it.
 *
 * <p>Only {@code OPEN} and {@code HALF_OPEN} entries are listed: a {@code CLOSED} client is not
 * quarantined. The client key itself is never part of this row — the {@code quarantineId} is an
 * opaque, randomly generated identifier, so the listing cannot be reversed or dictionary-matched into
 * an identity.</p>
 *
 * @param quarantineId        opaque identifier accepted by the reset route
 * @param state               live quarantine state
 * @param consecutiveFailures consecutive bounded-wait losses recorded on the entry
 * @param openedAt            instant the entry opened ({@code null} when it never opened)
 * @param nextProbeAt         instant the next probe becomes eligible ({@code null} when it never opened)
 * @param halfOpen            whether a {@code HALF_OPEN} probe is currently in flight
 */
public record BulkheadQuarantineEntry(String quarantineId, BulkheadQuarantineState state,
                                      int consecutiveFailures, Instant openedAt, Instant nextProbeAt,
                                      boolean halfOpen) {
}
