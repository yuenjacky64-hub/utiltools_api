package com.example.utiltools.jobs;

/**
 * Raised when a restart cannot be applied to the observed job row: the job is not {@code CANCELLED},
 * the caller's {@code expectedAttempt} fence is stale, or the job has spent its bounded
 * {@code utiltools.jobs.max-restarts} budget ({@code restarts >= maxRestarts}, so a budget of
 * {@code 0} disables the route). Nothing is mutated before this is thrown, so the job snapshot is
 * unchanged. Mapped to HTTP 409 with error code JOB_RESTART_CONFLICT in
 * {@code GlobalExceptionHandler}; unknown or evicted ids keep raising {@link JobNotFoundException}
 * instead, and a closed admission gate or a refusal keeps the repo's existing codes.
 */
public class JobRestartConflictException extends RuntimeException {

    private final String jobId;
    private final JobStatus status;
    private final int attempt;
    private final int maxAttempts;
    private final int restarts;
    private final int maxRestarts;

    public JobRestartConflictException(String jobId, JobStatus status, int attempt, int maxAttempts,
            int restarts, int maxRestarts) {
        super("Job " + jobId + " cannot be restarted from status " + status
                + " (attempt " + attempt + " of " + maxAttempts + ")");
        this.jobId = jobId;
        this.status = status;
        this.attempt = attempt;
        this.maxAttempts = maxAttempts;
        this.restarts = restarts;
        this.maxRestarts = maxRestarts;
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

    public int maxAttempts() {
        return maxAttempts;
    }

    public int restarts() {
        return restarts;
    }

    public int maxRestarts() {
        return maxRestarts;
    }
}
