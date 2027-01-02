package com.example.utiltools.contact;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Concurrency contract of the per-client pending-admission budget — REQ-03, REQ-04, REQ-07 /
 * DOD-09.
 *
 * <p>Two races, both on a fixed small pool with a finite await deadline: (1) a pure admission race
 * — four submitter threads per client hammer {@code submit} against a parked dispatcher, so every
 * admitted row keeps its pending slot and the per-client budget is the binding gate; (2) a churn
 * race — submit, pause, resume, cancel and abort from four threads per client against a
 * short-lived dispatcher, so pending slots are taken and released concurrently through every
 * non-{@code shutdown} release path. Both phases assert that no per-client count ever exceeds the
 * configured cap, that the derived per-client counts sum exactly to {@code pendingAttempts}, and
 * that no count goes negative or is decremented twice.</p>
 */
@Timeout(30)
class ContactPendingBudgetConcurrencyTest {

    private static final int MAX_PENDING = 2;
    private static final int EXECUTION_LEASE_SECONDS = 30;
    private static final List<String> CLIENTS = List.of("client-a", "client-b", "client-c");
    private static final int THREADS_PER_CLIENT = 4;

    private final List<ContactSubmissionService> services = new ArrayList<>();
    private final List<ChurnDispatcher> dispatchers = new ArrayList<>();
    private ExecutorService pool;

