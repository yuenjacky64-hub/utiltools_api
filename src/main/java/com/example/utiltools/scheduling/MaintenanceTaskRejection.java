package com.example.utiltools.scheduling;

/**
 * Bounded, payload-free snapshot of one refused maintenance submission.
 *
 * <p>Exactly the five scalars below are journalled (INV-2): the refused {@link Runnable}'s class
 * simple name (truncated), the configured pool size and the pool's live counters at refusal time.
 * No task body, no pass payload and no request tree ever reaches the audit journal through this
 * record.</p>
 *
 * @param taskType     the refused runnable's class simple name, truncated to 64 chars
 *                     ({@code null} when the task is {@code null})
 * @param poolSize     the pool's configured size ({@code >= 0})
 * @param activeCount  threads running a pass at refusal time ({@code >= 0})
 * @param queueDepth   tasks admitted but waiting at refusal time ({@code >= 0})
 * @param shuttingDown whether the pool had already begun shutting down
 */
public record MaintenanceTaskRejection(
        String taskType,
        int poolSize,
        int activeCount,
        int queueDepth,
        boolean shuttingDown) {

    /** Upper bound on the journalled task type, so one entry stays O(1) in size. */
    public static final int MAX_TASK_TYPE_LENGTH = 64;

    /** Snapshots {@code task} plus the live counters of {@code pool} — nothing from the task body. */
    public static MaintenanceTaskRejection of(Runnable task, int poolSize, int activeCount,
            int queueDepth, boolean shuttingDown) {
        return new MaintenanceTaskRejection(truncate(taskTypeOf(task)), poolSize, activeCount,
                queueDepth, shuttingDown);
    }

    private static String taskTypeOf(Runnable task) {
        return task == null ? null : task.getClass().getSimpleName();
    }

    private static String truncate(String value) {
        if (value == null || value.length() <= MAX_TASK_TYPE_LENGTH) {
            return value;
        }
        return value.substring(0, MAX_TASK_TYPE_LENGTH);
    }
}
