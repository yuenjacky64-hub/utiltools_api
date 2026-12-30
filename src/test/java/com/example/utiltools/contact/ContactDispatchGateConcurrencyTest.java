package com.example.utiltools.contact;

import com.example.utiltools.audit.model.JournalState;
import com.example.utiltools.audit.service.AuditJournalService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Concurrency tests for the contact dispatch admission gate (REQ-04 / DOD-07).
 *
 * <p>Both tests assert the same linearization property: because the gate check and the admission
 * reservation share {@code registryLock}, once {@code suspendDispatch} returns no admission can
 * enter {@code DISPATCHING}, every refused admission is a {@code 409
 * CONTACT_DISPATCH_SUSPENDED} ({@link ContactDispatchSuspendedException}) and leaves
 * {@code pendingAttempts}, the quota charge, the lane queues, the idempotency index and the audit
 * journal free of partial state. The first test makes the interleaving deterministic by holding
 * the registry monitor while the gate closes; the second lets live submitters race an
 * unsynchronized suspend and only asserts the invariant that must hold for any interleaving.</p>
 */
class ContactDispatchGateConcurrencyTest {

    private final MutableClock clock = new MutableClock();
    private GateDispatcher dispatcher;
    private ContactSubmissionService service;

    @AfterEach
    void tearDown() {
        if (dispatcher != null) {
            dispatcher.release();
        }
        if (service != null) {
            service.shutdown();
        }
    }

    /**
     * DOD-07 / REQ-04: admission attempts queued on the registry monitor while the gate closes are
     * every one of them refused, and a caller hammering the admission path after
     * {@code suspendDispatch} returned never admits anything - while the admission that committed
     * before the suspend still dispatches to completion.
     */
    @Test
    @DisplayName("REQ-04/DOD-07: after suspendDispatch returns no admission enters DISPATCHING and no refusal leaves partial state")
    void noAdmissionStartsAfterSuspendReturnsAndRefusalsLeaveNoPartialState() throws Exception {
        startGateService(2, 64, 3, 20);
        AuditJournalService journal = newJournal();
        service.setAuditJournal(journal);
        dispatcher.holdAll = true; // admitted rows stay DISPATCHING, so nothing drains mid-race

        // -- An admission that committed before the suspend stays admitted (REQ-04).
        ContactSubmissionResponse committed =
                service.submit(request("k-committed", "committed"), "client-committed");
        awaitCondition(() -> dispatcher.dispatchOrder().contains(committed.id() + "@1"));

        Object registryLock = readField(service, "registryLock");
        ExecutorService callers = Executors.newFixedThreadPool(8);
        try {
            List<Future<Throwable>> outcomes = new ArrayList<>();
            ContactDispatchGateResponse suspended;
            synchronized (registryLock) {
                // Six admission attempts queue on the registry monitor. The gate closes before the
                // monitor is released, so not one of them can admit an attempt.
                for (int i = 0; i < 6; i++) {
                    final int n = i;
                    outcomes.add(callers.submit(() -> {
                        try {
                            service.submit(request("k-race-" + n, "raced"), "client-race-" + n);
                            return null;
                        } catch (Throwable thrown) {
                            return thrown;
                        }
                    }));
                }
                suspended = service.suspendDispatch("delivery seam failing");
            }

            // Every raced admission is refused with the gate's own 409 and leaves nothing behind.
            for (Future<Throwable> outcome : outcomes) {
                Throwable thrown = outcome.get(10, TimeUnit.SECONDS);
                assertThat(thrown).isInstanceOf(ContactDispatchSuspendedException.class);
                assertThat(((ContactDispatchSuspendedException) thrown).suspendedAt())
                        .isEqualTo(suspended.suspendedAt());
            }
            assertThat(submissionRegistry()).hasSize(1);
            assertThat(idempotencyIndex()).containsOnlyKeys("k-committed");
            assertThat((Object) readField(service, "pendingAttempts")).isEqualTo(1);
            Map<String, Object> lanes = readField(service, "lanes");
            for (int i = 0; i < 6; i++) {
                assertThat(activeSubmissionsOf("client-race-" + i)).isZero();
                assertThat(lanes).doesNotContainKey("client-race-" + i);
            }
            assertThat(journal.size()).isEqualTo(1); // only the committed attempt's entry
            assertThat(journal.list(10, JournalState.PENDING)).hasSize(1);
            assertThat(journal.list(10, JournalState.FAILED)).isEmpty();

            // After the suspend returned, a caller hammering the admission path never gets in.
            Future<Integer> hammered = callers.submit(() -> {
                int refused = 0;
                for (int i = 0; i < 25; i++) {
                    try {
                        service.submit(request("k-after-" + i, "after suspend"),
                                "client-after-" + i);
                    } catch (ContactDispatchSuspendedException e) {
                        refused++;
                    }
                }
                return refused;
            });
            assertThat(hammered.get(10, TimeUnit.SECONDS)).isEqualTo(25);
            assertThat(submissionRegistry()).hasSize(1);
            assertThat(idempotencyIndex()).containsOnlyKeys("k-committed");
            assertThat((Object) readField(service, "pendingAttempts")).isEqualTo(1);
            assertThat(journal.size()).isEqualTo(1);

            // The committed admission is unaffected by both gate moves and still completes.
            assertThat(service.resumeDispatch(suspended.suspensionId()).suspended()).isFalse();
            dispatcher.holdAll = false;
            dispatcher.release();
            pollUntil(committed.id(), ContactStatus.DELIVERED);

            assertThat((Object) readField(service, "pendingAttempts")).isEqualTo(0);
            assertThat((Map<String, Integer>) readField(service, "activeSubmissions")).isEmpty();
            assertThat(journal.size()).isEqualTo(1);
            assertThat(journal.list(10, JournalState.SUCCEEDED)).hasSize(1);
        } finally {
            callers.shutdownNow();
        }
    }

