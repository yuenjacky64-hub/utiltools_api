package com.example.utiltools.contact;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.reflect.Field;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Worker-thread proof of the single-probe invariant and of the probe release paths (REQ-04,
 * REQ-03): at cooldown expiry exactly one of many simultaneous admissions becomes the
 * {@code HALF_OPEN} probe, probe success closes and probe failure reopens the entry with a fresh
 * cooldown, and every probe release path (pause, cancellation, deadline expiry, and a downstream
 * quota/queue/gate refusal) releases the probe exactly once without wedging the client.
 */
class ContactDeliveryQuarantineConcurrencyTest {

    private static final long LEASE_SECONDS = 30L;

    private final MutableClock clock = new MutableClock(Instant.parse("2027-01-02T00:00:00Z"));

    private ProbeDispatcher dispatcher;

    private ContactSubmissionService service;

    @AfterEach
    void tearDown() {
        if (dispatcher != null) {
            dispatcher.releaseAll();
        }
        if (service != null) {
            service.shutdown();
        }
    }

    @Test
    @DisplayName("REQ-04/DOD-03: at cooldown expiry exactly one of many simultaneous admissions becomes the probe")
    void exactlyOneConcurrentAdmissionBecomesTheProbe() throws Exception {
        start(2, 16, 3, 50, 3, 0, 1, 5_000L, 16);
        ContactDeliveryQuarantineEntryResponse opened = openQuarantine();
        clock.advance(5L);

        // Hold the winner inside the dispatcher so its probe stays in flight for the whole burst.
        dispatcher.hold();
        int threads = 16;
        CyclicBarrier barrier = new CyclicBarrier(threads);
        List<String> winners = Collections.synchronizedList(new ArrayList<>());
        List<ContactDeliveryQuarantinedException> refusals =
                Collections.synchronizedList(new ArrayList<>());
        List<Thread> started = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            int index = i;
            Thread thread = new Thread(() -> {
                try {
                    barrier.await(10, TimeUnit.SECONDS);
                    ContactSubmissionResponse admitted = service.submit(
                            request("burst-" + index, "burst message " + index), "client-a");
                    winners.add(admitted.id());
                } catch (ContactDeliveryQuarantinedException refused) {
                    refusals.add(refused);
                } catch (Exception e) {
                    throw new AssertionError("unexpected admission outcome", e);
                }
            }, "probe-racer-" + i);
            started.add(thread);
            thread.start();
        }
        for (Thread thread : started) {
            thread.join(20_000L);
        }

        assertThat(winners).hasSize(1);
        assertThat(refusals).hasSize(threads - 1);
        ContactDeliveryQuarantineStatusResponse duringProbe = service.deliveryQuarantineStatus();
        assertThat(duringProbe.halfOpenCount()).isEqualTo(1);
        assertThat(duringProbe.probeInFlightCount()).isEqualTo(1);
        assertThat(duringProbe.openCount()).isZero();
        assertThat(duringProbe.entries()).hasSize(1);
        ContactDeliveryQuarantineEntryResponse probe = duringProbe.entries().get(0);
        assertThat(probe.quarantineId()).isEqualTo(opened.quarantineId());
        assertThat(probe.state()).isEqualTo("HALF_OPEN");
        assertThat(probe.halfOpen()).isTrue();
        assertThat(probe.probeInFlight()).isTrue();
        assertThat(probe.consecutiveFailures()).isEqualTo(1);
        assertThat(probe.openedAt()).isEqualTo(opened.openedAt());
        // Claiming the probe stamps a bounded probe deadline from the cooldown.
        assertThat(probe.nextProbeAt()).isEqualTo(clock.instant().plusMillis(5_000L));
        for (ContactDeliveryQuarantinedException refused : refusals) {
            assertThat(refused.quarantineId()).isEqualTo(probe.quarantineId());
            assertThat(refused.threshold()).isEqualTo(1);
            assertThat(refused.retryAfterSeconds()).isBetween(1, 5);
        }

