package com.example.utiltools.audit.model;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;

/**
 * Bounded audit-trail row left behind by one successful operator abort of a live replay claim.
 *
 * <p>{@code status} is always the literal {@code "ABORTED"}. The record deliberately carries no
 * stored request, result, owner token, lease deadline or retry deadline — and it has no component
 * that could hold one — so an abort row can never re-serve a redacted-away payload. {@code reason}
 * is a bounded, caller-supplied operator note clamped to {@link #MAX_REASON_LENGTH}.</p>
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ReplayAbortRecord(
        String status,
        String entryId,
        OperationType operation,
        String claimId,
        String reason,
        Instant abortedAt
) {

    /** The literal status carried by every abort row. */
    public static final String STATUS_ABORTED = "ABORTED";

    /** Upper bound on {@code reason}, mirroring the journal's bounded replay detail. */
    public static final int MAX_REASON_LENGTH = 200;

    /** Builds an abort row, clamping {@code reason} to {@link #MAX_REASON_LENGTH} characters. */
    public static ReplayAbortRecord aborted(String entryId, OperationType operation, String claimId,
                                            String reason, Instant abortedAt) {
        return new ReplayAbortRecord(STATUS_ABORTED, entryId, operation, claimId,
                clampReason(reason), abortedAt);
    }

    /**
     * Clamps {@code reason} to {@link #MAX_REASON_LENGTH} UTF-16 units, dropping a high surrogate
     * that would otherwise be stranded at the cut, so a non-DTO caller can never leave a lone
     * surrogate in an abort row.
     */
    static String clampReason(String reason) {
        if (reason == null || reason.length() <= MAX_REASON_LENGTH) {
            return reason;
        }
        int end = MAX_REASON_LENGTH;
        if (Character.isHighSurrogate(reason.charAt(end - 1))
                && Character.isLowSurrogate(reason.charAt(end))) {
            end--;
        }
        return reason.substring(0, end);
    }
}
