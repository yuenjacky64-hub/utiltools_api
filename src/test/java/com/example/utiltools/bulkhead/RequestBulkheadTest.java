package com.example.utiltools.bulkhead;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("RequestBulkhead")
class RequestBulkheadTest {

    private static BulkheadProperties properties(int maxConcurrent, long maxWaitMs) {
        return new BulkheadProperties(true, maxConcurrent, maxWaitMs);
    }

    private static BulkheadProperties fairProperties(int maxConcurrent, long maxWaitMs,
                                                     boolean perClientFairness) {
        return new BulkheadProperties(true, maxConcurrent, maxWaitMs, perClientFairness);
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

    // ---- per-client fair admission (INV-BULKHEAD-FAIR) -------------------------------------------

    /**
     * Runs the head-of-line scenario and returns what the selector did.
     *
     * <p>Client {@code A} owns the only permit and already has a three-deep backlog when client
     * {@code B} arrives last. Under a single arrival-ordered waiter queue (per-client fairness off,
     * i.e. the previous implementation) {@code B} is admitted only after A's whole backlog drains;
     * under per-client fairness {@code B} is admitted on the first release while A's next waiter is
     * still queued.</p>
     */
    private static FairnessRun runDeepBacklog(boolean perClientFairness) throws Exception {
        RequestBulkhead bulkhead = new RequestBulkhead(fairProperties(1, 5_000L, perClientFairness));
        RequestBulkhead.Permit holder = bulkhead.tryAdmit("10.0.0.1").orElseThrow();
        List<String> order = Collections.synchronizedList(new ArrayList<>());
        AtomicReference<Integer> waitingWhenBServed = new AtomicReference<>();
        CountDownLatch done = new CountDownLatch(4);
        int queued = 0;

        for (int i = 1; i <= 3; i++) {
            startPassThroughWaiter(bulkhead, "10.0.0.1", "A" + i, order, null, null, done);
            queued++;
            int expected = queued;
            awaitTrue("A" + i + " to queue", () -> bulkhead.snapshot().waiting() == expected);
        }
        startPassThroughWaiter(bulkhead, "10.0.0.2", "B", order, waitingWhenBServed, null, done);
        awaitTrue("B to queue", () -> bulkhead.snapshot().waiting() == 4);
        assertThat(bulkhead.snapshot().waitingClients())
                .as("two client lanes; the global FIFO fallback keeps a single lane")
                .isEqualTo(perClientFairness ? 2 : 1);

        long start = System.nanoTime();
        holder.release();
        assertThat(done.await(10, TimeUnit.SECONDS)).isTrue();
        long elapsedMs = Duration.ofNanos(System.nanoTime() - start).toMillis();

        return new FairnessRun(order, waitingWhenBServed.get(), elapsedMs, bulkhead.snapshot());
    }

    private static final class FairnessRun {

        private final List<String> order;
        private final Integer waitingWhenLastClientServed;
        private final long elapsedMs;
        private final RequestBulkhead.Snapshot snapshot;

        private FairnessRun(List<String> order, Integer waitingWhenLastClientServed, long elapsedMs,
                            RequestBulkhead.Snapshot snapshot) {
            this.order = List.copyOf(order);
            this.waitingWhenLastClientServed = waitingWhenLastClientServed;
            this.elapsedMs = elapsedMs;
            this.snapshot = snapshot;
        }
    }

    /** A waiter that records its admission order and immediately releases the permit again. */
    private static void startPassThroughWaiter(RequestBulkhead bulkhead, String clientKey, String label,
                                               List<String> order,
                                               AtomicReference<Integer> waitingWhenServed,
                                               AtomicInteger maxActive, CountDownLatch done) {
        Thread thread = new Thread(() -> {
            try {
                Optional<RequestBulkhead.Permit> permit = bulkhead.tryAdmit(clientKey);
                if (permit.isEmpty()) {
                    order.add(label + ":rejected");
                    return;
                }
                if (maxActive != null) {
                    maxActive.accumulateAndGet(bulkhead.snapshot().active(), Math::max);
                }
                order.add(label);
                if (waitingWhenServed != null) {
                    waitingWhenServed.compareAndSet(null, bulkhead.snapshot().waiting());
                }
                permit.orElseThrow().release();
            } finally {
                done.countDown();
            }
        }, "bulkhead-waiter-" + label);
        thread.start();
    }

    @Test
    @DisplayName("a newly arriving client is admitted before a deeper backlog of the permit owner")
    void deepBacklogAdmitsStarvedClientBeforeBackloggedClient() throws Exception {
        FairnessRun fair = runDeepBacklog(true);

        // B arrives last yet is served second: the first release went to B, not to A's backlog.
        assertThat(fair.order).containsExactly("A1", "B", "A2", "A3");
        assertThat(fair.order.get(1)).as("B is admitted on the first release").isEqualTo("B");
        assertThat(fair.waitingWhenLastClientServed)
                .as("A's next waiters are still queued when B is admitted").isEqualTo(2);
        assertThat(fair.elapsedMs).as("B is admitted within maxWaitMs").isLessThan(5_000L);
        assertThat(fair.snapshot.active()).isZero();
        assertThat(fair.snapshot.waiting()).isZero();
        assertThat(fair.snapshot.waitingClients()).isZero();
        assertThat(fair.snapshot.admittedTotal()).isEqualTo(5);
        assertThat(fair.snapshot.rejectedTotal()).isZero();
    }

    @Test
    @DisplayName("three waiting clients get one admission each per round and the permit bound holds")
    void roundRobinAdmitsEachWaitingClientOncePerRound() throws Exception {
        RequestBulkhead bulkhead = new RequestBulkhead(fairProperties(1, 5_000L, true));
        RequestBulkhead.Permit holder = bulkhead.tryAdmit("client-A").orElseThrow();
        List<String> order = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger maxActive = new AtomicInteger();
        CountDownLatch done = new CountDownLatch(6);

        int queued = 0;
        for (int round = 1; round <= 2; round++) {
            for (String client : List.of("client-A", "client-B", "client-C")) {
                String label = client.substring(client.length() - 1) + round;
                startPassThroughWaiter(bulkhead, client, label, order, null, maxActive, done);
                queued++;
                int expected = queued;
                awaitTrue(label + " to queue", () -> bulkhead.snapshot().waiting() == expected);
                assertThat(bulkhead.snapshot().waitingClients()).isLessThanOrEqualTo(3);
            }
        }

        holder.release();
        assertThat(done.await(10, TimeUnit.SECONDS)).isTrue();

        assertThat(order).containsExactly("A1", "B1", "C1", "A2", "B2", "C2");
        assertThat(maxActive).as("active never exceeded maxConcurrent").hasValue(1);
        RequestBulkhead.Snapshot snapshot = bulkhead.snapshot();
        assertThat(snapshot.active()).isZero();
        assertThat(snapshot.waiting()).isZero();
        assertThat(snapshot.waitingClients()).isZero();
        assertThat(snapshot.admittedTotal()).isEqualTo(7);
        assertThat(snapshot.rejectedTotal()).isZero();
    }

    @Test
    @DisplayName("a lone waiting client is not throttled below maxConcurrent")
    void singleWaitingClientUsesEveryFreePermit() throws Exception {
        RequestBulkhead bulkhead = new RequestBulkhead(fairProperties(3, 5_000L, true));
        List<RequestBulkhead.Permit> held = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            held.add(bulkhead.tryAdmit("10.0.0.9").orElseThrow());
        }

        CountDownLatch done = new CountDownLatch(3);
        List<RequestBulkhead.Permit> granted = Collections.synchronizedList(new ArrayList<>());
        for (int i = 0; i < 3; i++) {
            Thread waiter = new Thread(() -> {
                Optional<RequestBulkhead.Permit> permit = bulkhead.tryAdmit("10.0.0.9");
                permit.ifPresent(granted::add);
                done.countDown();
            }, "bulkhead-single-client-" + i);
            waiter.start();
        }

        awaitTrue("the three waiters to queue", () -> bulkhead.snapshot().waiting() == 3);
        assertThat(bulkhead.snapshot().waitingClients()).as("one lane, not three").isEqualTo(1);

        held.forEach(RequestBulkhead.Permit::release);
        assertThat(done.await(10, TimeUnit.SECONDS)).isTrue();

        assertThat(granted).hasSize(3);
        RequestBulkhead.Snapshot saturated = bulkhead.snapshot();
        assertThat(saturated.active()).isEqualTo(3);
        assertThat(saturated.available()).isZero();
        assertThat(saturated.waiting()).isZero();
        assertThat(saturated.waitingClients()).isZero();

        granted.forEach(RequestBulkhead.Permit::release);
        assertThat(bulkhead.snapshot().active()).isZero();
    }

