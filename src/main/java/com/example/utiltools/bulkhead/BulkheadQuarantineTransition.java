package com.example.utiltools.bulkhead;

import java.time.Instant;

/**
 * One row of the bounded, newest-first bulkhead quarantine transition log.
 *
 * <p>The row is deliberately identity-free: it carries the opaque {@code quarantineId}, never the
 * client key, the request path or any other caller material, so the transition log can be published on
 * the operator route without disclosing who was quarantined.</p>
 *
 * @param fromState           state before the transition
 * @param toState             state after the transition
 * @param trigger             why the transition happened
 * @param quarantineId        opaque id of the quarantine entry (a random UUID, never derived from the key)
 * @param consecutiveFailures consecutive bounded-wait losses recorded on the entry at that instant
 * @param at                  instant the transition was recorded, read from the injected clock
 */
public record BulkheadQuarantineTransition(BulkheadQuarantineState fromState,
                                           BulkheadQuarantineState toState,
                                           BulkheadQuarantineTrigger trigger,
                                           String quarantineId,
                                           int consecutiveFailures,
                                           Instant at) {
}
