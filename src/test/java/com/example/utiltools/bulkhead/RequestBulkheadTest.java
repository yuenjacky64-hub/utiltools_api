package com.example.utiltools.bulkhead;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("RequestBulkhead")
class RequestBulkheadTest {

    private static BulkheadProperties properties(int maxConcurrent, long maxWaitMs) {
        return new BulkheadProperties(true, maxConcurrent, maxWaitMs);
    }

    private static void awaitTrue(String what, java.util.function.BooleanSupplier condition) {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(2L);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new AssertionError("interrupted while waiting for " + what, ex);
            }
        }
        throw new AssertionError("timed out waiting for " + what);
    }

    @Test
    @DisplayName("exactly maxConcurrent permits exist and the next attempt is rejected immediately")
    void admitsExactlyMaxConcurrent() {
        RequestBulkhead bulkhead = new RequestBulkhead(properties(3, 0L));

        List<RequestBulkhead.Permit> held = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            Optional<RequestBulkhead.Permit> permit = bulkhead.tryAdmit();
            assertThat(permit).as("admission %s", i + 1).isPresent();
            held.add(permit.orElseThrow());

            RequestBulkhead.Snapshot snapshot = bulkhead.snapshot();
            assertThat(snapshot.maxConcurrent()).isEqualTo(3);
            assertThat(snapshot.active()).isEqualTo(i + 1);
            assertThat(snapshot.available()).isEqualTo(3 - (i + 1));
            assertThat(snapshot.admittedTotal()).isEqualTo(i + 1);
            assertThat(snapshot.rejectedTotal()).isZero();
        }

        long start = System.nanoTime();
        assertThat(bulkhead.tryAdmit()).isEmpty();
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofMillis(250));

        RequestBulkhead.Snapshot snapshot = bulkhead.snapshot();
        assertThat(snapshot.active()).isEqualTo(3);
        assertThat(snapshot.available()).isZero();
        assertThat(snapshot.waiting()).isZero();
        assertThat(snapshot.admittedTotal()).isEqualTo(3);
        assertThat(snapshot.rejectedTotal()).isEqualTo(1);

        held.forEach(RequestBulkhead.Permit::release);
        assertThat(bulkhead.snapshot().active()).isZero();
        assertThat(bulkhead.snapshot().available()).isEqualTo(3);
    }

    @Test
    @DisplayName("Permit.release() is idempotent and never raises available above maxConcurrent")
    void permitReleaseIsIdempotentAndCountersMoveOnce() {
        RequestBulkhead bulkhead = new RequestBulkhead(properties(2, 0L));

        RequestBulkhead.Permit first = bulkhead.tryAdmit().orElseThrow();
        RequestBulkhead.Permit second = bulkhead.tryAdmit().orElseThrow();
        assertThat(bulkhead.snapshot().available()).isZero();

        for (int i = 0; i < 5; i++) {
            first.release();
        }
        assertThat(first.isReleased()).isTrue();
        assertThat(bulkhead.snapshot().available()).isEqualTo(1);
        assertThat(bulkhead.snapshot().active()).isEqualTo(1);

        first.release();
        second.release();
        second.release();
        RequestBulkhead.Snapshot snapshot = bulkhead.snapshot();
        assertThat(snapshot.available()).isEqualTo(2);
        assertThat(snapshot.active()).isZero();
        assertThat(snapshot.admittedTotal()).isEqualTo(2);
        assertThat(snapshot.rejectedTotal()).isZero();
    }

    @Test
    @DisplayName("waiting, admittedTotal and rejectedTotal are each accounted exactly once")
    void countersAccountedExactlyOnce() {
        RequestBulkhead bulkhead = new RequestBulkhead(properties(1, 0L));

        RequestBulkhead.Permit permit = bulkhead.tryAdmit().orElseThrow();
        assertThat(bulkhead.snapshot().admittedTotal()).isEqualTo(1);

        for (int i = 0; i < 4; i++) {
            assertThat(bulkhead.tryAdmit()).isEmpty();
        }
        RequestBulkhead.Snapshot snapshot = bulkhead.snapshot();
        assertThat(snapshot.rejectedTotal()).isEqualTo(4);
        assertThat(snapshot.admittedTotal()).isEqualTo(1);
        assertThat(snapshot.waiting()).isZero();
        assertThat(snapshot.active()).isEqualTo(1);
        assertThat(snapshot.available()).isZero();

        permit.release();
        permit.release();
        assertThat(bulkhead.snapshot().active()).isZero();
        assertThat(bulkhead.snapshot().admittedTotal()).isEqualTo(1);
        assertThat(bulkhead.snapshot().rejectedTotal()).isEqualTo(4);

        RequestBulkhead.Permit readmitted = bulkhead.tryAdmit().orElseThrow();
        assertThat(bulkhead.snapshot().admittedTotal()).isEqualTo(2);
        assertThat(bulkhead.snapshot().active()).isEqualTo(1);
        readmitted.release();
    }

    @Test
    @DisplayName("the waiting gauge is visible while an attempt queues and clears afterwards")
    void waitingGaugeTrackedWhileQueued() throws Exception {
        RequestBulkhead bulkhead = new RequestBulkhead(properties(1, 5_000L));
        RequestBulkhead.Permit holder = bulkhead.tryAdmit().orElseThrow();

        AtomicBoolean admitted = new AtomicBoolean();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread waiter = new Thread(() -> {
            try {
                admitted.set(bulkhead.tryAdmit().isPresent());
            } catch (Throwable ex) {
                failure.set(ex);
            }
        }, "bulkhead-waiter");
        waiter.start();

        awaitTrue("waiter to queue", () -> bulkhead.snapshot().waiting() == 1);
        assertThat(admitted).isFalse();
        assertThat(bulkhead.snapshot().active()).isEqualTo(1);

        holder.release();
        waiter.join(5_000L);
        assertThat(waiter.isAlive()).isFalse();
        assertThat(failure.get()).isNull();
        assertThat(admitted).isTrue();

        RequestBulkhead.Snapshot snapshot = bulkhead.snapshot();
        assertThat(snapshot.waiting()).isZero();
        assertThat(snapshot.active()).isEqualTo(1);
        assertThat(snapshot.admittedTotal()).isEqualTo(2);
        assertThat(snapshot.rejectedTotal()).isZero();
    }

    @Test
    @DisplayName("a bounded wait never exceeds maxWaitMs")
    void boundedWaitDoesNotExceedBound() {
        RequestBulkhead bulkhead = new RequestBulkhead(properties(1, 150L));
        RequestBulkhead.Permit holder = bulkhead.tryAdmit().orElseThrow();

        long start = System.nanoTime();
        assertThat(bulkhead.tryAdmit()).isEmpty();
        long elapsedMs = Duration.ofNanos(System.nanoTime() - start).toMillis();

        assertThat(elapsedMs).isGreaterThanOrEqualTo(100L);
        assertThat(elapsedMs).isLessThan(3_000L);
        assertThat(bulkhead.snapshot().rejectedTotal()).isEqualTo(1);
        assertThat(bulkhead.snapshot().active()).isEqualTo(1);
        assertThat(bulkhead.snapshot().waiting()).isZero();
        holder.release();
    }

    @Test
    @DisplayName("an interrupted waiter restores the interrupt flag and leaks no permit")
    void interruptedWaiterRestoresFlagAndLeaksNoPermit() throws Exception {
        RequestBulkhead bulkhead = new RequestBulkhead(properties(1, 10_000L));
        RequestBulkhead.Permit holder = bulkhead.tryAdmit().orElseThrow();

        AtomicBoolean interruptFlag = new AtomicBoolean();
        AtomicReference<Boolean> admitted = new AtomicReference<>();
        CountDownLatch done = new CountDownLatch(1);
        Thread waiter = new Thread(() -> {
            try {
                admitted.set(bulkhead.tryAdmit().isPresent());
                interruptFlag.set(Thread.currentThread().isInterrupted());
            } finally {
                done.countDown();
            }
        }, "bulkhead-interrupted-waiter");
        waiter.start();

        awaitTrue("waiter to queue", () -> bulkhead.snapshot().waiting() == 1);
        waiter.interrupt();
        assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();
        waiter.join(5_000L);

        assertThat(admitted.get()).isFalse();
        assertThat(interruptFlag).isTrue();

        RequestBulkhead.Snapshot snapshot = bulkhead.snapshot();
        assertThat(snapshot.active()).isEqualTo(1);
        assertThat(snapshot.available()).isZero();
        assertThat(snapshot.waiting()).isZero();
        assertThat(snapshot.admittedTotal()).isEqualTo(1);
        assertThat(snapshot.rejectedTotal()).isEqualTo(1);

        holder.release();
        assertThat(bulkhead.snapshot().active()).isZero();
        assertThat(bulkhead.snapshot().available()).isEqualTo(1);
    }

    @Test
    @DisplayName("snapshot reports available = maxConcurrent - active and the configured bounds")
    void snapshotReportsConsistentView() {
        BulkheadProperties properties = properties(5, 250L);
        RequestBulkhead bulkhead = new RequestBulkhead(properties);
        RequestBulkhead.Permit first = bulkhead.tryAdmit().orElseThrow();
        RequestBulkhead.Permit second = bulkhead.tryAdmit().orElseThrow();

        RequestBulkhead.Snapshot snapshot = bulkhead.snapshot();
        assertThat(snapshot.enabled()).isTrue();
        assertThat(snapshot.maxConcurrent()).isEqualTo(5);
        assertThat(snapshot.maxWaitMs()).isEqualTo(250L);
        assertThat(snapshot.active()).isEqualTo(2);
        assertThat(snapshot.available()).isEqualTo(snapshot.maxConcurrent() - snapshot.active());

        first.release();
        second.release();
        RequestBulkhead.Snapshot drained = bulkhead.snapshot();
        assertThat(drained.active()).isZero();
        assertThat(drained.available()).isEqualTo(5);
        assertThat(drained.available()).isEqualTo(drained.maxConcurrent() - drained.active());
    }

    @Test
    @DisplayName("concurrent admissions never exceed maxConcurrent")
    void concurrentAdmissionsStayBounded() throws Exception {
        int maxConcurrent = 3;
        RequestBulkhead bulkhead = new RequestBulkhead(properties(maxConcurrent, 20L));
        int attempts = 40;
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(attempts);
        List<Thread> threads = new ArrayList<>();
        AtomicBoolean overAdmitted = new AtomicBoolean();

        for (int i = 0; i < attempts; i++) {
            Thread thread = new Thread(() -> {
                try {
                    start.await(5, TimeUnit.SECONDS);
                    Optional<RequestBulkhead.Permit> permit = bulkhead.tryAdmit();
                    if (permit.isPresent()) {
                        if (bulkhead.snapshot().active() > maxConcurrent) {
                            overAdmitted.set(true);
                        }
                        permit.orElseThrow().release();
                    }
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            }, "bulkhead-concurrent-" + i);
            threads.add(thread);
            thread.start();
        }

        start.countDown();
        assertThat(done.await(30, TimeUnit.SECONDS)).isTrue();
        for (Thread thread : threads) {
            thread.join(5_000L);
        }

        RequestBulkhead.Snapshot snapshot = bulkhead.snapshot();
        assertThat(overAdmitted).isFalse();
        assertThat(snapshot.active()).isZero();
        assertThat(snapshot.available()).isEqualTo(maxConcurrent);
        assertThat(snapshot.waiting()).isZero();
        assertThat(snapshot.admittedTotal() + snapshot.rejectedTotal()).isEqualTo(attempts);
    }
}
