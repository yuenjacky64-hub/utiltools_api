package com.example.utiltools.jobs;

/**
 * Lifecycle of an accepted batch hash job.
 * The legal transitions are QUEUED -> RUNNING -> COMPLETED, QUEUED -> RUNNING -> FAILED,
 * QUEUED -> CANCELLED (withdrawal before a worker admitted the job),
 * RUNNING -> CANCELLING -> CANCELLED (cooperative cancellation of an in-flight job) and the bounded
 * FAILED -> QUEUED retry (only while the job's attempt count is below its maxAttempts).
 *
 * <p>Operator pause adds the four fenced edges QUEUED -> PAUSED, RUNNING -> PAUSING,
 * PAUSING -> PAUSED and PAUSED -> QUEUED (resume). Terminal completion, failure, deadline expiry,
 * cancellation and the shutdown drain may still win from PAUSING; every other pause/resume
 * transition is refused (409 JOB_PAUSE_CONFLICT) and mutates nothing.</p>
 *
 * <p>CANCELLING records a cancellation request that the worker (or, if it stalls, the lease reaper or
 * the shutdown drain) still has to honour: it is non-terminal, so the job keeps its quota slot and
 * stays visible to listing, and its only legal successor is CANCELLED. COMPLETED and CANCELLED are
 * terminal; FAILED is terminal only once the attempt budget is spent.</p>
 *
 * <p>PAUSING records a pause request a RUNNING worker still has to honour at its next item boundary:
 * the worker keeps its lease, heartbeat, running slot and reserved-capacity unit until it does.
 * PAUSED is the held state: the checkpoint prefix, the per-item success/failure indices and the
 * per-client quota charge are retained while the capacity unit, the running slot and the lease are
 * released and the deadline clock is frozen. Neither PAUSING nor PAUSED is terminal, so retention
 * never evicts them.</p>
 */
public enum JobStatus {
    QUEUED,
    RUNNING,
    CANCELLING,
    COMPLETED,
    FAILED,
    CANCELLED,
    PAUSING,
    PAUSED
}
