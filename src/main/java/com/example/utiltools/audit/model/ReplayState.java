package com.example.utiltools.audit.model;

/**
 * Outcome of replaying a stored request against the live service.
 *
 * <p>{@code IN_PROGRESS} is a claim: exactly one replier owns the entry while it has a live lease.
 * The only legal replay transitions are:</p>
 *
 * <ul>
 *   <li>{@code IN_PROGRESS -> VERIFIED}, {@code IN_PROGRESS -> MISMATCH} and {@code
 *       IN_PROGRESS -> FAILED} — written by the owning replay through {@code completeReplay};</li>
 *   <li>{@code IN_PROGRESS -> FAILED} — written by the lease reaper when a claim lease expires
 *       ({@code applyDecision});</li>
 *   <li>{@code IN_PROGRESS -> ABORTED} — written by the operator abort
 *       ({@code AuditJournalService.abortReplay}) for a live leased claim <em>and</em> for an
 *       ownerless resumed claim whose {@code leaseExpiresAt} is {@code null}.</li>
 *   <li>{@code SUSPENDED -> ABORTED} — written by the same operator abort: a suspended claim
 *       holds no lease, so it is aborted with no lease check, the suspension fields
 *       ({@code suspensionId}, {@code suspendedAt}, {@code reason}) and the lease are cleared,
 *       and the {@code claimId} is preserved as for any other abort.</li>
 *   <li>{@code IN_PROGRESS -> SUSPENDED} — written by the operator suspend
 *       ({@code AuditJournalService.suspendReplay}); the live lease ({@code leaseExpiresAt},
 *       {@code nextRetryAt}) is cleared, the {@code claimId} is preserved, and the entry
 *       state moves to {@code SUSPENDED_CLAIM}.</li>
 *   <li>{@code SUSPENDED -> IN_PROGRESS} — written by the operator resume
 *       ({@code AuditJournalService.resumeReplay}), which mints a fresh {@code claimId}
 *       with no lease; the suspension fields are cleared. An {@code ABORTED} claim has no
 *       active suspension, so resume refuses it with {@code 409 REPLAY_CONFLICT}.</li>
 *   <li>{@code FAILED -> FAILED} — written by the operator backoff clear
 *       ({@code AuditJournalService.resetReplayBackoff}): the {@code FAILED} replay state,
 *       {@code replayedAt}, the replay {@code detail}, the {@code claimId} and the
 *       replay-lease exhaustion counter are all preserved, only {@code nextRetryAt} is
 *       cleared, and the entry stays {@code SUCCEEDED} so the next claim is admitted
 *       immediately while a later lease expiry still advances toward quarantine.</li>
 * </ul>
 *
 * <p>{@code ABORTED} is terminal for that claim only: it never changes the entry's {@link
 * JournalState} (the entry stays {@code SUCCEEDED}), it is ignored by the reaper's classify/reap
 * path, and the entry remains eligible for a later replay under a fresh claim. A later claim moves
 * the record back to {@code IN_PROGRESS}; the terminal replay outcomes themselves are never left
 * except by a new claim.</p>
 */
public enum ReplayState {
    IN_PROGRESS,
    VERIFIED,
    MISMATCH,
    FAILED,
    /**
     * Operator-suspended claim: the live lease ({@code leaseExpiresAt}, {@code nextRetryAt})
     * is cleared, the {@code claimId} is preserved, the entry state is
     * {@code SUSPENDED_CLAIM}, and the claim is re-admitted by a fresh
     * {@code claimReplay} when resumed.
     *
     * <p>Legal transitions: {@code IN_PROGRESS -> SUSPENDED} (suspend),
     * {@code SUSPENDED -> IN_PROGRESS} (resume via a fresh claim) and
     * {@code SUSPENDED -> ABORTED} (operator abort: the claim has no lease, so it is aborted
     * with no lease check and the suspension fields are cleared).</p>
     */
    SUSPENDED,
    /** Operator-cancelled claim: terminal for that claim, entry state untouched, still replayable. */
    ABORTED
}
