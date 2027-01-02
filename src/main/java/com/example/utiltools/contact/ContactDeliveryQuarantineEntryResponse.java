package com.example.utiltools.contact;

import java.time.Instant;

/**
 * One tracked delivery-quarantine entry in the operator projection (REQ-06): the entry is keyed
 * only by the opaque {@code quarantineId}, never by the client key, a submission id or any
 * submission payload.
 *
 * <p>{@code state} is {@code CLOSED}, {@code OPEN} or {@code HALF_OPEN}; {@code halfOpen} is the
 * boolean convenience of {@code state == HALF_OPEN}. {@code consecutiveFailures} is the current
 * failure streak of the delivery identity, {@code openedAt} and {@code nextProbeAt} are the
 * quarantine opening instant and the earliest instant a {@code HALF_OPEN} probe may be admitted
 * (both {@code null} while {@code CLOSED}), {@code probeInFlight} reports whether a single probe
 * admission currently owns the entry, and {@code operatorResetCount} counts the operator resets
 * applied to this entry over its lifetime.</p>
 */
public record ContactDeliveryQuarantineEntryResponse(
        String quarantineId,
        String state,
        int consecutiveFailures,
        Instant openedAt,
        Instant nextProbeAt,
        boolean halfOpen,
        boolean probeInFlight,
        int operatorResetCount
) {
}