    @AfterEach
    void tearDown() throws Exception {
        if (pool != null) {
            pool.shutdownNow();
            assertThat(pool.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
        dispatchers.forEach(ChurnDispatcher::release);
        for (ContactSubmissionService started : services) {
            started.shutdown();
        }
    }

    @Test
    @DisplayName("DOD-09: concurrent admission and release never exceeds the per-client pending cap "
            + "and never loses a pending slot")
    void concurrentAdmissionAndReleaseNeverExceedsPerClientCap() throws Exception {
        admissionRace();
        releaseChurn();
    }

    /**
     * Phase 1 — admission only. Every admitted row stays parked in the dispatcher, so a client's
     * pending count can only rise through {@code submit}; anything above the cap would be a budget
     * that leaks under contention.
     */
    private void admissionRace() throws Exception {
        ChurnDispatcher parked = new ChurnDispatcher(0L, true);
        ContactSubmissionService local = start(parked, 2, 60, 3, 20, MAX_PENDING);
        parked.park();

        Map<String, AtomicInteger> maxObserved = maxTrackers();
        Map<String, AtomicInteger> refused = newCounterTrackers();
        AtomicBoolean negative = new AtomicBoolean(false);
        CountDownLatch start = new CountDownLatch(1);
        pool = Executors.newFixedThreadPool(CLIENTS.size() * THREADS_PER_CLIENT);

        for (String client : CLIENTS) {
            for (int thread = 0; thread < THREADS_PER_CLIENT; thread++) {
                final int worker = thread;
                pool.submit(() -> {
                    await(start);
                    for (int iteration = 0; iteration < 15; iteration++) {
                        try {
                            local.submit(request(client + "-" + worker + "-" + iteration), client);
                        } catch (ContactPendingLimitExceededException expected) {
                            assertThat(expected.pending()).isEqualTo(MAX_PENDING);
                            assertThat(expected.limit()).isEqualTo(MAX_PENDING);
                            refused.get(client).incrementAndGet();
                        }
                        observe(local, client, maxObserved, negative);
                    }
                });
            }
        }
        start.countDown();
        drainPool();

        // Every client was capped: 60 attempts against a cap of 2 leaves the budget as the binding
        // gate, and no client ever held more than two pending rows.
        for (String client : CLIENTS) {
            assertThat(maxObserved.get(client).get()).isLessThanOrEqualTo(MAX_PENDING);
            assertThat(refused.get(client).get()).isPositive();
            assertThat(local.pendingAttemptsForClient(client)).isEqualTo(MAX_PENDING);
        }
        assertThat(negative.get()).isFalse();
        assertConserved(local);
        assertThat(local.pendingAttemptsTotal()).isEqualTo(CLIENTS.size() * MAX_PENDING);
        assertThat(sumPending(local)).isEqualTo(local.pendingAttemptsTotal());
    }

    /**
     * Phase 2 — admission and release churn. Submit, pause, resume, cancel and abort race per
     * client against a dispatcher that completes attempts after a short hold, so pending slots are
     * taken and given back concurrently on every release path.
     */
    private void releaseChurn() throws Exception {
        ChurnDispatcher churn = new ChurnDispatcher(3L, false);
        ContactSubmissionService local = start(churn, 3, 40, 2, 60, MAX_PENDING);
        churn.release();

        Map<String, AtomicInteger> maxObserved = maxTrackers();
        Map<String, ConcurrentLinkedQueue<String>> idsByClient = new LinkedHashMap<>();
        for (String client : CLIENTS) {
            idsByClient.put(client, new ConcurrentLinkedQueue<>());
        }
        AtomicBoolean negative = new AtomicBoolean(false);
        AtomicInteger budgetRefusals = new AtomicInteger();
        CountDownLatch start = new CountDownLatch(1);
        pool = Executors.newFixedThreadPool(CLIENTS.size() * THREADS_PER_CLIENT);

        for (String client : CLIENTS) {
            ConcurrentLinkedQueue<String> ids = idsByClient.get(client);
            for (int thread = 0; thread < THREADS_PER_CLIENT; thread++) {
                final int worker = thread;
                pool.submit(() -> {
                    await(start);
                    for (int iteration = 0; iteration < 40; iteration++) {
                        int op = (iteration + worker) % 5;
                        String known = ids.peek();
                        try {
                            if (op == 0 || known == null) {
                                ContactSubmissionResponse admitted = local.submit(
                                        request(client + "-c" + worker + "-" + iteration), client);
                                ids.add(admitted.id());
                            } else if (op == 1) {
                                local.pause(known, 1, "race pause");
                            } else if (op == 2) {
                                local.resume(known, 1);
                            } else if (op == 3) {
                                local.cancel(known);
                            } else {
                                local.abort(known, 1, "race abort");
                            }
                        } catch (ContactPendingLimitExceededException expected) {
                            assertThat(expected.pending()).isEqualTo(MAX_PENDING);
                            assertThat(expected.limit()).isEqualTo(MAX_PENDING);
                            budgetRefusals.incrementAndGet();
                        } catch (RuntimeException expected) {
                            // Lost races are the point of the phase: a transition conflict, a quota
                            // refusal or a queue-full refusal on a row another thread already moved
                            // is expected. The budgets themselves are asserted below.
                        }
                        observe(local, client, maxObserved, negative);
                        // An id is only a candidate while it is retained; refresh the head so the
                        // churn keeps working on live rows.
                        ids.remove(known);
                        if (known != null) {
                            ids.add(known);
                        }
                    }
                });
            }
        }
        start.countDown();
        drainPool();

        for (String client : CLIENTS) {
            assertThat(maxObserved.get(client).get()).isLessThanOrEqualTo(MAX_PENDING);
            assertThat(local.pendingAttemptsForClient(client)).isBetween(0, MAX_PENDING);
        }
        assertThat(negative.get()).isFalse();
        for (String client : CLIENTS) {
            // The churn really admitted rows (the budget refusals are asserted in phase 1, where
            // the cap is the only binding gate).
            assertThat(idsByClient.get(client)).isNotEmpty();
        }
        assertConserved(local);
        assertThat(sumPending(local)).isEqualTo(local.pendingAttemptsTotal());

        // Shutdown drains every remaining pending slot exactly once and leaves nothing negative.
        local.shutdown();
        assertThat(local.pendingAttemptsTotal()).isZero();
        assertThat(sumPending(local)).isZero();
        for (String client : CLIENTS) {
            assertThat(local.pendingAttemptsForClient(client)).isZero();
        }
        assertConserved(local);
    }

    // ------------------------------------------------------------------
    //  Helpers
    // ------------------------------------------------------------------

    private ContactSubmissionService start(ContactDispatcher target, int workerCount,
            int queueCapacity, int maxAttempts, int maxActive, int maxPending) {
        ContactSubmissionService started = new ContactSubmissionService(target, workerCount,
                queueCapacity, 3600L, maxAttempts, EXECUTION_LEASE_SECONDS, 200, 0,
                Clock.systemUTC(), 1000, 60_000, 1000, 3, maxActive, 100, 0, 20, 0, 5, maxPending);
        services.add(started);
        if (target instanceof ChurnDispatcher churn) {
            dispatchers.add(churn);
        }
        return started;
    }

    private static ContactSubmissionRequest request(String key) {
        return new ContactSubmissionRequest("Ada", "ada@example.com", "race message", key);
    }

    private static Map<String, AtomicInteger> maxTrackers() {
        Map<String, AtomicInteger> trackers = new LinkedHashMap<>();
        for (String client : CLIENTS) {
            trackers.put(client, new AtomicInteger());
        }
        return trackers;
    }

    private static Map<String, AtomicInteger> newCounterTrackers() {
        Map<String, AtomicInteger> trackers = new LinkedHashMap<>();
        for (String client : CLIENTS) {
            trackers.put(client, new AtomicInteger());
        }
        return trackers;
    }

    /** Samples the budgets after every mutation, so a transient overshoot is caught, not hidden. */
    private static void observe(ContactSubmissionService service, String client,
            Map<String, AtomicInteger> maxObserved, AtomicBoolean negative) {
        maxObserved.get(client).accumulateAndGet(service.pendingAttemptsForClient(client), Math::max);
        for (String sampled : CLIENTS) {
            int pending = service.pendingAttemptsForClient(sampled);
            if (pending < 0) {
                negative.set(true);
            }
            maxObserved.get(sampled).accumulateAndGet(pending, Math::max);
        }
        if (service.pendingAttemptsTotal() < 0) {
            negative.set(true);
        }
    }

    private static int sumPending(ContactSubmissionService service) {
        int sum = 0;
        for (String client : CLIENTS) {
            sum += service.pendingAttemptsForClient(client);
        }
        return sum;
    }

    private static void assertConserved(ContactSubmissionService service) {
        service.assertPendingConservation();
        assertThat(sumPending(service)).isEqualTo(service.pendingAttemptsTotal());
    }

    private void drainPool() throws Exception {
        pool.shutdown();
        assertThat(pool.awaitTermination(20, TimeUnit.SECONDS)).isTrue();
        pool = null;
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("start latch timed out");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /**
     * Dispatcher that holds each attempt for a fixed number of milliseconds (optionally until the
     * test releases it), so pending slots are held long enough to be contended.
     */
    private static final class ChurnDispatcher implements ContactDispatcher {

        private final long holdMillis;
        private final boolean holdUntilReleased;
        private final Object monitor = new Object();
        private boolean open;

        ChurnDispatcher(long holdMillis, boolean holdUntilReleased) {
            this.holdMillis = holdMillis;
            this.holdUntilReleased = holdUntilReleased;
        }

        void park() {
            synchronized (monitor) {
                open = false;
            }
        }

        void release() {
            synchronized (monitor) {
                open = true;
                monitor.notifyAll();
            }
        }

        @Override
        public void dispatch(String submissionId, int generation) throws Exception {
            if (holdUntilReleased) {
                synchronized (monitor) {
                    while (!open) {
                        monitor.wait(30_000L);
                    }
                }
                return;
            }
            if (holdMillis > 0) {
                Thread.sleep(holdMillis);
            }
        }
    }
}
