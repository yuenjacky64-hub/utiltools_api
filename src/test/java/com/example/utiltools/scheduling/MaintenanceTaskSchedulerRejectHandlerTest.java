package com.example.utiltools.scheduling;

import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * REQ-01 wiring and REQ-02 bookkeeping for the pool's {@link MaintenanceSchedulerRejectHandler}.
 *
 * <p>Plain JUnit: the handler is a {@code RejectedExecutionHandler}, so it is exercised through a
 * real {@link ThreadPoolExecutor} rather than through the journal. DOD-01 asserts the executor
 * reports the handler; DOD-06 asserts a failing recorder can never change what the caller sees;
 * DOD-07 asserts concurrent refusals neither lose nor duplicate a count or a snapshot.</p>
 */
@DisplayName("Maintenance scheduler reject handler (MaintenanceTaskSchedulerRejectHandlerTest)")
final class MaintenanceTaskSchedulerRejectHandlerTest {

    /** Same instance everywhere, so the AbortPolicy message is comparable across calls. */
    private static final Runnable TASK = new ProbeTask();

    private MaintenanceTaskScheduler scheduler;

    @AfterEach
    void tearDown() {
        if (scheduler != null) {
            scheduler.shutdown();
        }
    }

    @Test
    @DisplayName("createExecutor hands the pool the registered reject handler (DOD-01)")
    void createExecutorRegistersRejectHandler() {
        scheduler = new MaintenanceTaskScheduler(
                new MaintenanceSchedulingProperties(4, "maintenance-", 2));
        scheduler.initialize();

        assertThat(scheduler.getScheduledThreadPoolExecutor().getRejectedExecutionHandler())
                .isInstanceOf(MaintenanceSchedulerRejectHandler.class)
                .isSameAs(scheduler.rejectHandler());
        assertThat(scheduler.rejectionCount()).isZero();
        assertThat(scheduler.rejectHandler()).isNotNull();
    }

    @Test
    @DisplayName("one-argument constructor still builds a handler with a no-op recorder (DOD-01)")
    void defaultConstructorKeepsNoOpRecorder() {
        scheduler = new MaintenanceTaskScheduler(
                new MaintenanceSchedulingProperties(1, "maintenance-", 1));
        scheduler.initialize();
        scheduler.getScheduledThreadPoolExecutor().shutdown();

        assertThatThrownBy(() -> submit(scheduler))
                .isInstanceOf(RejectedExecutionException.class);
        assertThat(scheduler.rejectionCount()).isEqualTo(1L);
    }

    @Test
    @DisplayName("a throwing recorder never replaces or suppresses the caller's rejection (DOD-06)")
    void recorderFailureNeverEscapes() {
        MaintenanceSchedulerRejectHandler runtimeFailure = new MaintenanceSchedulerRejectHandler(
                rejection -> {
                    throw new IllegalStateException("journal unavailable");
                });
        MaintenanceSchedulerRejectHandler errorFailure = new MaintenanceSchedulerRejectHandler(
                rejection -> {
                    throw new AssertionError("recorder blew up with an Error");
                });
        // The pool is the one AbortPolicy names in its message, so messages stay comparable.
        ThreadPoolExecutor pool = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>(), runtimeFailure);

        Throwable baseline = catchThrowable(
                () -> new ThreadPoolExecutor.AbortPolicy().rejectedExecution(TASK, pool));
        assertThat(baseline).isInstanceOf(RejectedExecutionException.class);

        Throwable fromRuntimeFailure = catchThrowable(() -> runtimeFailure.rejectedExecution(TASK, pool));
        assertThat(fromRuntimeFailure)
                .isInstanceOf(RejectedExecutionException.class)
                .hasMessage(baseline.getMessage());
        assertThat(runtimeFailure.rejectionCount()).isEqualTo(1L);

        Throwable fromErrorFailure = catchThrowable(() -> errorFailure.rejectedExecution(TASK, pool));
        assertThat(fromErrorFailure)
                .isInstanceOf(RejectedExecutionException.class)
                .hasMessage(baseline.getMessage());
        assertThat(errorFailure.rejectionCount()).isEqualTo(1L);

        // A refused pool still refuses through the real executor path.
        pool.setRejectedExecutionHandler(errorFailure);
        refused(pool);
        // The pool's own state bracket now reads [Terminated], so only the stable prefix — task
        // identity plus executor identity — is comparable with the AbortPolicy baseline.
        assertThatThrownBy(() -> pool.execute(TASK))
                .isInstanceOf(RejectedExecutionException.class)
                .hasMessageStartingWith(beforeStateBracket(baseline));
        assertThat(errorFailure.rejectionCount()).isEqualTo(2L);
    }

    @Test
    @DisplayName("8 threads x 25 refusals count and record exactly 200 rejections (DOD-07)")
    void concurrentRejectionsAreCountedOnce() throws Exception {
        ConcurrentLinkedQueue<MaintenanceTaskRejection> recorded = new ConcurrentLinkedQueue<>();
        MaintenanceSchedulerRejectHandler handler =
                new MaintenanceSchedulerRejectHandler(recorded::add);
        ThreadPoolExecutor pool = rejectingPool(handler);

        int threads = 8;
        int perThread = 25;
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        AtomicReference<Throwable> unexpected = new AtomicReference<>();
        for (int i = 0; i < threads; i++) {
            Thread worker = new Thread(() -> {
                try {
                    start.await();
                    for (int j = 0; j < perThread; j++) {
                        try {
                            pool.execute(TASK);
                            unexpected.compareAndSet(null,
                                    new AssertionError("a refused submission did not throw"));
                        } catch (RejectedExecutionException expected) {
                            // every submission is refused: the pool is already shut down
                        }
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } catch (Throwable t) {
                    unexpected.compareAndSet(null, t);
                } finally {
                    done.countDown();
                }
            }, "reject-probe-" + i);
            worker.setDaemon(true);
            worker.start();
        }
        start.countDown();
        assertThat(done.await(30, TimeUnit.SECONDS)).isTrue();
        assertThat(unexpected.get()).isNull();

        assertThat(handler.rejectionCount()).isEqualTo((long) threads * perThread);
        List<MaintenanceTaskRejection> snapshots = List.copyOf(recorded);
        assertThat(snapshots).hasSize(threads * perThread);
        assertThat(snapshots).allSatisfy(snapshot -> {
            assertThat(snapshot.taskType()).isEqualTo("ProbeTask");
            assertThat(snapshot.poolSize()).isEqualTo(1);
            assertThat(snapshot.shuttingDown()).isTrue();
        });
    }

    /** A one-lane pool that is already shut down, i.e. it can no longer accept work. */
    private static ThreadPoolExecutor rejectingPool(
            java.util.concurrent.RejectedExecutionHandler rejectHandler) {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>(), rejectHandler);
        refused(pool);
        return pool;
    }

    /** The part of an AbortPolicy message that does not depend on the pool's run state. */
    private static String beforeStateBracket(Throwable rejection) {
        String message = rejection.getMessage();
        int bracket = message.indexOf('[');
        return bracket < 0 ? message : message.substring(0, bracket);
    }

    /** Stops the pool accepting work, which is the only refusal path this pool has (plan A-2). */
    private static void refused(ThreadPoolExecutor pool) {
        pool.shutdown();
    }

    private static void submit(MaintenanceTaskScheduler target) {
        target.getScheduledThreadPoolExecutor().execute(TASK);
    }

    /** Stable simple name and default toString, so AbortPolicy messages are comparable. */
    private static final class ProbeTask implements Runnable {

        @Override
        public void run() {
            // a maintenance pass stub: never executed by these tests
        }
    }
}