    @Test
    @DisplayName("a timed-out and an interrupted waiter leave their lane exactly once")
    void timedOutAndInterruptedWaitersLeaveTheirLaneExactlyOnce() throws Exception {
        RequestBulkhead timingOut = new RequestBulkhead(fairProperties(1, 120L, true));
        RequestBulkhead.Permit timeoutHolder = timingOut.tryAdmit("client-A").orElseThrow();
        assertThat(timingOut.tryAdmit("client-B")).isEmpty();

        RequestBulkhead.Snapshot afterTimeout = timingOut.snapshot();
        assertThat(afterTimeout.rejectedTotal()).as("counted once, not twice").isEqualTo(1);
        assertThat(afterTimeout.waiting()).isZero();
        assertThat(afterTimeout.waitingClients()).as("the empty lane was dropped").isZero();
        assertThat(afterTimeout.active()).isEqualTo(1);
        assertThat(afterTimeout.available()).isZero();
        timeoutHolder.release();
        assertThat(timingOut.snapshot().active()).isZero();

        RequestBulkhead bulkhead = new RequestBulkhead(fairProperties(1, 5_000L, true));
        RequestBulkhead.Permit holder = bulkhead.tryAdmit("client-A").orElseThrow();

        AtomicBoolean interruptFlag = new AtomicBoolean();
        AtomicReference<Boolean> admitted = new AtomicReference<>();
        CountDownLatch interrupted = new CountDownLatch(1);
        Thread waiter = new Thread(() -> {
            try {
                admitted.set(bulkhead.tryAdmit("client-B").isPresent());
                interruptFlag.set(Thread.currentThread().isInterrupted());
            } finally {
                interrupted.countDown();
            }
        }, "bulkhead-fair-interrupted-waiter");
        waiter.start();

        awaitTrue("the waiter to queue", () -> bulkhead.snapshot().waiting() == 1);
        waiter.interrupt();
        assertThat(interrupted.await(5, TimeUnit.SECONDS)).isTrue();
        waiter.join(5_000L);

        assertThat(admitted.get()).isFalse();
        assertThat(interruptFlag).isTrue();
        RequestBulkhead.Snapshot afterInterrupt = bulkhead.snapshot();
        assertThat(afterInterrupt.rejectedTotal()).as("removed exactly once").isEqualTo(1);
        assertThat(afterInterrupt.waiting()).isZero();
        assertThat(afterInterrupt.waitingClients()).isZero();
        assertThat(afterInterrupt.active()).isEqualTo(1);

        // A later release still selects the next eligible client instead of leaking the wake-up.
        CountDownLatch served = new CountDownLatch(1);
        startPassThroughWaiter(bulkhead, "client-C", "C1",
                Collections.synchronizedList(new ArrayList<>()), null, null, served);
        awaitTrue("the replacement waiter to queue", () -> bulkhead.snapshot().waiting() == 1);
        holder.release();
        assertThat(served.await(5, TimeUnit.SECONDS)).isTrue();
        RequestBulkhead.Snapshot afterLateRelease = bulkhead.snapshot();
        assertThat(afterLateRelease.active()).isZero();
        assertThat(afterLateRelease.admittedTotal()).isEqualTo(2);
        assertThat(afterLateRelease.rejectedTotal()).isEqualTo(1);
        assertThat(afterLateRelease.waitingClients()).isZero();
    }

