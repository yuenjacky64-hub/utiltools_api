package com.example.utiltools.audit.model;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;

/**
 * Bounded audit-trail row left behind by one successful operator reset of a replay-lease
 * quarantined entry (REQ-06).
 *
 * <p>{@code status} is always the literal {@code "RESET"}. The row records what the operator saw
 * and what changed — the exhaustion count that was fenced away ({@code previousExhaustionCount})
 * and the configured {@code threshold} — and it deliberately carries no stored request, result,
 * owner token, lease deadline or retry deadline: it has no component that could hold one, so a
 * reset row can never re-serve a redacted-away payload. {@code reason} is a bounded, caller-supplied
 * operator note clamped to {@link ReplayAbortRecord#MAX_REASON_LENGTH}.</p>
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ReplayResetRecord(
        String status,
        String entryId,
        OperationType operation,
        int previousExhaustionCount,
        int threshold,
        String reason,
        Instant resetAt
) {

    /** The literal status carried by every reset row. */
    public static final String STATUS_RESET = "RESET";

    /** Builds a reset row, clamping {@code reason} to the shared operator-note bound. */
    public static ReplayResetRecord reset(String entryId, OperationType operation,
                                          int previousExhaustionCount, int threshold,
                                          String reason, Instant resetAt) {
        return new ReplayResetRecord(STATUS_RESET, entryId, operation, previousExhaustionCount,
                threshold, ReplayAbortRecord.clampReason(reason), resetAt);
    }
}
