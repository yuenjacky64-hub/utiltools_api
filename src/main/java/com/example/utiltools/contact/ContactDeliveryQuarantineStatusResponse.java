package com.example.utiltools.contact;

import java.util.List;

/**
 * Read-only projection of the per-client delivery quarantine (REQ-06).
 *
 * <p>{@code threshold} is the effective {@code utiltools.contact.delivery-quarantine-threshold}
 * ({@code 0} = the feature is disabled and nothing is tracked), {@code cooldownMs} the effective
 * {@code utiltools.contact.delivery-quarantine-cooldown-ms} and {@code maxTrackedClients} the
 * effective {@code utiltools.contact.delivery-quarantine-max-tracked-clients} bound.
 * {@code trackedCount} is the number of tracked entries ({@code openCount} + {@code halfOpenCount}
 * + the closed entries that still carry a failure streak), {@code halfOpenCount} counts
 * {@code HALF_OPEN} entries, {@code probeInFlightCount} the subset of those currently owned by a
 * probe admission, and {@code capacityRefusalCount} how many delivery failures were dropped
 * because the bounded map held nothing but live entries.</p>
 *
 * <p>{@code entries} are ordered oldest first and are bounded by {@code maxTrackedClients}. The
 * projection is payload-free: no client key, submission id, name, email or message is carried
 * here, and no journal entry is opened for it.</p>
 */
public record ContactDeliveryQuarantineStatusResponse(
        int threshold,
        long cooldownMs,
        int maxTrackedClients,
        int trackedCount,
        int openCount,
        int halfOpenCount,
        int probeInFlightCount,
        long capacityRefusalCount,
        List<ContactDeliveryQuarantineEntryResponse> entries
) {
}