    /**
     * DOD-07 / REQ-04: an unsynchronized suspend racing live submitters admits nothing after it
     * returns. Every attempt that did commit is a complete admission (attempt 1, admitted once, one
     * journal entry, one idempotency mapping) and every refusal is the gate's own 409.
     */
    @Test
    @DisplayName("REQ-04/DOD-07: an unsynchronized suspend racing live submitters admits nothing after it returns")
    void suspendRacingLiveSubmittersAdmitsNothingAfterItReturns() throws Exception {
        startGateService(2, 256, 3, 20);
        AuditJournalService journal = newJournal();
        service.setAuditJournal(journal);
        dispatcher.holdAll = true;

        int threads = 6;
        int submitsPerThread = 8;
        ExecutorService callers = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<List<Throwable>>> outcomes = new ArrayList<>();
        try {
            for (int t = 0; t < threads; t++) {
                final int id = t;
                outcomes.add(callers.submit(() -> {
                    start.await();
                    List<Throwable> thrown = new ArrayList<>();
                    for (int n = 0; n < submitsPerThread; n++) {
                        try {
                            service.submit(request("k-live-" + id + "-" + n, "live"),
                                    "client-live-" + id + "-" + n);
                        } catch (Throwable failure) {
                            thrown.add(failure);
                        }
                    }
                    return thrown;
                }));
            }
            start.countDown();
            ContactDispatchGateResponse suspended = service.suspendDispatch("delivery seam failing");
            Instant suspendedAt = suspended.suspendedAt();

            int refused = 0;
            for (Future<List<Throwable>> outcome : outcomes) {
                for (Throwable thrown : outcome.get(10, TimeUnit.SECONDS)) {
                    assertThat(thrown).isInstanceOf(ContactDispatchSuspendedException.class);
                    assertThat(((ContactDispatchSuspendedException) thrown).suspendedAt())
                            .isEqualTo(suspendedAt);
                    refused++;
                }
            }

            // The registry can only hold rows admitted before the suspend returned, and every one
            // of them is a complete admission: no partial state anywhere.
            Map<String, Object> registry = submissionRegistry();
            int admitted = registry.size();
            assertThat(admitted + refused).isEqualTo(threads * submitsPerThread);
            assertThat(idempotencyIndex()).hasSize(admitted);
            assertThat((Object) readField(service, "pendingAttempts")).isEqualTo(admitted);
            assertThat(journal.size()).isEqualTo(admitted);
            for (Map.Entry<String, Object> entry : registry.entrySet()) {
                ContactSubmissionResponse row = service.get(entry.getKey());
                assertThat(row.attempt()).isEqualTo(1);
                assertThat(row.status()).isEqualTo(ContactStatus.DISPATCHING);
            }
            for (int t = 0; t < threads; t++) {
                for (int n = 0; n < submitsPerThread; n++) {
                    String client = "client-live-" + t + "-" + n;
                    assertThat(activeSubmissionsOf(client)).isBetween(0, 1);
                }
            }

            // Resume and release: every admitted attempt still drains, no refusal left residue.
            assertThat(service.resumeDispatch(suspended.suspensionId()).suspended()).isFalse();
            dispatcher.holdAll = false;
            dispatcher.release();
            awaitCondition(() -> {
                Object pending = readField(service, "pendingAttempts");
                return Integer.valueOf(0).equals(pending);
            });
            for (String id : submissionRegistry().keySet()) {
                assertThat(service.get(id).status()).isEqualTo(ContactStatus.DELIVERED);
            }
            assertThat((Map<String, Integer>) readField(service, "activeSubmissions")).isEmpty();
            assertThat(journal.size()).isEqualTo(admitted);
            assertThat(journal.list(100, JournalState.SUCCEEDED)).hasSize(admitted);
        } finally {
            callers.shutdownNow();
        }
    }

