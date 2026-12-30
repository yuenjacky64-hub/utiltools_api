package com.example.utiltools.jobs;

import java.time.Instant;

/**
 * One winning operator force-cancel of a stuck {@code CANCELLING} batch-hash job (REQ-03): the
 * bounded, in-memory evidence behind {@code GET /api/v1/utils/jobs/force-cancels}.
 *
 * <p>Eight components and nothing else, so the row is provably payload-free: it carries no hashed
 * content, no digest list, no dedup key, no digest naming, no secret, no client identity and no
 * content sampling - only the job id, the fenced attempt, the two statuses, the two recovery
 * counters, the operator's reason and the instant. {@code reason} is the only free text and it is
 * capped at 200 printable characters by the request contract.</p>
 *
 * <p>It is appended exactly once per <em>winning</em> {@code CANCELLING -> CANCELLED} transition and
 * never for a refused or an idempotent call, so at most one row exists per attempt: the single
 * terminal writer shared with the worker, the reaper and the shutdown drain makes a duplicate row
 * impossible. {@code previousStatus} is the status observed at entry (always {@code CANCELLING} by
 * the guard) and {@code status} the status written ({@code CANCELLED}); both are read from the job,
 * never hard-coded, so a future edge cannot lie.</p>
 *
 * <p>The log is in-memory only: it dies with the process and is never exported, persisted or pushed
 * to the audit journal as a new operation type. The attempt's ordinary {@code BATCH_HASH} entry is
 * closed by the same terminal writer, exactly as on the worker, reaper and drain edges.</p>
 *
 * @param jobId          the force-cancelled job
 * @param attempt        the attempt generation the operator fenced on (the finalized attempt)
 * @param previousStatus the status observed before the transition ({@code CANCELLING})
 * @param status         the status written by the transition ({@code CANCELLED})
 * @param redrives       the job's consumed operator redrives at the transition
 * @param autoFailovers  the job's consumed automatic failovers at the transition
 * @param reason         the operator's validated reason, 1..200 printable characters
 * @param forcedAt       the instant the terminal transition was written ({@code completedAt})
 */
public record JobForceCancelRecord(
        String jobId,
        int attempt,
        JobStatus previousStatus,
        JobStatus status,
        int redrives,
        int autoFailovers,
        String reason,
        Instant forcedAt) {
}