        // Exactly one row was admitted: the opening failure plus the single probe attempt.
        assertThat(service.list(100)).hasSize(2);
        String winner = winners.get(0);
        awaitCondition(() -> dispatcher.calls().contains(winner + "@1"));

        // Probe success closes the entry with the failure streak reset.
        dispatcher.releaseAll();
        assertThat(awaitDelivered(winner).status()).isEqualTo(ContactStatus.DELIVERED);
        ContactDeliveryQuarantineEntryResponse closed =
                service.deliveryQuarantineStatus().entries().get(0);
        assertThat(closed.state()).isEqualTo("CLOSED");
        assertThat(closed.halfOpen()).isFalse();
        assertThat(closed.probeInFlight()).isFalse();
        assertThat(closed.consecutiveFailures()).isZero();
        assertThat(closed.openedAt()).isNull();
        assertThat(closed.nextProbeAt()).isNull();
        assertThat(closed.quarantineId()).isEqualTo(opened.quarantineId());

        // The client is fully deliverable again.
        ContactSubmissionResponse after = service.submit(request("after-probe", "delivers"),
                "client-a");
        assertThat(awaitDelivered(after.id()).status()).isEqualTo(ContactStatus.DELIVERED);
    }

    @Test
    @DisplayName("REQ-04/DOD-03: probe failure reopens the entry with a fresh cooldown")
    void probeFailureReopensTheEntryWithAFreshCooldown() {
        start(2, 16, 3, 50, 3, 0, 1, 5_000L, 16);
        ContactDeliveryQuarantineEntryResponse opened = openQuarantine();
        clock.advance(5L);

        dispatcher.hold();
        ContactSubmissionResponse probeRow = service.submit(
                requestDeadline("probe-fail", "probe fails", 3600), "client-a");
        awaitDispatched(probeRow.id());
        assertThat(service.deliveryQuarantineStatus().probeInFlightCount()).isEqualTo(1);

        dispatcher.failNext();
        dispatcher.releaseAll();
        assertThat(awaitTerminal(probeRow.id()).status()).isEqualTo(ContactStatus.FAILED);

        Instant reopenedAt = clock.instant();
        ContactDeliveryQuarantineEntryResponse reopened =
                service.deliveryQuarantineStatus().entries().get(0);
        assertThat(reopened.state()).isEqualTo("OPEN");
        assertThat(reopened.probeInFlight()).isFalse();
        assertThat(reopened.halfOpen()).isFalse();
        // Reopening from HALF_OPEN starts a fresh failure streak of one, with a fresh cooldown.
        assertThat(reopened.consecutiveFailures()).isEqualTo(1);
        assertThat(reopened.quarantineId()).isEqualTo(opened.quarantineId());
        assertThat(reopened.openedAt()).isEqualTo(reopenedAt);
        assertThat(reopened.nextProbeAt()).isEqualTo(reopenedAt.plusMillis(5_000L));
        assertThat(reopened.openedAt()).isAfter(opened.openedAt());

        // The fresh cooldown refuses again, with the remaining wait in Retry-After.
        assertThatThrownBy(() -> service.submit(request("blocked-again", "refused"), "client-a"))
                .isInstanceOf(ContactDeliveryQuarantinedException.class)
                .satisfies(error -> {
                    ContactDeliveryQuarantinedException refused =
                            (ContactDeliveryQuarantinedException) error;
                    assertThat(refused.retryAfterSeconds()).isEqualTo(5);
                    assertThat(refused.quarantineId()).isEqualTo(opened.quarantineId());
                });

        // After the fresh cooldown the next admission is the probe and closes the entry.
        clock.advance(5L);
        ContactSubmissionResponse second = service.submit(request("probe-ok", "probe delivers"),
                "client-a");
        assertThat(awaitDelivered(second.id()).status()).isEqualTo(ContactStatus.DELIVERED);
        ContactDeliveryQuarantineEntryResponse closed =
                service.deliveryQuarantineStatus().entries().get(0);
        assertThat(closed.state()).isEqualTo("CLOSED");
        assertThat(closed.consecutiveFailures()).isZero();
        assertThat(closed.probeInFlight()).isFalse();
    }

    @Test
    @DisplayName("REQ-04/DOD-03: pausing a pre-dispatch probe releases it exactly once and never wedges the client")
    void pauseOfAQueuedProbeReleasesItExactlyOnce() {
        start(2, 16, 3, 50, 3, 0, 1, 5_000L, 16);
        openQuarantine();
        clock.advance(5L);

        dispatcher.hold();
        ContactSubmissionResponse probeRow = service.submit(
                requestDeadline("probe-pause", "probe paused", 3600), "client-a");
        awaitDispatched(probeRow.id());
        assertThat(service.deliveryQuarantineStatus().probeInFlightCount()).isEqualTo(1);

        // The transient pre-dispatch QUEUED shape is the row a pause may hold out of the pool.
        setField(rowOf(probeRow.id()), "status", ContactStatus.QUEUED);
        setField(rowOf(probeRow.id()), "dispatchStarted", false);
        Instant pausedAt = clock.instant();
        assertThat(service.pause(probeRow.id(), 1, "operator pause").status())
                .isEqualTo(ContactStatus.PAUSED);

        ContactDeliveryQuarantineEntryResponse released =
                service.deliveryQuarantineStatus().entries().get(0);
        assertThat(released.state()).isEqualTo("OPEN");
        assertThat(released.probeInFlight()).isFalse();
        assertThat(released.halfOpen()).isFalse();
        assertThat(released.consecutiveFailures()).isEqualTo(1);
        assertThat(released.openedAt()).isEqualTo(pausedAt);
        assertThat(released.nextProbeAt()).isEqualTo(pausedAt.plusMillis(5_000L));

        // Releasing the parked worker afterwards cannot release, reopen or re-own anything again.
        dispatcher.releaseAll();
        settle();
        assertThat(service.deliveryQuarantineStatus().entries().get(0)).isEqualTo(released);
        assertThat(service.get(probeRow.id()).status()).isEqualTo(ContactStatus.PAUSED);

        // The client is not wedged: the next probe after the cooldown closes the entry.
        clock.advance(5L);
        ContactSubmissionResponse after = service.submit(request("after-pause", "probe delivers"),
                "client-a");
        assertThat(awaitDelivered(after.id()).status()).isEqualTo(ContactStatus.DELIVERED);
        assertThat(service.deliveryQuarantineStatus().entries().get(0).state()).isEqualTo("CLOSED");
    }

    @Test
    @DisplayName("REQ-04/DOD-03: cancelling a pre-dispatch probe releases it exactly once and never wedges the client")
    void cancelOfAQueuedProbeReleasesItExactlyOnce() {
        start(2, 16, 3, 50, 3, 0, 1, 5_000L, 16);
        openQuarantine();
        clock.advance(5L);

        dispatcher.hold();
        ContactSubmissionResponse probeRow = service.submit(
                requestDeadline("probe-cancel", "probe cancelled", 3600), "client-a");
        awaitDispatched(probeRow.id());
        assertThat(service.deliveryQuarantineStatus().probeInFlightCount()).isEqualTo(1);

        setField(rowOf(probeRow.id()), "status", ContactStatus.QUEUED);
        setField(rowOf(probeRow.id()), "dispatchStarted", false);
        Instant cancelledAt = clock.instant();
        assertThat(service.cancel(probeRow.id()).status()).isEqualTo(ContactStatus.CANCELLED);

        ContactDeliveryQuarantineEntryResponse released =
                service.deliveryQuarantineStatus().entries().get(0);
        assertThat(released.state()).isEqualTo("OPEN");
        assertThat(released.probeInFlight()).isFalse();
        assertThat(released.consecutiveFailures()).isEqualTo(1);
        assertThat(released.openedAt()).isEqualTo(cancelledAt);
        assertThat(released.nextProbeAt()).isEqualTo(cancelledAt.plusMillis(5_000L));

        dispatcher.releaseAll();
        settle();
        assertThat(service.deliveryQuarantineStatus().entries().get(0)).isEqualTo(released);

        clock.advance(5L);
        ContactSubmissionResponse after = service.submit(request("after-cancel", "probe delivers"),
                "client-a");
        assertThat(awaitDelivered(after.id()).status()).isEqualTo(ContactStatus.DELIVERED);
        assertThat(service.deliveryQuarantineStatus().entries().get(0).state()).isEqualTo("CLOSED");
    }

    @Test
    @DisplayName("REQ-04/DOD-03: deadline expiry of an in-flight probe releases it exactly once and never wedges the client")
    void deadlineExpiryOfAnInFlightProbeReleasesItExactlyOnce() {
        start(2, 16, 3, 50, 3, 0, 1, 5_000L, 16);
        openQuarantine();
        clock.advance(5L);

        dispatcher.ignoreInterrupts = true;
        dispatcher.hold();
        ContactSubmissionResponse probeRow = service.submit(
                requestDeadline("probe-deadline", "probe deadline expires", 5), "client-a");
        awaitDispatched(probeRow.id());
        assertThat(service.deliveryQuarantineStatus().probeInFlightCount()).isEqualTo(1);

        clock.advance(6L);
        Instant expiredAt = clock.instant();
        assertThat(service.reapExpiredDeadlines()).isEqualTo(1);
        assertThat(service.get(probeRow.id()).currentAttempt().error())
                .isEqualTo(ContactSubmissionService.CONTACT_DEADLINE_EXCEEDED);

        ContactDeliveryQuarantineEntryResponse released =
                service.deliveryQuarantineStatus().entries().get(0);
        assertThat(released.state()).isEqualTo("OPEN");
        assertThat(released.probeInFlight()).isFalse();
        // A lapsed total-life bound is not a delivery failure: the streak is untouched.
        assertThat(released.consecutiveFailures()).isEqualTo(1);
        assertThat(released.openedAt()).isEqualTo(expiredAt);
        assertThat(released.nextProbeAt()).isEqualTo(expiredAt.plusMillis(5_000L));

        // The interrupted worker's late completion is fenced and cannot release a second time.
        dispatcher.releaseAll();
        awaitCondition(() -> dispatcher.parkedCount() == 0);
        settle();
        assertThat(service.deliveryQuarantineStatus().entries().get(0)).isEqualTo(released);

        clock.advance(5L);
        ContactSubmissionResponse after = service.submit(
                request("after-deadline", "probe delivers"), "client-a");
        assertThat(awaitDelivered(after.id()).status()).isEqualTo(ContactStatus.DELIVERED);
        assertThat(service.deliveryQuarantineStatus().entries().get(0).state()).isEqualTo("CLOSED");
    }

    @Test
    @DisplayName("REQ-04/DOD-03: a queue-full refusal of the probe admission burns no probe slot")
    void queueFullRefusalOfTheProbeAdmissionBurnsNoProbeSlot() {
        start(1, 1, 3, 50, 3, 0, 1, 5_000L, 16);
        ContactDeliveryQuarantineEntryResponse opened = openQuarantine();
        clock.advance(5L);

        // Fill the whole pending pool (workerCount + queueCapacity = 2) with another client.
        dispatcher.hold();
        ContactSubmissionResponse first = service.submit(
                requestDeadline("fill-1", "fills the worker", 3600), "client-b");
        awaitDispatched(first.id());
        ContactSubmissionResponse second = service.submit(
                requestDeadline("fill-2", "fills the queue", 3600), "client-b");

        assertThatThrownBy(() -> service.submit(request("probe-refused", "queue full"), "client-a"))
                .isInstanceOf(ContactQueueFullException.class);
        ContactDeliveryQuarantineStatusResponse afterRefusal = service.deliveryQuarantineStatus();
        ContactDeliveryQuarantineEntryResponse entry = afterRefusal.entries().get(0);
        assertThat(entry).isEqualTo(opened);
        assertThat(afterRefusal.probeInFlightCount()).isZero();
        assertThat(afterRefusal.halfOpenCount()).isZero();

        // The probe slot is still free: the client is admitted as the probe once there is room.
        dispatcher.releaseAll();
        assertThat(awaitDelivered(first.id()).status()).isEqualTo(ContactStatus.DELIVERED);
        assertThat(awaitDelivered(second.id()).status()).isEqualTo(ContactStatus.DELIVERED);
        ContactSubmissionResponse probe = service.submit(request("probe-ok", "probe delivers"),
                "client-a");
        assertThat(awaitDelivered(probe.id()).status()).isEqualTo(ContactStatus.DELIVERED);
        assertThat(service.deliveryQuarantineStatus().entries().get(0).state()).isEqualTo("CLOSED");
    }

    @Test
    @DisplayName("REQ-04/DOD-03: a per-client gate refusal of the probe admission burns no probe slot")
    void clientGateRefusalOfTheProbeAdmissionBurnsNoProbeSlot() {
        start(2, 16, 3, 50, 3, 0, 1, 5_000L, 16);

        // A delivered row for the client is the selector the per-client gate needs.
        ContactSubmissionResponse selector = service.submit(
                request("gate-selector", "delivers before the quarantine"), "client-a");
        assertThat(awaitDelivered(selector.id()).status()).isEqualTo(ContactStatus.DELIVERED);
        ContactDeliveryQuarantineEntryResponse opened = openQuarantine();
        clock.advance(5L);

        ContactClientDispatchGateResponse gate = service.suspendClientDispatch(selector.id(),
                "downstream outage");
        assertThatThrownBy(() -> service.submit(request("probe-gated", "gate closed"), "client-a"))
                .isInstanceOf(ContactDispatchSuspendedException.class);
        ContactDeliveryQuarantineStatusResponse afterRefusal = service.deliveryQuarantineStatus();
        ContactDeliveryQuarantineEntryResponse entry = afterRefusal.entries().get(0);
        assertThat(entry).isEqualTo(opened);
        assertThat(afterRefusal.probeInFlightCount()).isZero();

        service.resumeClientDispatch(gate.suspensionId());
        ContactSubmissionResponse probe = service.submit(request("probe-ok", "probe delivers"),
                "client-a");
        assertThat(awaitDelivered(probe.id()).status()).isEqualTo(ContactStatus.DELIVERED);
        assertThat(service.deliveryQuarantineStatus().entries().get(0).state()).isEqualTo("CLOSED");
    }

    /** Opens client-a's quarantine at threshold 1 with one scripted dispatch failure. */
    private ContactDeliveryQuarantineEntryResponse openQuarantine() {
        dispatcher.failNext();
        ContactSubmissionResponse failing = service.submit(request("opener", "opens"), "client-a");
        assertThat(awaitTerminal(failing.id()).status()).isEqualTo(ContactStatus.FAILED);
        ContactDeliveryQuarantineEntryResponse entry =
                service.deliveryQuarantineStatus().entries().get(0);
        assertThat(entry.state()).isEqualTo("OPEN");
        assertThat(entry.consecutiveFailures()).isEqualTo(1);
        return entry;
    }

    private ContactSubmissionRequest request(String idempotencyKey, String message) {
        return new ContactSubmissionRequest("Ada Lovelace", "ada@example.com", message,
                idempotencyKey, null);
    }

    private ContactSubmissionRequest requestDeadline(String idempotencyKey, String message,
            int deadlineSeconds) {
        return new ContactSubmissionRequest("Ada Lovelace", "ada@example.com", message,
                idempotencyKey, deadlineSeconds);
    }

    private void start(int workerCount, int queueCapacity, int maxAttempts,
            int maxActivePerClient, int maxDeadlineExtensions, int maxPendingPerClient,
            int threshold, long cooldownMs, int maxTrackedClients) {
        dispatcher = new ProbeDispatcher();
        service = new ContactSubmissionService(dispatcher, workerCount, queueCapacity, 0L,
                maxAttempts, LEASE_SECONDS, 1000, 0, clock, 1000, 60_000, 1000, 3,
                maxActivePerClient, ContactSubmissionService.DEFAULT_PURGE_TOMBSTONE_CAPACITY, 0,
                ContactSubmissionService.DEFAULT_MAX_CLIENT_DISPATCH_GATES,
                ContactSubmissionService.DEFAULT_MAX_DISPATCHING_PER_CLIENT, maxDeadlineExtensions,
                maxPendingPerClient, threshold, cooldownMs, maxTrackedClients);
    }

    private void awaitDispatched(String id) {
        awaitCondition(() -> dispatcher.calls().contains(id + "@1"));
    }

    private Object rowOf(String id) {
        return submissionRegistry().get(id);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> submissionRegistry() {
        try {
            Field field = ContactSubmissionService.class.getDeclaredField("submissions");
            field.setAccessible(true);
            return (Map<String, Object>) field.get(service);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    /** White-box write used only to reach the transient pre-dispatch QUEUED shape. */
    private static void setField(Object target, String name, Object value) {
        try {
            Field field = target.getClass().getDeclaredField(name);
            field.setAccessible(true);
            field.set(target, value);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    /** Gives a fenced late completion time to (not) mutate anything before asserting purity. */
    private static void settle() {
        try {
            Thread.sleep(120L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted while settling", e);
        }
    }

    private ContactSubmissionResponse awaitTerminal(String id) {
        awaitCondition(() -> {
            ContactStatus status = service.get(id).status();
            return status == ContactStatus.DELIVERED || status == ContactStatus.FAILED
                    || status == ContactStatus.DEAD_LETTERED || status == ContactStatus.CANCELLED;
        });
        return service.get(id);
    }

    private ContactSubmissionResponse awaitDelivered(String id) {
        awaitCondition(() -> service.get(id).status() == ContactStatus.DELIVERED);
        return service.get(id);
    }

    private static void awaitCondition(BooleanSupplier condition) {
        long deadline = System.nanoTime() + 10_000_000_000L;
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(10L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("interrupted while waiting for the contact worker", e);
            }
        }
        throw new AssertionError("condition not reached within 10s");
    }

    private static final class MutableClock extends Clock {

        private final AtomicLong millis;

        MutableClock(Instant start) {
            this.millis = new AtomicLong(start.toEpochMilli());
        }

        void advance(long seconds) {
            millis.addAndGet(seconds * 1000L);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(millis.get());
        }
    }

    /** Worker double: scripted failures plus controllable parking for in-flight attempts. */
    private static final class ProbeDispatcher implements ContactDispatcher {

        private final Object monitor = new Object();

        private final Queue<Boolean> script = new ConcurrentLinkedQueue<>();

        private final List<String> calls = Collections.synchronizedList(new ArrayList<>());

        private final Set<String> parkIds = ConcurrentHashMap.newKeySet();

        private int parked;

        private boolean open;

        private volatile boolean holdAll;

        private volatile boolean ignoreInterrupts;

        @Override
        public void dispatch(String submissionId, int generation) throws Exception {
            calls.add(submissionId + "@" + generation);
            synchronized (monitor) {
                if (holdAll) {
                    parkIds.add(submissionId);
                }
                if (parkIds.contains(submissionId)) {
                    parked++;
                    monitor.notifyAll();
                    try {
                        while (!open && parkIds.contains(submissionId)) {
                            try {
                                monitor.wait(50L);
                            } catch (InterruptedException e) {
                                if (!ignoreInterrupts) {
                                    throw e;
                                }
                            }
                        }
                    } finally {
                        parked--;
                        monitor.notifyAll();
                    }
                }
            }
            if (Boolean.TRUE.equals(script.poll())) {
                throw new IllegalStateException("scripted dispatch failure for " + submissionId);
            }
        }

        void failNext() {
            script.add(Boolean.TRUE);
        }

        void hold() {
            synchronized (monitor) {
                open = false;
                holdAll = true;
            }
        }

        void releaseAll() {
            synchronized (monitor) {
                holdAll = false;
                parkIds.clear();
                open = true;
                monitor.notifyAll();
            }
        }

        int parkedCount() {
            synchronized (monitor) {
                return parked;
            }
        }

        List<String> calls() {
            synchronized (calls) {
                return new ArrayList<>(calls);
            }
        }
    }
}
