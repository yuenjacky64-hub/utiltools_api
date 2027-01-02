package com.example.utiltools.jobs;

import java.time.Instant;

/**
 * One accepted operator restart of a {@code CANCELLED} batch-hash job (REQ-04): the bounded,
 * in-memory evidence behind {@code GET /api/v1/utils/jobs/restarts}.
 *
 * <p>Eight components and nothing else. The record is deliberately payload-free: it carries no item
 * text, no {@code secretKey}, no fingerprint, no request body, no error text, no digest and no client
 * key, so an operator listing the log can never read batch contents out of it. {@code reason} is the
 * operator's own validated 1..200-character string and the only free-text field in any jobs log. It
 * is appended exactly once per <em>accepted</em> restart and never for a refused one (409 or 429),
 * and the two attempt pairs make the generation change auditable: {@code previousAttempt}/
 * {@code newAttempt} are the job's attempt counter before and after, {@code previousMaxAttempts}/
 * {@code newMaxAttempts} the attempt budget before and after, and {@code restarts} the job's budget
 * consumption after the restart.</p>
 *
 * <p>The log is in-memory only: it dies with the process and is never exported, persisted or pushed
 * to the audit journal as a new operation type. The restarted attempt still opens its ordinary
 * {@code BATCH_HASH} journal entry at worker admission.</p>
 *
 * @param jobId                the restarted job (the same id it had while cancelled)
 * @param previousAttempt      the attempt counter before the restart (the operator's fence)
 * @param newAttempt           the attempt counter of the requeued generation ({@code previousAttempt + 1})
 * @param previousMaxAttempts  the attempt budget before the restart
 * @param newMaxAttempts       the attempt budget after the restart ({@code max(previous, newAttempt)})
 * @param restarts             the job's restart count after this restart
 * @param reason               the operator's validated reason, 1..200 printable characters
 * @param restartedAt          the instant the restart was accepted
 */
public record JobRestartRecord(
        String jobId,
        int previousAttempt,
        int newAttempt,
        int previousMaxAttempts,
        int newMaxAttempts,
        int restarts,
        String reason,
        Instant restartedAt) {
}
