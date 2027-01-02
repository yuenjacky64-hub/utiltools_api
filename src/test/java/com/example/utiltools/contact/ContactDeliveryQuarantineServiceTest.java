package com.example.utiltools.contact;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.utiltools.audit.service.AuditJournalService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.lang.reflect.Field;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Service-level proof of the per-delivery-identity quarantine state machine (REQ-01..REQ-06):
 * consecutive current-generation dispatcher failures open one client's quarantine at the
 * threshold, other clients keep delivering, success resets the streak, excluded failures do not
 * count, every gated admission path is refused with the bounded {@code 429} without mutating any
 * row, idempotency, quota, retry-budget or journal state, and the operator reset closes and
 * re-mints entries (REQ-06).
 */
class ContactDeliveryQuarantineServiceTest {

    private static final long LEASE_SECONDS = 30L;

    private final MutableClock clock = new MutableClock(Instant.parse("2027-01-02T00:00:00Z"));

    private QuarantineDispatcher dispatcher;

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
    @DisplayName("REQ-02/DOD-02: consecutive dispatcher failures open one client's quarantine and other clients keep delivering")
    void consecutiveDispatcherFailuresOpenOnlyThatClientsQuarantine() {
        start(2, 8, 1, 50, 0, 0, 2, 5_000L, 16);
        Instant openedAt = clock.instant();

        dispatcher.failNext();
        ContactSubmissionResponse first = service.submit(request("a-1", "first failure"), "client-a");
        assertThat(awaitTerminal(first.id()).status()).isEqualTo(ContactStatus.DEAD_LETTERED);

        ContactDeliveryQuarantineStatusResponse afterOne = service.deliveryQuarantineStatus();
        assertThat(afterOne.threshold()).isEqualTo(2);
        assertThat(afterOne.cooldownMs()).isEqualTo(5_000L);
        assertThat(afterOne.maxTrackedClients()).isEqualTo(16);
        assertThat(afterOne.openCount()).isZero();
        assertThat(afterOne.halfOpenCount()).isZero();
        assertThat(afterOne.trackedCount()).isEqualTo(1);
        ContactDeliveryQuarantineEntryResponse streakOne = afterOne.entries().get(0);
        assertThat(streakOne.state()).isEqualTo("CLOSED");
        assertThat(streakOne.consecutiveFailures()).isEqualTo(1);
        assertThat(streakOne.openedAt()).isNull();
        assertThat(streakOne.nextProbeAt()).isNull();
        assertThat(streakOne.probeInFlight()).isFalse();
        assertThat(streakOne.operatorResetCount()).isZero();

        // Another client is untouched by the streak: it still delivers normally.
        ContactSubmissionResponse other = service.submit(request("b-1", "other client"), "client-b");
        assertThat(awaitDelivered(other.id()).status()).isEqualTo(ContactStatus.DELIVERED);
        assertThat(service.deliveryQuarantineStatus().trackedCount()).isEqualTo(1);

        // A success for the failing client resets its streak inside the same window.
        ContactSubmissionResponse success = service.submit(request("a-success", "recovers"), "client-a");
        assertThat(awaitDelivered(success.id()).status()).isEqualTo(ContactStatus.DELIVERED);
        ContactDeliveryQuarantineEntryResponse afterSuccess =
                service.deliveryQuarantineStatus().entries().get(0);
        assertThat(afterSuccess.state()).isEqualTo("CLOSED");
        assertThat(afterSuccess.consecutiveFailures()).isZero();

        // One failure is not enough after the reset; the second consecutive failure opens it.
        dispatcher.failNext();
        ContactSubmissionResponse second = service.submit(request("a-2", "second failure"), "client-a");
        assertThat(awaitTerminal(second.id()).status()).isEqualTo(ContactStatus.DEAD_LETTERED);
        assertThat(service.deliveryQuarantineStatus().openCount()).isZero();

        dispatcher.failNext();
        ContactSubmissionResponse third = service.submit(request("a-3", "third failure"), "client-a");
        assertThat(awaitTerminal(third.id()).status()).isEqualTo(ContactStatus.DEAD_LETTERED);

        ContactDeliveryQuarantineStatusResponse opened = service.deliveryQuarantineStatus();
        assertThat(opened.openCount()).isEqualTo(1);
        assertThat(opened.entries()).hasSize(1);
        ContactDeliveryQuarantineEntryResponse entry = opened.entries().get(0);
        assertThat(entry.state()).isEqualTo("OPEN");
        assertThat(entry.consecutiveFailures()).isEqualTo(2);
        assertThat(entry.openedAt()).isEqualTo(openedAt);
        assertThat(entry.nextProbeAt()).isEqualTo(openedAt.plusMillis(5_000L));
        assertThat(entry.probeInFlight()).isFalse();

        // The refused admission carries only bounded, payload-free details.
        assertThatThrownBy(() -> service.submit(request("a-4", "refused"), "client-a"))
                .isInstanceOf(ContactDeliveryQuarantinedException.class)
                .satisfies(error -> {
                    ContactDeliveryQuarantinedException refused =
                            (ContactDeliveryQuarantinedException) error;
                    assertThat(ContactDeliveryQuarantinedException.ERROR_CODE)
                            .isEqualTo("CONTACT_DELIVERY_QUARANTINED");
                    assertThat(refused.quarantineId()).isEqualTo(entry.quarantineId());
                    assertThat(refused.quarantineId()).isNotEqualTo("client-a");
                    assertThat(refused.retryAfterSeconds()).isEqualTo(5);
                    assertThat(refused.threshold()).isEqualTo(2);
                });

        // The quarantined client is refused, the other client still delivers.
        ContactSubmissionResponse stillFine = service.submit(request("b-2", "still fine"), "client-b");
        assertThat(awaitDelivered(stillFine.id()).status()).isEqualTo(ContactStatus.DELIVERED);
    }

