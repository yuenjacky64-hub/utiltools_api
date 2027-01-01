package com.example.utiltools.bulkhead;

import java.time.Instant;

/**
 * The operator drain gate of the process-wide request bulkhead, plus the live admission counts
 * (REQ-01).
 *
 * <p>Every field is a scalar, a bounded operator string the operator themselves supplied, or an
 * opaque server-generated id: no client key, no lane key and no request path is ever projected.</p>
 *
 * @param draining      whether the gate is closed (no new admission is granted)
 * @param drainId       the one-time release token; {@code null} while the gate is open
 * @param drainedAt     when the gate was closed; {@code null} while the gate is open
 * @param reason        the operator's reason for closing the gate; {@code null} while it is open
 * @param active        permits held right now (never changed by a suspend or a resume)
 * @param waiting       admission attempts parked right now (always 0 while draining)
 * @param maxConcurrent configured instantaneous admission bound
 */
public record BulkheadDrainGateResponse(boolean draining, String drainId, Instant drainedAt,
                                        String reason, int active, int waiting,
                                        int maxConcurrent) {
}
