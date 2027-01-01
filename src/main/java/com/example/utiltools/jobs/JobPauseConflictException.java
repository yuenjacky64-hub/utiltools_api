package com.example.utiltools.jobs;

/**
 * Raised when a pause or resume targets a job that cannot make that transition: the generation fence
 * ({@code expectedAttempt}) no longer matches the job's attempt, or the job's status is not one the
 * route may move ({@code pause} accepts {@code QUEUED} and {@code RUNNING}, {@code resume} accepts
 * {@code PAUSED} only). Nothing is mutated before this is thrown, so the job snapshot, its checkpoint,
 * the quota/capacity counters and the audit journal are left byte-identical.
 *
 * <p>One exception class serves both {@code POST /api/v1/utils/jobs/{jobId}/pause} and
 * {@code POST /api/v1/utils/jobs/{jobId}/resume}, so the wire code is always
 * {@code JOB_PAUSE_CONFLICT} (HTTP 409) and the details carry bounded scalars only
 * ({@code jobId}, {@code status}, {@code attempt}). Unknown or evicted ids keep raising
 * {@link JobNotFoundException} instead (404 {@code JOB_NOT_FOUND}).</p>
 */
public class JobPauseConflictException extends RuntimeException {

    private final String jobId;
    private final JobStatus status;
    private final int attempt;

    public JobPauseConflictException(String jobId, JobStatus status, int attempt) {
        super("Job " + jobId + " cannot be paused or resumed from status " + status
                + " (attempt " + attempt + ")");
        this.jobId = jobId;
        this.status = status;
        this.attempt = attempt;
    }

    public String jobId() {
        return jobId;
    }

    public JobStatus status() {
        return status;
    }

    public int attempt() {
        return attempt;
    }
}
