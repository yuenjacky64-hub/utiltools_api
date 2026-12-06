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
        String claimId
) {}
