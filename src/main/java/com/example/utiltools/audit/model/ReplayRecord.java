package com.example.utiltools.audit.model;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record ReplayRecord(
        ReplayState state,
        Instant replayedAt,
        String detail,
        Instant leaseExpiresAt,
        /**
         * Bounded-retry deadline (REQ-02): set only on the {@code FAILED} record written by a
         * replay-lease rollback, so a claim is refused until {@code min(maxBackoff,
         * base * 2^attempt)} milliseconds have passed. Cleared by every other transition.
         */
        Instant nextRetryAt,
        /**
         * Non-secret generation fence for one replay claim (REQ-02): minted fresh on every
         * {@code claimReplay}, preserved by heartbeat renewal and by an operator abort, and cleared
         * by completion and by lease rollback. It is distinct from the private owner token — it
         * grants nothing on its own, so it is safe to expose through {@code list}, {@code find} and
         * {@code replay} — and it is the only generation the abort endpoint requires.
         */
        String claimId,
        /**
         * Fence token minted by the corresponding {@code AUDIT_REPLAY_SUSPEND} journal entry.
         * Required by the resume endpoint so that a stale or concurrent suspend cannot be
         * resumed by a different operator action.
         */
        String suspensionId,
        /**
         * Wall-clock moment the claim was suspended. Null when the claim is not in the
         * {@code SUSPENDED} state.
         */
        Instant suspendedAt,
        /**
         * Bounded operator reason for the suspension. Null when the claim is not in the
         * {@code SUSPENDED} state.
         */
        String reason
) {
    /**
     * Backward-compatible constructor for the six pre-suspension fields; the three
     * suspension-tracking fields default to {@code null}.
     */
    public ReplayRecord(ReplayState state, Instant replayedAt, String detail,
                       Instant leaseExpiresAt, Instant nextRetryAt, String claimId) {
        this(state, replayedAt, detail, leaseExpiresAt, nextRetryAt, claimId, null, null, null);
    }
}
