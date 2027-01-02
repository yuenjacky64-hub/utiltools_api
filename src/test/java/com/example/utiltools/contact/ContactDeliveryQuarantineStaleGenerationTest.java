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
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Generation fencing proof for the delivery quarantine (REQ-05): a late completion from a reaped,
 * superseded or post-probe attempt can never close a newly opened quarantine, increment the
 * failure streak or clear another probe's ownership.
 */
class ContactDeliveryQuarantineStaleGenerationTest {

    private static final long LEASE_SECONDS = 30L;

    private final MutableClock clock = new MutableClock(Instant.parse("2027-01-02T00:00:00Z"));

    private FencingDispatcher dispatcher;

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
    @DisplayName("REQ-05/DOD-04: a late completion from a reaped generation cannot mutate the quarantine it opened")
    void lateCompletionFromAReapedGenerationMutatesNothing() {
        start(2, 16, 3, 50, 3, 0, 1, 5_000L, 16);
        dispatcher.ignoreInterrupts = true;
        dispatcher.holdAll(true);
        ContactSubmissionResponse stalled = service.submit(
                requestDeadline("stale", "stalls past its lease", 3600), "client-a");
        awaitCondition(() -> service.get(stalled.id()).status() == ContactStatus.DISPATCHING);

        // The lease reaper terminalizes generation 1 as a countable delivery failure: the single
        // failure at threshold 1 opens the quarantine.
        clock.advance(LEASE_SECONDS + 1L);
        assertThat(service.reapStaleDispatching()).isEqualTo(1);
        ContactSubmissionResponse reaped = service.get(stalled.id());
        assertThat(reaped.status()).isEqualTo(ContactStatus.FAILED);
        assertThat(reaped.currentAttempt().error())
                .isEqualTo(ContactSubmissionService.CONTACT_DELIVERY_LEASE_EXPIRED);
        ContactDeliveryQuarantineEntryResponse opened =
                service.deliveryQuarantineStatus().entries().get(0);
        assertThat(opened.state()).isEqualTo("OPEN");
        assertThat(opened.consecutiveFailures()).isEqualTo(1);
        assertThat(opened.openedAt()).isEqualTo(clock.instant());
        assertThat(opened.nextProbeAt()).isEqualTo(clock.instant().plusMillis(5_000L));

        // While OPEN the client's retry is refused (REQ-03): no admission, so nothing to fence.
        assertThatThrownBy(() -> service.retry(stalled.id()))
                .isInstanceOf(ContactDeliveryQuarantinedException.class);

        // After the cooldown the operator's retry becomes the single HALF_OPEN probe; its
        // delivery closes the entry with the failure streak reset.
        clock.advance(5L);
        ContactSubmissionResponse retrying = service.retry(stalled.id());
        assertThat(retrying.attempt()).isEqualTo(2);
        dispatcher.release(stalled.id() + "@2");
        awaitCondition(() -> service.get(stalled.id()).status() == ContactStatus.DELIVERED);
        ContactDeliveryQuarantineEntryResponse closed =
                service.deliveryQuarantineStatus().entries().get(0);
        assertThat(closed.quarantineId()).isEqualTo(opened.quarantineId());
        assertThat(closed.state()).isEqualTo("CLOSED");
        assertThat(closed.consecutiveFailures()).isZero();
        assertThat(closed.openedAt()).isNull();
        assertThat(closed.nextProbeAt()).isNull();

        // Generation 1's worker now returns a failure. Its generation is fenced out, so the newly
        // closed entry is untouched in every field: no failure counted, no reopen, no new id.
        dispatcher.fail(stalled.id() + "@1");
        dispatcher.release(stalled.id() + "@1");
        settle();
        assertThat(service.deliveryQuarantineStatus().entries().get(0)).isEqualTo(closed);
        assertThat(service.get(stalled.id()).status()).isEqualTo(ContactStatus.DELIVERED);

        // The client still delivers normally afterwards.
        dispatcher.holdAll(false);
        ContactSubmissionResponse after = service.submit(request("after-stale", "delivers"),
                "client-a");
        awaitCondition(() -> service.get(after.id()).status() == ContactStatus.DELIVERED);
        assertThat(service.deliveryQuarantineStatus().entries().get(0)).isEqualTo(closed);
    }

