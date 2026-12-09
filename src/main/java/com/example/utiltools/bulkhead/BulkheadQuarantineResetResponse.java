package com.example.utiltools.bulkhead;

import java.time.Instant;

/**
 * Result of a successful fenced quarantine reset.
 *
 * @param quarantineId          the id the operator reset (now retired, so a replay is a 404)
 * @param previousState         state the entry was in before the reset
 * @param state                 state after the reset, always {@link BulkheadQuarantineState#CLOSED}
 * @param consecutiveFailures   failure counter after the reset, always {@code 0}
 * @param operatorResetCount    successful resets since start-up, including this one
 * @param at                    instant of the reset, read from the injected clock
 */
public record BulkheadQuarantineResetResponse(String quarantineId,
                                              BulkheadQuarantineState previousState,
                                              BulkheadQuarantineState state,
                                              int consecutiveFailures,
                                              long operatorResetCount,
                                              Instant at) {
}