    @Test
    @DisplayName("REQ-02/DOD-02: excluded outcomes (deadline expiry, cancellation, operator abort, downstream refusal) never count")
    void excludedOutcomesNeverIncrementTheFailureStreak() {
        start(1, 1, 3, 50, 3, 0, 1, 5_000L, 16);

        // 1. Deadline expiry of an in-flight attempt is not a delivery failure.
        dispatcher.hold();
        ContactSubmissionResponse expired = service.submit(
                requestDeadline("x-1", "past its deadline", 5), "client-a");
        awaitDispatched(expired.id());
        clock.advance(8L);
        assertThat(service.reapExpiredDeadlines()).isEqualTo(1);
        assertThat(service.get(expired.id()).currentAttempt().error())
                .isEqualTo(ContactSubmissionService.CONTACT_DEADLINE_EXCEEDED);
        assertThat(service.deliveryQuarantineStatus().trackedCount()).isZero();

        // 2. A cancelled queued row is not a delivery failure either.
        ContactSubmissionResponse cancelled = service.submit(
                requestDeadline("x-2", "cancelled", 3600), "client-a");
        awaitDispatched(cancelled.id());
        // The transient pre-dispatch QUEUED shape is the row cancellation may drain.
        setField(rowOf(cancelled.id()), "status", ContactStatus.QUEUED);
        setField(rowOf(cancelled.id()), "dispatchStarted", false);
        assertThat(service.cancel(cancelled.id()).status()).isEqualTo(ContactStatus.CANCELLED);
        assertThat(service.deliveryQuarantineStatus().trackedCount()).isZero();
        dispatcher.release(cancelled.id());

        // 3. An operator abort dead-letters the row without counting against the client.
        ContactSubmissionResponse aborted = service.submit(
                requestDeadline("x-3", "aborted", 3600), "client-a");
        awaitDispatched(aborted.id());
        assertThat(service.abort(aborted.id(), 1, "operator abort").status())
                .isEqualTo(ContactStatus.DEAD_LETTERED);
        assertThat(service.deliveryQuarantineStatus().trackedCount()).isZero();
        dispatcher.releaseAll();

        // 4. A queue-full refusal happens before any attempt, so it cannot count either.
        dispatcher.hold();
        ContactSubmissionResponse first = service.submit(
                requestDeadline("x-4", "fills the worker", 3600), "client-b");
        awaitDispatched(first.id());
        service.submit(requestDeadline("x-5", "fills the queue", 3600), "client-b");
        assertThatThrownBy(() -> service.submit(request("x-6", "queue full"), "client-c"))
                .isInstanceOf(ContactQueueFullException.class);
        dispatcher.releaseAll();
        awaitCondition(() -> service.get(first.id()).status() == ContactStatus.DELIVERED);

        ContactDeliveryQuarantineStatusResponse status = service.deliveryQuarantineStatus();
        assertThat(status.openCount()).isZero();
        assertThat(status.entries()).isEmpty();
        assertThat(status.trackedCount()).isZero();
    }