    @Test
    @DisplayName("REQ-05/DOD-04: a late failure from a superseded generation cannot increment the streak of an open quarantine")
    void lateFailureFromASupersededGenerationDoesNotCount() {
        start(2, 16, 3, 50, 3, 0, 2, 5_000L, 16);
        dispatcher.ignoreInterrupts = true;
        dispatcher.holdAll(true);
        ContactSubmissionResponse stalled = service.submit(
                requestDeadline("superseded", "stalls past its lease", 3600), "client-a");
        awaitCondition(() -> service.get(stalled.id()).status() == ContactStatus.DISPATCHING);

        // First countable failure: streak 1, still below the threshold of 2.
        clock.advance(LEASE_SECONDS + 1L);
        assertThat(service.reapStaleDispatching()).isEqualTo(1);
        ContactDeliveryQuarantineEntryResponse oneFailure =
                service.deliveryQuarantineStatus().entries().get(0);
        assertThat(oneFailure.state()).isEqualTo("CLOSED");
        assertThat(oneFailure.consecutiveFailures()).isEqualTo(1);
        String firstQuarantineId = oneFailure.quarantineId();

        // Generation 2 delivers: the streak resets to zero.
        service.retry(stalled.id());
        dispatcher.release(stalled.id() + "@2");
        awaitCondition(() -> service.get(stalled.id()).status() == ContactStatus.DELIVERED);
        assertThat(service.deliveryQuarantineStatus().entries().get(0).consecutiveFailures())
                .isZero();

        // The superseded generation-1 worker fails late: it must not count as a second failure.
        dispatcher.fail(stalled.id() + "@1");
        dispatcher.release(stalled.id() + "@1");
        settle();
        ContactDeliveryQuarantineEntryResponse afterStale = service.deliveryQuarantineStatus()
                .entries().get(0);
        assertThat(afterStale.state()).isEqualTo("CLOSED");
        assertThat(afterStale.consecutiveFailures()).isZero();
        assertThat(afterStale.quarantineId()).isEqualTo(firstQuarantineId);
        assertThat(afterStale.openedAt()).isNull();

        // Two genuine current-generation failures do open the quarantine, and it is a fresh
        // identity so the stale observation can never name the newer state.
        dispatcher.holdAll(false);
        dispatcher.failNext();
        awaitFailed(service.submit(request("gen2-a", "fails once"), "client-a").id());
        dispatcher.failNext();
        awaitFailed(service.submit(request("gen2-b", "fails twice"), "client-a").id());
        ContactDeliveryQuarantineEntryResponse opened =
                service.deliveryQuarantineStatus().entries().get(0);
        assertThat(opened.state()).isEqualTo("OPEN");
        assertThat(opened.consecutiveFailures()).isEqualTo(2);
        assertThat(opened.quarantineId()).isNotEqualTo(firstQuarantineId);
        assertThat(opened.openedAt()).isEqualTo(clock.instant());
        assertThat(opened.nextProbeAt()).isEqualTo(clock.instant().plusMillis(5_000L));
    }