    @Test
    @DisplayName("a repeated or post-async release admits at most one waiter")
    void idempotentReleaseAdmitsAtMostOneWaiter() throws Exception {
        RequestBulkhead bulkhead = new RequestBulkhead(fairProperties(1, 5_000L, true));
        RequestBulkhead.Permit holder = bulkhead.tryAdmit("client-A").orElseThrow();

        CountDownLatch firstGranted = new CountDownLatch(1);
        CountDownLatch finishFirst = new CountDownLatch(1);
        CountDownLatch firstDone = new CountDownLatch(1);
        CountDownLatch secondGranted = new CountDownLatch(1);
        CountDownLatch secondDone = new CountDownLatch(1);

        Thread first = new Thread(() -> {
            try {
                Optional<RequestBulkhead.Permit> permit = bulkhead.tryAdmit("client-B");
                if (permit.isPresent()) {
                    firstGranted.countDown();
                    try {
                        finishFirst.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                    }
                    permit.orElseThrow().release();
                }
            } finally {
                firstDone.countDown();
            }
        }, "bulkhead-double-release-first");
        first.start();
        awaitTrue("the first waiter to queue", () -> bulkhead.snapshot().waiting() == 1);

        Thread second = new Thread(() -> {
            try {
                Optional<RequestBulkhead.Permit> permit = bulkhead.tryAdmit("client-C");
                if (permit.isPresent()) {
                    secondGranted.countDown();
                    permit.orElseThrow().release();
                }
            } finally {
                secondDone.countDown();
            }
        }, "bulkhead-double-release-second");
        second.start();
        awaitTrue("the second waiter to queue", () -> bulkhead.snapshot().waiting() == 2);
        assertThat(bulkhead.snapshot().waitingClients()).isEqualTo(2);

        // Three releases for a single permit must still admit exactly one waiter.
        holder.release();
        holder.release();
        holder.release();

        assertThat(firstGranted.await(5, TimeUnit.SECONDS)).isTrue();
        RequestBulkhead.Snapshot afterReleases = bulkhead.snapshot();
        assertThat(afterReleases.active()).isEqualTo(1);
        assertThat(afterReleases.waiting()).as("only one waiter was admitted").isEqualTo(1);
        assertThat(afterReleases.admittedTotal()).isEqualTo(2);
        assertThat(secondGranted.getCount()).as("the second waiter stays queued").isEqualTo(1L);

        // The async listener releasing the already released permit (a repeated release) changes nothing.
        holder.release();
        assertThat(bulkhead.snapshot().active()).isEqualTo(1);
        assertThat(bulkhead.snapshot().waiting()).isEqualTo(1);

        finishFirst.countDown();
        assertThat(firstDone.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(secondGranted.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(secondDone.await(5, TimeUnit.SECONDS)).isTrue();

        RequestBulkhead.Snapshot drained = bulkhead.snapshot();
        assertThat(drained.active()).isZero();
        assertThat(drained.available()).isEqualTo(1);
        assertThat(drained.waiting()).isZero();
        assertThat(drained.waitingClients()).isZero();
        assertThat(drained.admittedTotal()).isEqualTo(3);
    }

    @Test
    @DisplayName("disabling per-client fairness restores the global FIFO order without counter drift")
    void killSwitchRestoresGlobalFifoWithoutCounterDrift() throws Exception {
        FairnessRun fair = runDeepBacklog(true);
        FairnessRun fifo = runDeepBacklog(false);

        assertThat(fair.snapshot.perClientFairness()).isTrue();
        assertThat(fifo.snapshot.perClientFairness()).isFalse();
        assertThat(fifo.order)
                .as("the previous global FIFO order, head-of-line blocking included")
                .containsExactly("A1", "A2", "A3", "B");
        assertThat(fifo.order).isNotEqualTo(fair.order);

        assertThat(fair.snapshot.admittedTotal()).isEqualTo(fifo.snapshot.admittedTotal()).isEqualTo(5);
        assertThat(fair.snapshot.rejectedTotal()).isZero();
        assertThat(fifo.snapshot.rejectedTotal()).isZero();
        assertThat(fair.snapshot.active()).isZero();
        assertThat(fifo.snapshot.active()).isZero();
        assertThat(fair.snapshot.waitingClients()).isZero();
        assertThat(fifo.snapshot.waitingClients()).isZero();

        // The three-argument constructor stays source-compatible and keeps the switch on.
        assertThat(new BulkheadProperties(true, 4, 0L).perClientFairness()).isTrue();
    }

    private static BulkheadProperties cappedProperties(int maxConcurrent, long maxWaitMs,
                                                       int maxConcurrentPerClient) {
        return new BulkheadProperties(true, maxConcurrent, maxWaitMs, true, true, 3, 30_000L,
                1_024, 128, maxConcurrentPerClient);
    }

    @Test
    @DisplayName("a capped client is refused a third permit while another client still gets free ones, "
            + "and a release admits its parked waiter exactly once")
    void perClientCapRefusesThirdPermitAndAdmitsParkedWaiterExactlyOnceOnRelease() throws Exception {
        // Reject-instead-of-park: the capped client is refused while other clients still fit.
        RequestBulkhead rejectBulkhead = new RequestBulkhead(cappedProperties(4, 0L, 2));
        List<RequestBulkhead.Permit> capped = new ArrayList<>();
        capped.add(rejectBulkhead.tryAdmit("client-A").orElseThrow());
        capped.add(rejectBulkhead.tryAdmit("client-A").orElseThrow());

        assertThat(rejectBulkhead.tryAdmit("client-A")).as("third permit for the capped client")
                .isEmpty();
        assertThat(rejectBulkhead.snapshot().active()).as("refusal consumed no permit").isEqualTo(2);
        assertThat(rejectBulkhead.snapshot().available()).isEqualTo(2);
        assertThat(rejectBulkhead.snapshot().waiting()).as("refusal inserted no lane").isZero();
        assertThat(rejectBulkhead.snapshot().waitingClients()).isZero();
        assertThat(rejectBulkhead.snapshot().rejectedTotal()).isEqualTo(1);
        assertThat(rejectBulkhead.clientActiveCounts()).containsOnlyKeys("client-A").containsEntry(
                "client-A", 2);

        Optional<RequestBulkhead.Permit> otherPermit = rejectBulkhead.tryAdmit("client-B");
        assertThat(otherPermit)
                .as("another client still obtains a free permit while client-A is at its cap")
                .isPresent();
        RequestBulkhead.Permit otherFirst = otherPermit.orElseThrow();
        assertThat(rejectBulkhead.snapshot().active()).isEqualTo(3);
        RequestBulkhead.Permit otherSecond = rejectBulkhead.tryAdmit("client-B").orElseThrow();
        assertThat(rejectBulkhead.snapshot().active()).isEqualTo(4);
        assertThat(rejectBulkhead.snapshot().available()).isZero();
        assertThat(rejectBulkhead.tryAdmit("client-C")).as("the shared pool is full for everyone")
                .isEmpty();
        assertThat(rejectBulkhead.clientActiveCounts()).containsOnlyKeys("client-A", "client-B")
                .containsEntry("client-A", 2).containsEntry("client-B", 2);
        capped.forEach(RequestBulkhead.Permit::release);
        otherFirst.release();
        otherSecond.release();
        assertThat(rejectBulkhead.snapshot().active()).isZero();
        assertThat(rejectBulkhead.clientActiveCounts()).isEmpty();

        // Waiting path: the capped client parks in its lane without a permit and is admitted by the
        // single release that lowers its count, exactly once.
        RequestBulkhead bulkhead = new RequestBulkhead(cappedProperties(4, 5_000L, 2));
        RequestBulkhead.Permit first = bulkhead.tryAdmit("client-A").orElseThrow();
        RequestBulkhead.Permit second = bulkhead.tryAdmit("client-A").orElseThrow();
        assertThat(bulkhead.snapshot().admittedTotal()).isEqualTo(2);

        CountDownLatch granted = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        AtomicReference<Optional<RequestBulkhead.Permit>> parked = new AtomicReference<>();
        Thread waiter = new Thread(() -> {
            Optional<RequestBulkhead.Permit> permit = bulkhead.tryAdmit("client-A");
            parked.set(permit);
            if (permit.isPresent()) {
                granted.countDown();
                try {
                    finish.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
                permit.orElseThrow().release();
            }
        }, "bulkhead-capped-waiter");
        waiter.start();
        awaitTrue("client-A's third request to park in its lane", () -> bulkhead.snapshot().waiting() == 1);

        RequestBulkhead.Snapshot whileParked = bulkhead.snapshot();
        assertThat(whileParked.active()).as("a capped waiter consumes no permit").isEqualTo(2);
        assertThat(whileParked.admittedTotal()).isEqualTo(2);
        assertThat(whileParked.waitingClients()).isEqualTo(1);
        assertThat(bulkhead.clientActiveCounts()).containsOnlyKeys("client-A").containsEntry(
                "client-A", 2);

        // Another client is not blocked by the capped client's parked waiter.
        RequestBulkhead.Permit forOther = bulkhead.tryAdmit("client-B").orElseThrow();
        assertThat(bulkhead.snapshot().active()).isEqualTo(3);

        first.release();
        assertThat(granted.await(5, TimeUnit.SECONDS)).isTrue();
        RequestBulkhead.Snapshot afterRelease = bulkhead.snapshot();
        assertThat(afterRelease.active()).isEqualTo(3);
        assertThat(afterRelease.waiting()).isZero();
        assertThat(afterRelease.admittedTotal()).as("the parked waiter was admitted exactly once")
                .isEqualTo(4);
        assertThat(bulkhead.clientActiveCounts()).containsEntry("client-A", 2)
                .containsEntry("client-B", 1);

        // A second release with no waiter left changes nothing: no double admission, no double count.
        second.release();
        assertThat(bulkhead.snapshot().admittedTotal()).isEqualTo(4);
        assertThat(bulkhead.snapshot().active()).isEqualTo(2);
        assertThat(bulkhead.clientActiveCounts()).containsEntry("client-A", 1)
                .containsEntry("client-B", 1);

        finish.countDown();
        waiter.join(5_000);
        assertThat(parked.get()).as("the parked waiter was granted a permit").isPresent();
        forOther.release();

        RequestBulkhead.Snapshot drained = bulkhead.snapshot();
        assertThat(drained.active()).isZero();
        assertThat(drained.available()).isEqualTo(4);
        assertThat(drained.waiting()).isZero();
        assertThat(bulkhead.clientActiveCounts()).as("no client key is retained at zero")
                .isEmpty();
    }

    private static int sumCounts(RequestBulkhead bulkhead) {
        return bulkhead.clientActiveCounts().values().stream().mapToInt(Integer::intValue).sum();
    }

    @Test
    @DisplayName("default cap 0 preserves work-conserving admission and client counts sum to active")
    void defaultCapZeroPreservesWorkConservingBehaviourAndClientCountsSumToActive() throws Exception {
        assertThat(properties(4, 0L).maxConcurrentPerClient()).as("default cap is 0").isZero();

        // Work-conserving: with the cap disabled one client may hold every free permit.
        RequestBulkhead bulkhead = new RequestBulkhead(properties(4, 0L));
        List<RequestBulkhead.Permit> held = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            held.add(bulkhead.tryAdmit("client-A").orElseThrow());
            assertThat(sumCounts(bulkhead)).isEqualTo(bulkhead.snapshot().active());
        }
        assertThat(bulkhead.tryAdmit("client-A")).isEmpty();
        assertThat(bulkhead.clientActiveCounts()).containsOnlyKeys("client-A")
                .containsEntry("client-A", 4);
        assertThat(bulkhead.clientActiveCounts().values()).noneMatch(count -> count == 0);
        assertThat(sumCounts(bulkhead)).isEqualTo(4);

        held.forEach(RequestBulkhead.Permit::release);
        assertThat(bulkhead.snapshot().active()).isZero();
        assertThat(bulkhead.clientActiveCounts()).as("no zero-valued entry survives release")
                .isEmpty();
        assertThat(sumCounts(bulkhead)).isZero();

        // Interrupted admission: the loser leaves no lane, no permit and no zero-valued entry.
        RequestBulkhead interruptBulkhead = new RequestBulkhead(properties(1, 5_000L));
        RequestBulkhead.Permit holder = interruptBulkhead.tryAdmit("client-A").orElseThrow();
        AtomicReference<Optional<RequestBulkhead.Permit>> interrupted = new AtomicReference<>();
        Thread loser = new Thread(() -> interrupted.set(interruptBulkhead.tryAdmit("client-B")),
                "bulkhead-interrupted-loser");
        loser.start();
        awaitTrue("the waiter to park", () -> interruptBulkhead.snapshot().waiting() == 1);
        loser.interrupt();
        loser.join(5_000);

        assertThat(interrupted.get()).as("an interrupted wait admits nothing").isEmpty();
        RequestBulkhead.Snapshot afterInterrupt = interruptBulkhead.snapshot();
        assertThat(afterInterrupt.active()).isEqualTo(1);
        assertThat(afterInterrupt.waiting()).isZero();
        assertThat(afterInterrupt.waitingClients()).isZero();
        assertThat(afterInterrupt.rejectedTotal()).isEqualTo(1);
        assertThat(interruptBulkhead.clientActiveCounts()).containsOnlyKeys("client-A")
                .containsEntry("client-A", 1);
        assertThat(interruptBulkhead.clientActiveCounts().values()).noneMatch(count -> count == 0);
        assertThat(sumCounts(interruptBulkhead)).isEqualTo(afterInterrupt.active());
        holder.release();
        assertThat(interruptBulkhead.clientActiveCounts()).isEmpty();

        // Timed-out admission: same accounting, the map still sums to active and keeps no zero entry.
        RequestBulkhead timeoutBulkhead = new RequestBulkhead(properties(1, 50L));
        RequestBulkhead.Permit timedHolder = timeoutBulkhead.tryAdmit("client-A").orElseThrow();
        assertThat(timeoutBulkhead.tryAdmit("client-B")).as("the bounded wait expired").isEmpty();

        RequestBulkhead.Snapshot afterTimeout = timeoutBulkhead.snapshot();
        assertThat(afterTimeout.active()).isEqualTo(1);
        assertThat(afterTimeout.waiting()).isZero();
        assertThat(afterTimeout.waitingClients()).isZero();
        assertThat(afterTimeout.rejectedTotal()).isEqualTo(1);
        assertThat(timeoutBulkhead.clientActiveCounts()).containsOnlyKeys("client-A")
                .containsEntry("client-A", 1);
        assertThat(timeoutBulkhead.clientActiveCounts().values()).noneMatch(count -> count == 0);
        assertThat(sumCounts(timeoutBulkhead)).isEqualTo(afterTimeout.active());
        timedHolder.release();
        assertThat(timeoutBulkhead.snapshot().active()).isZero();
        assertThat(timeoutBulkhead.clientActiveCounts()).isEmpty();
    }
}
