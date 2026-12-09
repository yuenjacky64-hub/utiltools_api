package com.example.utiltools.bulkhead;

import java.util.List;

/**
 * Bounded operator view of the bulkhead quarantine registry.
 *
 * <p>{@code entries} lists only the clients that are currently quarantined ({@code OPEN} or
 * {@code HALF_OPEN}) and {@code transitions} is the newest-first, capacity-bounded transition log, so
 * neither list can grow with the number of distinct callers.</p>
 *
 * @param trackedClients    clients the registry currently tracks (quarantined or not)
 * @param quarantinedClients clients in {@code OPEN}
 * @param halfOpenClients   clients in {@code HALF_OPEN}
 * @param threshold         effective consecutive-timeout threshold
 * @param cooldownMs        effective cooldown before a probe becomes eligible
 * @param operatorResetCount successful fenced resets since start-up
 * @param entries           quarantined clients, newest open first
 * @param transitions       transition log, newest first, at most the configured capacity
 */
public record BulkheadQuarantineListResponse(int trackedClients, int quarantinedClients,
                                             int halfOpenClients, int threshold, long cooldownMs,
                                             long operatorResetCount,
                                             List<BulkheadQuarantineEntry> entries,
                                             List<BulkheadQuarantineTransition> transitions) {
}