    @Test
    @DisplayName("REQ-03/DOD-02: every gated admission path refuses with the bounded 429 and mutates nothing")
    void everyGatedAdmissionPathIsRefusedSideEffectFree() {
        start(2, 16, 3, 50, 3, 0, 1, 5_000L, 16);
        AuditJournalService journal = newJournal();
        service.setAuditJournal(journal);

        // Row A: a deadline-expired row for the client (a legal deadline-extension target).
        dispatcher.hold();
        ContactSubmissionResponse rowA = service.submit(
                requestDeadline("a-expired", "past its deadline", 5), "client-a");
        awaitDispatched(rowA.id());
        clock.advance(8L);
        assertThat(service.reapExpiredDeadlines()).isEqualTo(1);
        dispatcher.releaseAll();
        dispatcher.hold();

        // Row B: an operator-aborted row (a legal redrive target).
        ContactSubmissionResponse rowB = service.submit(
                requestDeadline("b-abort", "abort me", 3600), "client-a");
        awaitDispatched(rowB.id());
        assertThat(service.abort(rowB.id(), 1, "operator abort").status())
                .isEqualTo(ContactStatus.DEAD_LETTERED);
        dispatcher.releaseAll();
        dispatcher.hold();

        // Row D: a paused row (a legal resume target).
        ContactSubmissionResponse rowD = service.submit(
                requestDeadline("d-pause", "pause me", 3600), "client-a");
        awaitDispatched(rowD.id());
        // Reach the transient pre-dispatch QUEUED shape (the worker is parked short of the fence).
        setField(rowOf(rowD.id()), "status", ContactStatus.QUEUED);
        setField(rowOf(rowD.id()), "dispatchStarted", false);
        assertThat(service.pause(rowD.id(), 1, "operator pause").status())
                .isEqualTo(ContactStatus.PAUSED);
        dispatcher.releaseAll();

        // Row C: the single failure that opens the quarantine at threshold 1.
        dispatcher.failEverything = true;
        ContactSubmissionResponse rowC = service.submit(
                request("c-key", "opens the quarantine"), "client-a");
        assertThat(awaitTerminal(rowC.id()).status()).isEqualTo(ContactStatus.FAILED);
        dispatcher.failEverything = false;

        ContactDeliveryQuarantineStatusResponse statusBefore = service.deliveryQuarantineStatus();
        ContactDeliveryQuarantineEntryResponse entry = statusBefore.entries().get(0);
        assertThat(entry.state()).isEqualTo("OPEN");
        assertThat(statusBefore.openCount()).isEqualTo(1);

        int rowsBefore = service.list(100).size();
        int journalBefore = journal.size();
        int callsBefore = dispatcher.calls().size();
        ContactSubmissionResponse rowABefore = service.get(rowA.id());
        ContactSubmissionResponse rowBBefore = service.get(rowB.id());
        ContactSubmissionResponse rowCBefore = service.get(rowC.id());
        ContactSubmissionResponse rowDBefore = service.get(rowD.id());

        assertRefused(() -> service.submit(request("blocked", "no row"), "client-a"), entry);
        assertRefused(() -> service.retry(rowC.id()), entry);
        assertRefused(() -> service.redrive(rowB.id()), entry);
        assertRefused(() -> service.extendDeadline(rowA.id(), 1, 30, "extend"), entry);
        assertRefused(() -> service.resume(rowD.id(), 1), entry);

        // Nothing was reserved, admitted, re-attempted or journalled by any refusal.
        assertThat(service.get(rowA.id())).isEqualTo(rowABefore);
        assertThat(service.get(rowB.id())).isEqualTo(rowBBefore);
        assertThat(service.get(rowC.id())).isEqualTo(rowCBefore);
        assertThat(service.get(rowD.id())).isEqualTo(rowDBefore);
        assertThat(service.list(100)).hasSize(rowsBefore);
        assertThat(journal.size()).isEqualTo(journalBefore);
        assertThat(dispatcher.calls()).hasSize(callsBefore);
        assertThat(service.deliveryQuarantineStatus()).isEqualTo(statusBefore);

        // The automatic retry scanner defers its due row instead of admitting it.
        clock.advance(2L);
        assertThat(service.retryDueSubmissions(clock.instant())).isZero();
        ContactSubmissionResponse deferred = service.get(rowC.id());
        assertThat(deferred.status()).isEqualTo(ContactStatus.FAILED);
        assertThat(deferred.attempt()).isEqualTo(1);
        assertThat(deferred.currentAttempt().nextRetryAt())
                .isAfterOrEqualTo(rowCBefore.currentAttempt().nextRetryAt());
        assertThat(dispatcher.calls()).hasSize(callsBefore);
        assertThat(journal.size()).isEqualTo(journalBefore);

        // An idempotent replay of an existing row is still served: it takes no new admission.
        assertThat(service.submit(request("c-key", "opens the quarantine"), "client-a").id())
                .isEqualTo(rowC.id());
        assertThat(service.list(100)).hasSize(rowsBefore);
    }

