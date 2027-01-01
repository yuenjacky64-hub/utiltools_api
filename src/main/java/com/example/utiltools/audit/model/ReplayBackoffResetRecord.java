package com.example.utiltools.audit.model;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;

/**
 * Bounded audit-trail row left behind by one successful operator backoff clear (REQ-04).
 *
 * <p>{@code status} is always the literal {@code "BACKOFF_RESET"}. The row records what the operator
 * saw and what changed — the fenced deadline ({@code previousNextRetryAt}), the unchanged
 * exhaustion {@code exhaustionCount} and the configured {@code threshold} — and it deliberately
 * carries no stored request, result, owner token, {@code claimId} or lease deadline: it has no
 * component that could hold one, so a backoff-reset row can never re-serve a redacted-away payload.
 * {@code reason} is a bounded, caller-supplied operator note clamped to
 * {@link ReplayAbortRecord#MAX_REASON_LENGTH}.</p>
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ReplayBackoffResetRecord(
        String status,
        String entryId,
        OperationType operation,
        Instant previousNextRetryAt,
        int exhaustionCount,
        int threshold,
        String reason,
        Instant resetAt
) {

    /** The literal status carried by every backoff-reset row. */
    public static final String STATUS_BACKOFF_RESET = "BACKOFF_RESET";

    /** Builds a backoff-reset row, clamping {@code reason} to the shared operator-note bound. */
    public static ReplayBackoffResetRecord cleared(String entryId, OperationType operation,
                                                   Instant previousNextRetryAt,
                                                   int exhaustionCount, int threshold,
                                                   String reason, Instant resetAt) {
        return new ReplayBackoffResetRecord(STATUS_BACKOFF_RESET, entryId, operation,
                previousNextRetryAt, exhaustionCount, threshold,
                ReplayAbortRecord.clampReason(reason), resetAt);
    }
}