    // ---------------------------------------------------------------------
    //  Harness
    // ---------------------------------------------------------------------

    private ContactSubmissionService startGateService(int workerCount, int queueCapacity,
            int maxAttempts, int maxActive) {
        dispatcher = new GateDispatcher();
        service = new ContactSubmissionService(dispatcher, workerCount, queueCapacity, 0L,
                maxAttempts, 30, 1000, 0, clock, 1000, 60_000, 1000, 3, maxActive);
        return service;
    }

    private static ContactSubmissionRequest request(String key, String message) {
        return new ContactSubmissionRequest("Ada", "ada@example.com", message, key);
    }

    private ContactSubmissionResponse pollUntil(String id, ContactStatus status) {
        long deadline = System.currentTimeMillis() + 5_000;
        ContactSubmissionResponse snapshot;
        while (true) {
            snapshot = service.get(id);
            if (snapshot.status() == status) {
                return snapshot;
            }
            if (System.currentTimeMillis() >= deadline) {
                throw new AssertionError("never matched for " + id + ", saw " + snapshot.status());
            }
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        }
    }

    private static void awaitCondition(java.util.function.Supplier<Boolean> condition) {
        long deadline = System.currentTimeMillis() + 5_000;
        while (!condition.get()) {
            if (System.currentTimeMillis() >= deadline) {
                throw new AssertionError("condition never matched");
            }
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        }
    }

    /** The named client's active (charged, non-terminal) submission count. */
    private int activeSubmissionsOf(String client) {
        Map<String, Integer> active = readField(service, "activeSubmissions");
        Integer count = active.get(client);
        return count == null ? 0 : count;
    }

    /** The live {@code submissions} registry, seen as raw rows. */
    private Map<String, Object> submissionRegistry() {
        return readField(service, "submissions");
    }

    /** The live {@code idempotencyIndex}. */
    private Map<String, String> idempotencyIndex() {
        return readField(service, "idempotencyIndex");
    }

    @SuppressWarnings("unchecked")
    private static <T> T readField(Object target, String name) {
        try {
            Field field = target.getClass().getDeclaredField(name);
            field.setAccessible(true);
            return (T) field.get(target);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static AuditJournalService newJournal() {
        return new AuditJournalService(new ObjectMapper(), 5_000, 10_000_000, 60L);
    }

    /** Dispatcher that can hold every attempt (interrupt-responsive) and never fails a generation. */
    private static final class GateDispatcher implements ContactDispatcher {
        final ConcurrentLinkedQueue<Integer> calls = new ConcurrentLinkedQueue<>();
        final ConcurrentLinkedQueue<String> dispatchOrder = new ConcurrentLinkedQueue<>();
        final Set<Integer> failGenerations = ConcurrentHashMap.newKeySet();
        volatile boolean holdAll;
        private final Object monitor = new Object();
        private boolean open;

        /** Opens the hold: every parked dispatch returns. Idempotent and one-shot. */
        void release() {
            synchronized (monitor) {
                open = true;
                monitor.notifyAll();
            }
        }

        List<Integer> calls() {
            return List.copyOf(calls);
        }

        List<String> dispatchOrder() {
            return List.copyOf(dispatchOrder);
        }

        @Override
        public void dispatch(String submissionId, int generation) throws Exception {
            calls.add(generation);
            dispatchOrder.add(submissionId + "@" + generation);
            if (holdAll) {
                synchronized (monitor) {
                    if (!open) {
                        monitor.wait(60_000L); // bounded, interrupt-responsive
                    }
                }
            }
            if (failGenerations.contains(generation)) {
                throw new IllegalStateException("dispatcher failure for generation " + generation);
            }
        }
    }

    /** Mutable clock: the service stamps every lease, heartbeat and gate instant from it. */
    private static final class MutableClock extends Clock {
        private final AtomicLong epochNanos = new AtomicLong(
                Instant.parse("2026-01-01T00:00:00Z").toEpochMilli() * 1_000_000L);

        MutableClock advance(long seconds) {
            epochNanos.addAndGet(seconds * 1_000_000_000L);
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(epochNanos.get() / 1_000_000L);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }
}