    @Test
    @DisplayName("REQ-06: the operator reset closes an open entry, counts the reset and the id is re-minted on the next open")
    void operatorResetClosesAnOpenEntryAndTheIdIsReMintedOnTheNextOpen() {
        start(2, 8, 3, 50, 3, 0, 1, 5_000L, 16);

        dispatcher.failNext();
        ContactSubmissionResponse failing = service.submit(request("r-1", "opens"), "client-a");
        awaitTerminal(failing.id());
        ContactDeliveryQuarantineEntryResponse open =
                service.deliveryQuarantineStatus().entries().get(0);
        assertThat(open.state()).isEqualTo("OPEN");

        assertThatThrownBy(() -> service.resetDeliveryQuarantine("no-such-entry", "operator reset"))
                .isInstanceOf(ContactDeliveryQuarantineNotFoundException.class);
        assertThatThrownBy(() -> service.resetDeliveryQuarantine(open.quarantineId(), "   "))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(service.deliveryQuarantineStatus().entries().get(0)).isEqualTo(open);

        ContactDeliveryQuarantineEntryResponse reset =
                service.resetDeliveryQuarantine(open.quarantineId(), "operator reset");
        assertThat(reset.quarantineId()).isEqualTo(open.quarantineId());
        assertThat(reset.state()).isEqualTo("CLOSED");
        assertThat(reset.consecutiveFailures()).isZero();
        assertThat(reset.openedAt()).isNull();
        assertThat(reset.nextProbeAt()).isNull();
        assertThat(reset.probeInFlight()).isFalse();
        assertThat(reset.operatorResetCount()).isEqualTo(1);

        // The client is admitted again, and a closed entry can never be reset a second time.
        ContactSubmissionResponse delivered = service.submit(request("r-2", "after reset"), "client-a");
        assertThat(awaitDelivered(delivered.id()).status()).isEqualTo(ContactStatus.DELIVERED);
        assertThatThrownBy(() -> service.resetDeliveryQuarantine(open.quarantineId(), "again"))
                .isInstanceOf(ContactDeliveryQuarantineConflictException.class)
                .satisfies(error -> assertThat(
                        ((ContactDeliveryQuarantineConflictException) error).kind())
                        .isEqualTo(ContactDeliveryQuarantineConflictException.Kind.NOT_QUARANTINED));

        // Re-opening re-mints the opaque id: the stale observation no longer names a live entry.
        dispatcher.failNext();
        ContactSubmissionResponse reopenedBy = service.submit(request("r-3", "opens again"), "client-a");
        awaitTerminal(reopenedBy.id());
        ContactDeliveryQuarantineEntryResponse reopened =
                service.deliveryQuarantineStatus().entries().get(0);
        assertThat(reopened.state()).isEqualTo("OPEN");
        assertThat(reopened.quarantineId()).isNotEqualTo(open.quarantineId());
        assertThat(reopened.operatorResetCount()).isEqualTo(1);
        assertThatThrownBy(() -> service.resetDeliveryQuarantine(open.quarantineId(), "stale id"))
                .isInstanceOf(ContactDeliveryQuarantineNotFoundException.class);
    }

