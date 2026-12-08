package com.example.utiltools.scheduling;

import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/**
 * A {@link ThreadPoolTaskScheduler} that backs the shared {@code taskScheduler} bean with a
 * {@link ScheduledThreadPoolExecutor} built from {@link MaintenanceSchedulingProperties}.
 *
 * <p>Worker threads are named {@code <thread-name-prefix><n>} ({@code n} a 1-based counter,
 * prefix verbatim) and are <strong>daemon</strong>, so the JVM can never hang at exit waiting
 * for a maintenance lane that shutdown missed. The pool is created by overriding the base
 * class's {@code createExecutor} hook with a daemon thread factory, so the base class's own
 * executor creation (whose thread naming/daemon settings are not configurable) is never used.</p>
 *
 * <p>{@code waitForTasksToCompleteOnShutdown} is enabled, so {@code shutdown()} lets in-flight
 * passes finish up to {@code await-termination-seconds} before forcing termination. The
 * {@code *Count}/{@code *Depth} accessors are read-only views of the live executor for the
 * status route; the class exposes no scheduling or cancellation surface.</p>
 *
 * <p>A refused submission is no longer silent: the pool is built with a
 * {@link MaintenanceSchedulerRejectHandler}, so the submission is journalled as
 * {@code MAINTENANCE_SCHEDULER_REJECT} <em>and</em> still thrown to the caller. The pool itself is
 * unchanged — same size, same queue, same naming, same shutdown — and the handler can only ever
 * record, never admit or drop a task.</p>
 *
 * <h2>Concurrency invariants</h2>
 *
 * <p>Four numbered invariants hold for every state this pool can reach. They are stated in their
 * <em>enforceable</em> form: the unbounded {@code DelayedWorkQueue} legitimately holds more pending
 * delayed tasks than there are lanes, so a literal {@code activeCount + queueDepth +
 * completedTaskCount <= poolSize} bound is falsifiable by any burst of delayed submissions and is
 * not the contract. INV-POOL-1 (the lane budget) and INV-POOL-2 (counter conservation) are the two
 * provable halves of that bound.</p>
 *
 * <ul>
 *   <li><strong>INV-POOL-1 (lane budget).</strong> At most {@code poolSize()} tasks run
 *       concurrently: for every observation {@code activeCount() <= poolSize()}. Lanes are only
 *       added by {@code initialize()} from {@code utiltools.scheduling.pool-size}
 *       ({@code 1..64}) and never grow at runtime, because the class exposes no scheduling or
 *       cancellation surface of its own.</li>
 *   <li><strong>INV-POOL-2 (counter conservation).</strong> For any instant and any number
 *       {@code n} of submissions made so far, {@code activeCount() + queueDepth() +
 *       completedTaskCount() <= n}. A task is counted in exactly one of the three buckets, and a
 *       <em>refused</em> submission is counted in none of them, so refusals can never make the sum
 *       exceed the number of admitted tasks. Once every admitted task has returned the three
 *       counters account for all of them.</li>
 *   <li><strong>INV-POOL-3 (no silent refusal).</strong> The pool has exactly one refusal cause —
 *       the executor no longer accepts work (shutdown; the unbounded queue cannot overflow). Every
 *       such refusal is journalled exactly once as
 *       {@link com.example.utiltools.audit.model.OperationType#MAINTENANCE_SCHEDULER_REJECT} and
 *       {@link #rejectionCount()} increases by exactly one, while the caller still observes a
 *       {@link java.util.concurrent.RejectedExecutionException} — surfaced by
 *       {@code GlobalExceptionHandler} as {@code 429 RESOURCE_EXHAUSTED} carrying the same
 *       {@code requestId} as the journalled entry. Refusal is a capacity answer, never a silent
 *       drop and never a server fault.</li>
 *   <li><strong>INV-POOL-4 (the handler never throws its own exception).</strong>
 *       {@code MaintenanceSchedulerRejectHandler.rejectedExecution} swallows every {@link Throwable}
 *       raised by its counter or recorder, so bookkeeping can never replace, add to, or suppress the
 *       caller's rejection. The only exception a caller can see from a refused submission is the
 *       abort-policy {@link java.util.concurrent.RejectedExecutionException} the pool itself would
 *       have raised; a failing journal is invisible to the caller and leaves
 *       {@link #rejectionCount()} as the independent witness of the refusal.</li>
 * </ul>
 *
 * <p>INV-POOL-4 is owned by the declaring class and restated here for the caller's sake; see
 * {@link MaintenanceSchedulerRejectHandler#rejectedExecution(Runnable, java.util.concurrent.ThreadPoolExecutor)}.</p>
 */
