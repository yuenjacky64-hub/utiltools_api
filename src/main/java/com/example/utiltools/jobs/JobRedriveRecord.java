package com.example.utiltools.jobs;

import java.time.Instant;

/**
 * One accepted operator redrive of an exhausted batch-hash job (REQ-04): the bounded, in-memory
 * evidence behind {@code GET /api/v1/utils/jobs/redrives}.
 *
 * <p>Seven components and nothing else. The record is deliberately payload-free: it carries no item
 * text, no {@code secretKey}, no fingerprint, no request body, no error text and no digest, so an
 * operator listing the log can never read batch contents out of it. It is appended exactly once per
 * <em>accepted</em> redrive and never for a refused one (409 or 429), and the two attempt pairs make
 * the generation change auditable: {@code previousAttempt}/{@code newAttempt} are the job's attempt
 * counter before and after, {@code previousMaxAttempts}/{@code newMaxAttempts} the attempt budget it
 * extended, and {@code redrives} the job's budget consumption after the redrive.</p>
 *
 * <p>The log is in-memory only: it dies with the process and is never exported, persisted or pushed
 * to the audit journal as a new operation type. The redriven attempt still opens its ordinary
 * {@code BATCH_HASH} journal entry at worker admission.</p>
 *
 * @param jobId               the redriven job
 * @param previousAttempt     the attempt counter before the redrive (the operator's fence)
 * @param newAttempt          the attempt counter of the requeued generation ({@code previousAttempt + 1})
 * @param previousMaxAttempts the attempt budget before the redrive
 * @param newMaxAttempts      the extended attempt budget ({@code previousAttempt + 1})
 * @param redrives            the job's redrive count after this redrive
 * @param redrivenAt          the instant the redrive was accepted
 */
public record JobRedriveRecord(
        String jobId,
        int previousAttempt,
        int newAttempt,
        int previousMaxAttempts,
        int newMaxAttempts,
        int redrives,
        Instant redrivenAt) {
}