    @Test
    @DisplayName("REQ-01/DOD-02: threshold 0 disables the feature - nothing is tracked and nothing is refused")
    void disabledThresholdNeverTracksOrRefuses() {
        start(2, 8, 3, 50, 3, 0, 0, 5_000L, 16);

        for (int i = 0; i < 3; i++) {
            dispatcher.failNext();
            ContactSubmissionResponse failing = service.submit(request("d-" + i, "fails " + i),
                    "client-a");
            awaitTerminal(failing.id());
        }

        ContactDeliveryQuarantineStatusResponse status = service.deliveryQuarantineStatus();
        assertThat(status.threshold()).isZero();
        assertThat(status.trackedCount()).isZero();
        assertThat(status.openCount()).isZero();
        assertThat(status.entries()).isEmpty();
        assertThat(status.capacityRefusalCount()).isZero();

        ContactSubmissionResponse admitted = service.submit(request("d-next", "still admitted"),
                "client-a");
        assertThat(awaitDelivered(admitted.id()).status()).isEqualTo(ContactStatus.DELIVERED);
    }

    @Test
    @DisplayName("REQ-05/DOD-02: bounded registry pressure evicts only CLOSED entries and never a live OPEN one")
    void boundedRegistryEvictsOnlyClosedEntries() {
        start(2, 16, 3, 50, 3, 0, 2, 5_000L, 2);

        // client-a opens (threshold 2) and stays open for the whole cooldown.
        dispatcher.failNext();
        awaitTerminal(service.submit(request("e-a1", "opens a-1"), "client-a").id());
        dispatcher.failNext();
        awaitTerminal(service.submit(request("e-a2", "opens a-2"), "client-a").id());
        ContactDeliveryQuarantineEntryResponse open =
                service.deliveryQuarantineStatus().entries().get(0);
        assertThat(open.state()).isEqualTo("OPEN");
        assertThat(open.consecutiveFailures()).isEqualTo(2);

        // client-b and client-c only ever take a single failure, so they stay CLOSED.
        dispatcher.failNext();
        awaitTerminal(service.submit(request("e-b", "closed b"), "client-b").id());
        dispatcher.failNext();
        awaitTerminal(service.submit(request("e-c", "closed c"), "client-c").id());

        ContactDeliveryQuarantineStatusResponse status = service.deliveryQuarantineStatus();
        assertThat(status.maxTrackedClients()).isEqualTo(2);
        assertThat(status.trackedCount()).isEqualTo(2);
        assertThat(status.openCount()).isEqualTo(1);
        assertThat(status.entries()).hasSize(2);
        // Only a CLOSED entry was evicted: the live OPEN entry is still tracked.
        assertThat(status.entries()).anySatisfy(entry -> {
            assertThat(entry.quarantineId()).isEqualTo(open.quarantineId());
            assertThat(entry.state()).isEqualTo("OPEN");
            assertThat(entry.consecutiveFailures()).isEqualTo(2);
        });
        assertThat(status.entries()).filteredOn(entry -> "CLOSED".equals(entry.state()))
                .hasSize(1)
                .allSatisfy(entry -> assertThat(entry.consecutiveFailures()).isEqualTo(1));

        // The open entry was never evicted: client-a is still refused.
        assertRefused(() -> service.submit(request("e-a3", "still refused"), "client-a"), open);
    }

