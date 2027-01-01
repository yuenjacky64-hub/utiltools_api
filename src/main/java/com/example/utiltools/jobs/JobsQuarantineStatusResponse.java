package com.example.utiltools.jobs;

/**
 * Read-only aggregate of the batch-hash auto-failover/quarantine budgets (REQ-01 / REQ-02),
 * the jobs-side sibling of {@code AuditJournalService.quarantineStatus()}.
 *
 * <p>{@code maxAutoFailovers} is the effective {@code utiltools.jobs.max-auto-failovers} budget
 * ({@code 0} disables automatic lease-expiry failover) and {@code autoFailoverEnabled} is the
 * derived {@code maxAutoFailovers > 0} flag, so a caller does not have to know that the budget
 * doubles as the feature switch. {@code autoFailoverExhaustedCount} counts the jobs that already
 * spent the whole budget and are still non-terminal — {@code COMPLETED} and {@code CANCELLED} are
 * the terminal states, {@code FAILED} stays non-terminal until its attempt budget is spent — i.e.
 * the rows an automatic failover can no longer rescue and that only an operator retry or an
 * eviction will move. {@code failedLeaseExpiredCount} counts the {@code FAILED} jobs whose error is
 * {@link BatchHashJobService#EXECUTION_LEASE_EXPIRED} (the lease reaper's stamp).
 * {@code queuedCount} counts the queued rows and {@code retainedJobCount} is the registry size that
 * denominates all of the above.
 *
 * <p>The body is counts only: no job id, item, secret key, fingerprint, error text or lease
 * deadline is carried here, and {@code timestamp} / {@code requestId} come from the
 * {@code ApiResponse} envelope rather than being duplicated.</p>
 *
 * <p>{@code maxRedrives} is the effective {@code utiltools.jobs.max-redrives} budget ({@code 0}
 * disables the operator redrive route) and {@code redriveExhaustedCount} counts the rows that
 * neither {@code retry()} nor a redrive can move any more: {@code FAILED}, with the attempt budget
 * spent ({@code attempt >= maxAttempts}) and the redrive budget spent
 * ({@code redrives >= maxRedrives}). Both are additive primitives after {@code retainedJobCount}, so
 * the previous 6-component shape still compiles and reports the default budget with a zero count.</p>
 *
 * <p>{@code pausedCount} is additive after {@code redriveExhaustedCount} and counts the rows an
 * operator pause is holding: {@code PAUSING} plus {@code PAUSED} ({@code REQ-05}). It is computed
 * inside the same single {@code registryLock} section ({@code INV-QS-J1}) and carries no job id,
 * reason or timestamp, so the previous 8-component shape still compiles and reports zero paused
 * rows.</p>
 */
public record JobsQuarantineStatusResponse(
        int maxAutoFailovers,
        boolean autoFailoverEnabled,
        int autoFailoverExhaustedCount,
        int failedLeaseExpiredCount,
        int queuedCount,
        int retainedJobCount,
        int maxRedrives,
        int redriveExhaustedCount,
        int pausedCount) {

    /**
     * Backward-compatible constructor for callers compiled against the 8-component shape: such a
     * caller cannot express a paused row, so no row is counted as paused.
     */
    public JobsQuarantineStatusResponse(int maxAutoFailovers, boolean autoFailoverEnabled,
            int autoFailoverExhaustedCount, int failedLeaseExpiredCount, int queuedCount,
            int retainedJobCount, int maxRedrives, int redriveExhaustedCount) {
        this(maxAutoFailovers, autoFailoverEnabled, autoFailoverExhaustedCount, failedLeaseExpiredCount,
                queuedCount, retainedJobCount, maxRedrives, redriveExhaustedCount, 0);
    }

    /**
     * Backward-compatible constructor for callers compiled against the 6-component shape: such a
     * caller cannot express a redrive budget, so the configured default is reported and no row is
     * counted as redrive-exhausted.
     */
    public JobsQuarantineStatusResponse(int maxAutoFailovers, boolean autoFailoverEnabled,
            int autoFailoverExhaustedCount, int failedLeaseExpiredCount, int queuedCount,
            int retainedJobCount) {
        this(maxAutoFailovers, autoFailoverEnabled, autoFailoverExhaustedCount, failedLeaseExpiredCount,
                queuedCount, retainedJobCount, BatchHashJobService.DEFAULT_MAX_REDRIVES, 0, 0);
    }
}
