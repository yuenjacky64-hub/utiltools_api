package com.example.utiltools.jobs;

import java.time.Instant;

/**
 * Raised when a batch-hash job admission — a new submit, a retry, a retry-failed, a redrive or the
 * reaper's automatic lease-expiry failover — is refused because the process-wide operator
 * admission gate is closed (REQ-02).
 *
 * <p>The refusal happens before any admission capacity is reserved, so nothing is mutated by the
 * time this is thrown: no job row is registered, no idempotency mapping is written, no per-client
 * quota slot is charged, no global capacity unit is taken, no running slot is claimed, no attempt
 * or redrive counter is incremented, no attempt correlation is recorded, no redrive log row is
 * appended and no audit journal entry is opened (INV-AG-2). Already-admitted {@code QUEUED} /
 * {@code RUNNING} jobs are unaffected (REQ-03).</p>
 *
 * <p>Mapped by {@code GlobalExceptionHandler} to HTTP {@code 409} with error code
 * {@code JOB_ADMISSION_SUSPENDED}. The body carries only the instant the suspension was opened —
 * never the release token and never the operator's reason.</p>
 */
public class JobAdmissionSuspendedException extends RuntimeException {

    /** Stable error code surfaced to clients. */
    public static final String ERROR_CODE = "JOB_ADMISSION_SUSPENDED";

    private final transient Instant suspendedAt;

    private JobAdmissionSuspendedException(Instant suspendedAt) {
        super("job admission is suspended");
        this.suspendedAt = suspendedAt;
    }

    /** The gate is closed; {@code suspendedAt} is when the active suspension was opened. */
    public static JobAdmissionSuspendedException suspended(Instant suspendedAt) {
        return new JobAdmissionSuspendedException(suspendedAt);
    }

    /** When the still-active suspension was opened. */
    public Instant suspendedAt() {
        return suspendedAt;
    }
}