    private void assertRefused(org.assertj.core.api.ThrowableAssert.ThrowingCallable admission,
            ContactDeliveryQuarantineEntryResponse entry) {
        assertThatThrownBy(admission)
                .isInstanceOf(ContactDeliveryQuarantinedException.class)
                .satisfies(error -> {
                    ContactDeliveryQuarantinedException refused =
                            (ContactDeliveryQuarantinedException) error;
                    assertThat(refused.quarantineId()).isEqualTo(entry.quarantineId());
                    assertThat(refused.retryAfterSeconds()).isEqualTo(5);
                });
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
        dispatcher = new QuarantineDispatcher();
        service = new ContactSubmissionService(dispatcher, workerCount, queueCapacity, 0L,
                maxAttempts, LEASE_SECONDS, 1000, 0, clock, 1000, 60_000, 1000, 3,
                maxActivePerClient, ContactSubmissionService.DEFAULT_PURGE_TOMBSTONE_CAPACITY, 0,
                ContactSubmissionService.DEFAULT_MAX_CLIENT_DISPATCH_GATES,
                ContactSubmissionService.DEFAULT_MAX_DISPATCHING_PER_CLIENT, maxDeadlineExtensions,
                maxPendingPerClient, threshold, cooldownMs, maxTrackedClients);
    }

    private static AuditJournalService newJournal() {
        return new AuditJournalService(new ObjectMapper(), 5_000, 10_000_000, 60L);
    }

    private void awaitDispatched(String id) {
        awaitCondition(() -> dispatcher.calls().contains(id + "@1"));
    }

    private Object rowOf(String id) {
        return submissionRegistry().get(id);
    }

    @SuppressWarnings("unchecked")
    private java.util.Map<String, Object> submissionRegistry() {
        try {
            Field field = ContactSubmissionService.class.getDeclaredField("submissions");
            field.setAccessible(true);
            return (java.util.Map<String, Object>) field.get(service);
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
    private static final class QuarantineDispatcher implements ContactDispatcher {

        private final Object monitor = new Object();

        private final Queue<Boolean> script = new ConcurrentLinkedQueue<>();

        private final List<String> calls = Collections.synchronizedList(new ArrayList<>());

        private final java.util.Set<String> parkIds = ConcurrentHashMap.newKeySet();

        private final AtomicInteger parkNext = new AtomicInteger();

        private int parked;

        private boolean open;

        private volatile boolean holdAll;

        private volatile boolean ignoreInterrupts;

        private volatile boolean interruptedMeansFailure;

        private volatile boolean failEverything;

        @Override
        public void dispatch(String submissionId, int generation) throws Exception {
            calls.add(submissionId + "@" + generation);
            boolean interruptedSeen = false;
            synchronized (monitor) {
                if (shouldPark(submissionId)) {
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
                                interruptedSeen = true;
                            }
                        }
                    } finally {
                        parked--;
                        monitor.notifyAll();
                    }
                }
            }
            if (failEverything || Boolean.TRUE.equals(script.poll())
                    || (interruptedSeen && interruptedMeansFailure)) {
                throw new IllegalStateException("scripted dispatch failure for " + submissionId);
            }
        }

        private boolean shouldPark(String submissionId) {
            if (holdAll) {
                parkIds.add(submissionId);
                return true;
            }
            if (parkIds.contains(submissionId)) {
                return true;
            }
            while (true) {
                int remaining = parkNext.get();
                if (remaining <= 0) {
                    return false;
                }
                if (parkNext.compareAndSet(remaining, remaining - 1)) {
                    parkIds.add(submissionId);
                    return true;
                }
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

        void parkNext(int count) {
            synchronized (monitor) {
                holdAll = false;
                parkNext.set(count);
            }
        }

        void release(String submissionId) {
            synchronized (monitor) {
                parkIds.remove(submissionId);
                monitor.notifyAll();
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