    @Test
    @DisplayName("REQ-05/DOD-04: a stale completion from a superseded probe cannot clear the next probe's ownership")
    void staleProbeCompletionCannotClearTheNextProbeOwnership() {
        start(3, 16, 3, 50, 3, 0, 1, 5_000L, 16);
        dispatcher.ignoreInterrupts = true;

        // Threshold 1: one dispatch failure opens the quarantine.
        dispatcher.failNext();
        ContactSubmissionResponse opener = service.submit(request("probe-opener", "opens"),
                "client-a");
        awaitFailed(opener.id());
        clock.advance(5L);

        // The first probe is admitted and stalls past its lease.
        dispatcher.holdAll(true);
        ContactSubmissionResponse probeOne = service.submit(
                requestDeadline("probe-one", "probe one stalls", 3600), "client-a");
        awaitCondition(() -> service.get(probeOne.id()).status() == ContactStatus.DISPATCHING);
        assertThat(service.deliveryQuarantineStatus().probeInFlightCount()).isEqualTo(1);

        // Reaping the stalled probe reopens the entry with a fresh cooldown.
        clock.advance(LEASE_SECONDS + 1L);
        assertThat(service.reapStaleDispatching()).isEqualTo(1);
        assertThat(service.get(probeOne.id()).currentAttempt().error())
                .isEqualTo(ContactSubmissionService.CONTACT_DELIVERY_LEASE_EXPIRED);
        Instant reopenedAt = clock.instant();
        ContactDeliveryQuarantineEntryResponse reopened =
                service.deliveryQuarantineStatus().entries().get(0);
        assertThat(reopened.state()).isEqualTo("OPEN");
        assertThat(reopened.probeInFlight()).isFalse();
        assertThat(reopened.openedAt()).isEqualTo(reopenedAt);
        assertThat(reopened.nextProbeAt()).isEqualTo(reopenedAt.plusMillis(5_000L));

        // After the fresh cooldown a new submission claims the next probe and parks in flight.
        clock.advance(5L);
        ContactSubmissionResponse probeTwo = service.submit(
                requestDeadline("probe-two", "probe two in flight", 3600), "client-a");
        awaitCondition(() -> service.get(probeTwo.id()).status() == ContactStatus.DISPATCHING);
        ContactDeliveryQuarantineEntryResponse secondProbe =
                service.deliveryQuarantineStatus().entries().get(0);
        assertThat(secondProbe.state()).isEqualTo("HALF_OPEN");
        assertThat(secondProbe.probeInFlight()).isTrue();
        assertThat(secondProbe.nextProbeAt()).isEqualTo(clock.instant().plusMillis(5_000L));

        // The superseded probe-one worker fails late: it must not clear probe-two's ownership,
        // reopen the entry a second time or move the probe deadline.
        dispatcher.fail(probeOne.id() + "@1");
        dispatcher.release(probeOne.id() + "@1");
        settle();
        assertThat(service.deliveryQuarantineStatus().entries().get(0)).isEqualTo(secondProbe);
        assertThat(service.deliveryQuarantineStatus().probeInFlightCount()).isEqualTo(1);

        // probe-two still owns the entry: its success closes it with the streak reset.
        dispatcher.release(probeTwo.id() + "@1");
        awaitCondition(() -> service.get(probeTwo.id()).status() == ContactStatus.DELIVERED);
        ContactDeliveryQuarantineEntryResponse closed =
                service.deliveryQuarantineStatus().entries().get(0);
        assertThat(closed.state()).isEqualTo("CLOSED");
        assertThat(closed.probeInFlight()).isFalse();
        assertThat(closed.consecutiveFailures()).isZero();
        assertThat(closed.quarantineId()).isEqualTo(reopened.quarantineId());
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
        dispatcher = new FencingDispatcher();
        service = new ContactSubmissionService(dispatcher, workerCount, queueCapacity, 0L,
                maxAttempts, LEASE_SECONDS, 1000, 0, clock, 1000, 60_000, 1000, 3,
                maxActivePerClient, ContactSubmissionService.DEFAULT_PURGE_TOMBSTONE_CAPACITY, 0,
                ContactSubmissionService.DEFAULT_MAX_CLIENT_DISPATCH_GATES,
                ContactSubmissionService.DEFAULT_MAX_DISPATCHING_PER_CLIENT, maxDeadlineExtensions,
                maxPendingPerClient, threshold, cooldownMs, maxTrackedClients);
    }

    private ContactSubmissionResponse awaitFailed(String id) {
        awaitCondition(() -> service.get(id).status() == ContactStatus.FAILED);
        return service.get(id);
    }

    /** Gives a fenced late completion time to (not) mutate anything before asserting purity. */
    private static void settle() {
        try {
            Thread.sleep(150L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted while settling", e);
        }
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

    /** Worker double that parks every dispatch until the test releases that attempt key. */
    private static final class FencingDispatcher implements ContactDispatcher {

        private final Object monitor = new Object();

        private final Queue<Boolean> script = new ConcurrentLinkedQueue<>();

        private final List<String> calls = Collections.synchronizedList(new ArrayList<>());

        private final Set<String> released = ConcurrentHashMap.newKeySet();

        private final Set<String> failing = ConcurrentHashMap.newKeySet();

        private volatile boolean holdAll;

        private volatile boolean ignoreInterrupts;

        @Override
        public void dispatch(String submissionId, int generation) throws Exception {
            String key = submissionId + "@" + generation;
            calls.add(key);
            if (holdAll && !released.contains(key)) {
                synchronized (monitor) {
                    while (!released.contains(key)) {
                        try {
                            monitor.wait(50L);
                        } catch (InterruptedException e) {
                            if (!ignoreInterrupts) {
                                throw e;
                            }
                        }
                    }
                }
            }
            if (failing.contains(key) || Boolean.TRUE.equals(script.poll())) {
                throw new IllegalStateException("scripted dispatch failure for " + key);
            }
        }

        void holdAll(boolean value) {
            holdAll = value;
        }

        void fail(String key) {
            failing.add(key);
        }

        void failNext() {
            script.add(Boolean.TRUE);
        }

        void release(String key) {
            released.add(key);
            synchronized (monitor) {
                monitor.notifyAll();
            }
        }

        List<String> calls() {
            synchronized (calls) {
                return new ArrayList<>(calls);
            }
        }

        void releaseAll() {
            released.addAll(calls());
            synchronized (monitor) {
                monitor.notifyAll();
            }
        }
    }
}
