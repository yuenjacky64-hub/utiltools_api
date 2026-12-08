package com.example.utiltools.scheduling;

import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Turns a silent pool refusal into a journalled one, without changing what the caller sees.
 *
 * <p>{@code ScheduledThreadPoolExecutor} invokes a {@link RejectedExecutionHandler} on the
 * <em>submitting</em> thread, so the journal write happens while the caller's correlation id is
 * still bound and the entry and the caller's error share one {@code requestId}. The write is
 * therefore synchronous and its payload is the five bounded scalars of
 * {@link MaintenanceTaskRejection} — no async hop, no unbounded snapshot.</p>
 *
 * <p><strong>Thread-safety and non-propagation (REQ-02).</strong> {@code rejectionCount()} is an
 * {@link AtomicLong}, so concurrent refusals neither lose nor duplicate a count, and the recording
 * itself is delegated to a recorder that must be thread-safe ({@code AuditedOperations} serializes
 * on the journal lock). Every {@link Throwable} raised by the counter or the recorder is swallowed:
 * the handler's own bookkeeping can never replace, add to, or suppress the caller's rejection.</p>
 *
 * <p><strong>Rejection semantics preserved.</strong> After recording, the handler delegates to
 * {@link ThreadPoolExecutor.AbortPolicy}, which is what the pool would have done on its own, so the
 * caller still observes a {@link java.util.concurrent.RejectedExecutionException} (surfaced as
 * Spring's {@code TaskRejectedException} when submitted through {@code ThreadPoolTaskScheduler}
 * and as {@code 429 RESOURCE_EXHAUSTED} by the HTTP advice).</p>
 */
public final class MaintenanceSchedulerRejectHandler implements RejectedExecutionHandler {

    private final MaintenanceRejectionRecorder recorder;
    private final AtomicLong rejections = new AtomicLong();

    public MaintenanceSchedulerRejectHandler(MaintenanceRejectionRecorder recorder) {
        this.recorder = recorder == null ? MaintenanceRejectionRecorder.NO_OP : recorder;
    }

    @Override
    public void rejectedExecution(Runnable task, ThreadPoolExecutor executor) {
        try {
            countAndRecord(task, executor);
        } catch (Throwable ignored) {
            // REQ-02: the recorder is a side effect. A failing journal must never change the
            // caller's outcome, so nothing from this path may reach the submitting thread.
        }
        // Today's behaviour, preserved verbatim: the refusal is still thrown to the caller.
        new ThreadPoolExecutor.AbortPolicy().rejectedExecution(task, executor);
    }

    private void countAndRecord(Runnable task, ThreadPoolExecutor executor) {
        rejections.incrementAndGet();
        recorder.recordRejection(MaintenanceTaskRejection.of(task,
                executor.getCorePoolSize(),
                executor.getActiveCount(),
                executor.getQueue().size(),
                executor.isShutdown()));
    }

    /**
     * How many refusals this handler has counted. Incremented before the journal write, so it stays
     * the independent witness of "no silent loss" even when the write itself fails.
     */
    public long rejectionCount() {
        return rejections.get();
    }
}