public class MaintenanceTaskScheduler extends ThreadPoolTaskScheduler {

    private final MaintenanceSchedulingProperties properties;
    private final MaintenanceSchedulerRejectHandler rejectHandler;

    public MaintenanceTaskScheduler(MaintenanceSchedulingProperties properties) {
        this(properties, MaintenanceRejectionRecorder.NO_OP);
    }

    public MaintenanceTaskScheduler(MaintenanceSchedulingProperties properties,
            MaintenanceRejectionRecorder rejectionRecorder) {
        this.properties = properties;
        this.rejectHandler = new MaintenanceSchedulerRejectHandler(rejectionRecorder);
        setPoolSize(properties.poolSize());
        setThreadNamePrefix(properties.threadNamePrefix());
        setWaitForTasksToCompleteOnShutdown(true);
        setAwaitTerminationSeconds(properties.awaitTerminationSeconds());
        setRemoveOnCancelPolicy(true);
    }

    /** The base class's executor-creation hook: always use the daemon maintenance thread factory. */
    @Override
    protected ScheduledExecutorService createExecutor(int poolSize, ThreadFactory threadFactory,
            RejectedExecutionHandler ignored) {
        ScheduledThreadPoolExecutor pool = new ScheduledThreadPoolExecutor(
                poolSize, new MaintenanceThreadFactory(properties.threadNamePrefix()), rejectHandler);
        return pool;
    }

    /** The registered refusal handler; the same instance the pool invokes on every refusal. */
    public MaintenanceSchedulerRejectHandler rejectHandler() {
        return rejectHandler;
    }

    /** Refusals counted by the pool's handler since this scheduler was built ({@code >= 0}). */
    public long rejectionCount() {
        return rejectHandler.rejectionCount();
    }

    // --- read-only config views (status route) ---

    public int poolSize() {
        return properties.poolSize();
    }

    public String threadNamePrefix() {
        return properties.threadNamePrefix();
    }

    public int awaitTerminationSeconds() {
        return properties.awaitTerminationSeconds();
    }

    // --- read-only executor counters (status route) ---

    /** Threads currently running a maintenance pass ({@code >= 0}). */
    public int activeCount() {
        return getScheduledThreadPoolExecutor().getActiveCount();
    }

    /** Passes that finished since the scheduler started. */
    public long completedTaskCount() {
        return getScheduledThreadPoolExecutor().getCompletedTaskCount();
    }

    /** Passes admitted but waiting for a free lane ({@code >= 0}). */
    public int queueDepth() {
        return getScheduledThreadPoolExecutor().getQueue().size();
    }

    /** Named, daemon-thread factory: {@code <prefix>1, <prefix>2, ...}. */
    private static final class MaintenanceThreadFactory implements ThreadFactory {

        private final String prefix;
        private final AtomicInteger nextThreadNumber = new AtomicInteger(1);

        private MaintenanceThreadFactory(String prefix) {
            this.prefix = prefix;
        }

        @Override
        public Thread newThread(Runnable runnable) {
            Thread thread = new Thread(runnable, prefix + nextThreadNumber.getAndIncrement());
            thread.setDaemon(true);
            return thread;
        }
    }
}
