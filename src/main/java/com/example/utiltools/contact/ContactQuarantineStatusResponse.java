package com.example.utiltools.contact;

/**
 * Read-only aggregate of the contact dead-letter/redrive budgets (REQ-03 / REQ-04), the
 * contact-side sibling of {@code AuditJournalService.quarantineStatus()}.
 *
 * <p>{@code maxRedrives} is the effective {@code utiltools.contact.max-redrives} budget
 * ({@code 0} disables the operator redrive). {@code deadLetteredCount} counts the rows quarantined
 * as {@link ContactStatus#DEAD_LETTERED} — the attempt-ceiling failures whose only automatic-safe
 * exit is gone — and {@code redriveExhaustedCount} is the subset whose redrive budget is spent
 * ({@code redrives == maxRedrives}), i.e. the rows no operator redrive can move any more.
 * {@code pendingCount} counts the {@code QUEUED} and {@code DISPATCHING} rows, and
 * {@code pendingDispatchGate} is the {@code workerCount + queueCapacity} admission gate those rows
 * are bounded by. {@code retainedSubmissionCount} is the registry size that denominates the counts.
 * {@code maxActiveSubmissionsPerClient} is the effective
 * {@code utiltools.contact.max-active-submissions-per-client} per-client admission quota (REQ-05),
 * readable next to the counts it bounds without any submission, counter or journal row changing.
 * {@code maxDispatchingPerClient} is the effective
 * {@code utiltools.contact.max-dispatching-per-client} cap on in-flight {@code DISPATCHING}
 * attempts ({@code 0} = no per-client cap), readable next to the counts it bounds without
 * mutating anything.
 * {@code maxPendingSubmissionsPerClient} is the effective
 * {@code utiltools.contact.max-pending-submissions-per-client} per-client ceiling on submissions
 * holding a pending dispatch slot ({@code 0} = no per-client pending budget), the bound that keeps
 * one client from occupying the whole {@code pendingDispatchGate}.
 * {@code purgedCount} is the tombstone count of the purge log (REQ-05), read from the same registry
 * snapshot, so the operator can reconcile the {@code DEAD_LETTERED} and purged populations: a
 * quarantine that was purged is counted here instead of in {@code deadLetteredCount}.
 * {@code maxPauseSeconds} is the effective {@code utiltools.contact.max-pause-seconds} bound on how
 * long a submission may stay {@code PAUSED} ({@code 0} = no pause-expiry bound), readable next to
 * the counts it bounds without any submission, counter, tombstone or journal row changing.
 *
 * <p>The body is counts only: no submission id, name, email, message, attempt or lease deadline is
 * carried here and no journal entry is opened for it, so the projection cannot widen the exposure
 * of the submission payload.</p>
 */
public record ContactQuarantineStatusResponse(
        int maxRedrives,
        int deadLetteredCount,
        int redriveExhaustedCount,
        int pendingCount,
        int pendingDispatchGate,
        int retainedSubmissionCount,
        int maxActiveSubmissionsPerClient,
        int maxDispatchingPerClient,
        int maxPendingSubmissionsPerClient,
        int purgedCount,
        int maxPauseSeconds) {
}
