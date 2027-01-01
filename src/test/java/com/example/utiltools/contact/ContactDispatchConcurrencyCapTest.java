package com.example.utiltools.contact;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Concurrency tests for the per-client dispatching cap ({@code
 * utiltools.contact.max-dispatching-per-client}) — REQ-01..REQ-05 / DOD-01, DOD-02, DOD-03, DOD-07.
 *
 * <p>Every test drives the blocking {@code contact-fair-dispatcher} directly: a dispatcher stub
 * holds attempts inside {@code dispatch(...)} until the test releases them, so the interleaving of
 * worker hand-offs is deterministic rather than timing-dependent. The seam assertions are the
 * package-private {@code dispatchingInFlightForClient}, {@code dispatchingClientCount} and
 * {@code pollSweepCount} counters plus the live {@code lanes} ring, which is what the cap is
 * defined against.</p>
 */
class ContactDispatchConcurrencyCapTest {

    private static final int EXECUTION_LEASE_SECONDS = 30;

    private final MutableClock clock = new MutableClock();
    private final List<CapDispatcher> dispatchers = new ArrayList<>();
    private final List<ContactSubmissionService> services = new ArrayList<>();

    @AfterEach
    void tearDown() {
        for (CapDispatcher started : dispatchers) {
            started.release();
        }
        for (ContactSubmissionService started : services) {
            started.shutdown();
        }
    }

    /**
     * DOD-01 / REQ-02 / REQ-03: with {@code workerCount=2} and {@code max-dispatching-per-client=1}
     * client A's second submission stays queued in A's lane while client B's submission takes the
     * second worker; releasing A's first submission lets A's second dispatch, and no dispatching
     * slot is leaked on any path.
     */
    @Test
    @DisplayName("DOD-01: a client at the dispatching cap keeps its next submission queued while another client dispatches")
    void perClientCapKeepsSecondSubmissionOfCappedClientQueued() {
        CapDispatcher held = newDispatcher();
        ContactSubmissionService local = startService(held, 2, 3, 4, 0, 0L, 1);
        held.holdAll = true;

        ContactSubmissionResponse a1 = local.submit(request("k-a1", "first from A"), "client-a");
        ContactSubmissionResponse a2 = local.submit(request("k-a2", "second from A"), "client-a");
        ContactSubmissionResponse b1 = local.submit(request("k-b1", "first from B"), "client-b");

        awaitCondition(() -> held.dispatchOrder().contains(a1.id() + "@1"));
        awaitCondition(() -> held.dispatchOrder().contains(b1.id() + "@1"));

        // REQ-03: A holds its single allowed worker slot, so A's second submission never reaches a
        // worker while client-b's submission does - the uncapped lane is served in the same round.
        // (Two pool threads record their hand-offs concurrently, so the order of the two is not
        // asserted; the membership and the state below are what prove the cap.)
        assertThat(held.dispatchOrder()).containsExactlyInAnyOrder(a1.id() + "@1", b1.id() + "@1");
        assertThat(held.dispatchOrder()).doesNotContain(a2.id() + "@1");
        assertThat(waitingLaneEntries(local, "client-a")).containsExactly(a2.id() + "@1");
        // REQ-05: only the hand-off counts - the waiting lane entry holds no dispatching slot.
        assertThat(local.dispatchingInFlightForClient("client-a")).isEqualTo(1);
        assertThat(local.dispatchingInFlightForClient("client-b")).isEqualTo(1);
        assertThat(local.dispatchingClientCount()).isEqualTo(2);

        // A's second submission is "queued" in the sense this service gives the word for a
        // lane-waiting attempt: the row is admitted (DISPATCHING) but its execution fence was never
        // set, so no worker is inside dispatch(...) for it and its lane entry is still pending.
        assertThat(local.get(a2.id()).status()).isEqualTo(ContactStatus.DISPATCHING);
        assertThat(dispatchStartedOf(local, a2.id())).isFalse();
        assertThat(dispatchStartedOf(local, a1.id())).isTrue();

        // Releasing A's first submission returns its slot; the capped lane's pending entry is then
        // served, and the fairness ring keeps client-b's turn intact (B has nothing left to send).
        held.release();
        assertThat(pollUntil(local, a1.id(), ContactStatus.DELIVERED).status())
                .isEqualTo(ContactStatus.DELIVERED);
        awaitCondition(() -> held.dispatchOrder().contains(a2.id() + "@1"));
        assertThat(pollUntil(local, a2.id(), ContactStatus.DELIVERED).status())
                .isEqualTo(ContactStatus.DELIVERED);
        assertThat(pollUntil(local, b1.id(), ContactStatus.DELIVERED).status())
                .isEqualTo(ContactStatus.DELIVERED);
        assertThat(held.dispatchOrder())
                .containsExactlyInAnyOrder(a1.id() + "@1", b1.id() + "@1", a2.id() + "@1");

        // REQ-05: every released hand-off returned exactly one slot, so the map is empty again.
        awaitCondition(() -> local.dispatchingInFlightForClient("client-a") == 0
                && local.dispatchingInFlightForClient("client-b") == 0);
        assertThat(local.dispatchingClientCount()).isZero();
        assertThat(lanes(local)).isEmpty();
    }

    /**
     * DOD-02 / REQ-05: every path that ends an in-flight attempt returns exactly one dispatching
     * slot, and a duplicate or stale completion changes nothing. Each path runs against a fresh
     * service so the interleaving stays deterministic; every path ends with the per-client count
     * back at {@code 0}, another client's queued submission dispatched, and the bounded
     * {@code dispatchingByClient} map empty.
     */
    @Test
    @DisplayName("DOD-02: rejection, deadline reap, worker failure, cancellation, eviction and purge each return one slot")
    void failurePathsReturnExactlyOneSlotPerClient() {
        executorRejectionReturnsSlotAndReEnqueues();
        deadlineReapReturnsSlot();
        workerFailureReturnsSlot();
        cancellationReturnsNoLeakedSlot();
        evictionAndPurgeLeaveNoResidualSlot();
    }

    /** DOD-02 / REQ-05: a rejected hand-off gives its worker slot and its client slot back, then re-queues. */
    private void executorRejectionReturnsSlotAndReEnqueues() {
        CapDispatcher plain = newDispatcher();
        ContactSubmissionService local = startService(plain, 1, 3, 4, 0, 0L, 1);
        AtomicInteger rejections = new AtomicInteger();
        installRejectOnceExecutor(local, rejections);

        ContactSubmissionResponse a1 = local.submit(request("k-r-a1", "rejected hand-off"), "client-a");
        assertThat(pollUntil(local, a1.id(), ContactStatus.DELIVERED).status())
                .isEqualTo(ContactStatus.DELIVERED);

        // The single refused hand-off re-queued the same generation: one dispatch, no lost slot.
        // With workerCount=1 a leaked worker slot would have parked the dispatcher forever, so the
        // delivery above is the leak detector.
        assertThat(rejections.get()).isEqualTo(1);
        assertThat(plain.dispatchOrder()).containsExactly(a1.id() + "@1");
        awaitCondition(() -> local.dispatchingInFlightForClient("client-a") == 0);
        assertThat(local.dispatchingClientCount()).isZero();

        // Another client's queued submission dispatches afterwards on the same worker slot.
        ContactSubmissionResponse b1 = local.submit(request("k-r-b1", "after rejection"), "client-b");
        assertThat(pollUntil(local, b1.id(), ContactStatus.DELIVERED).status())
                .isEqualTo(ContactStatus.DELIVERED);
        assertThat(plain.dispatchOrder()).containsExactly(a1.id() + "@1", b1.id() + "@1");
    }

    /** DOD-02 / REQ-05: a deadline-reaped attempt releases its slot when its worker returns. */
    private void deadlineReapReturnsSlot() {
        CapDispatcher held = newDispatcher();
        ContactSubmissionService local = startService(held, 1, 3, 4, 0, 0L, 1);
        held.holdAll = true;

        // Only client-a's attempt carries a total-life bound, so the reap targets it alone.
        ContactSubmissionResponse a1 = local.submit(
                new ContactSubmissionRequest("Ada", "ada@example.com", "deadline reaped", "k-d-a1", 1),
                "client-a");
        awaitCondition(() -> held.dispatchOrder().contains(a1.id() + "@1"));
        ContactSubmissionResponse b1 = local.submit(request("k-d-b1", "queued behind"), "client-b");
        assertThat(local.dispatchingInFlightForClient("client-a")).isEqualTo(1);

        clock.advance(2);
        assertThat(local.reapExpiredDeadlines()).isEqualTo(1);
        assertThat(local.get(a1.id()).status()).isEqualTo(ContactStatus.FAILED);
        assertThat(local.get(a1.id()).currentAttempt().error())
                .isEqualTo(ContactSubmissionService.CONTACT_DEADLINE_EXCEEDED);

        // The reaper interrupted the parked worker; its return releases the one slot it held, so
        // client-a is back at 0 and client-b's queued submission takes the freed worker.
        awaitCondition(() -> local.dispatchingInFlightForClient("client-a") == 0);
        awaitCondition(() -> held.dispatchOrder().contains(b1.id() + "@1"));
        held.release();
        assertThat(pollUntil(local, b1.id(), ContactStatus.DELIVERED).status())
                .isEqualTo(ContactStatus.DELIVERED);
        awaitCondition(() -> local.dispatchingClientCount() == 0);
        assertThat(held.dispatchOrder()).containsExactly(a1.id() + "@1", b1.id() + "@1");

        // A fresh submission from the reaped client dispatches: the client's slot really returned.
        ContactSubmissionResponse a2 = local.submit(request("k-d-a2", "after reap"), "client-a");
        assertThat(pollUntil(local, a2.id(), ContactStatus.DELIVERED).status())
                .isEqualTo(ContactStatus.DELIVERED);
        awaitCondition(() -> local.dispatchingInFlightForClient("client-a") == 0);
    }

    /** DOD-02 / REQ-05: a worker failure releases its slot and unblocks the next client. */
    private void workerFailureReturnsSlot() {
        CapDispatcher held = newDispatcher();
        ContactSubmissionService local = startService(held, 1, 3, 4, 0, 0L, 1);
        held.holdAll = true;

        ContactSubmissionResponse a1 = local.submit(request("k-f-a1", "worker failure"), "client-a");
        awaitCondition(() -> held.dispatchOrder().contains(a1.id() + "@1"));
        ContactSubmissionResponse b1 = local.submit(request("k-f-b1", "queued behind"), "client-b");

        held.failSubmissions.add(a1.id());
        held.release();

        assertThat(pollUntil(local, a1.id(), ContactStatus.FAILED).status())
                .isEqualTo(ContactStatus.FAILED);
        assertThat(local.get(a1.id()).currentAttempt().error())
                .isEqualTo(ContactSubmissionService.CONTACT_DISPATCH_FAILED);
        awaitCondition(() -> local.dispatchingInFlightForClient("client-a") == 0);
        assertThat(pollUntil(local, b1.id(), ContactStatus.DELIVERED).status())
                .isEqualTo(ContactStatus.DELIVERED);
        awaitCondition(() -> local.dispatchingClientCount() == 0);

        ContactSubmissionResponse a2 = local.submit(request("k-f-a2", "after failure"), "client-a");
        assertThat(pollUntil(local, a2.id(), ContactStatus.DELIVERED).status())
                .isEqualTo(ContactStatus.DELIVERED);
        awaitCondition(() -> local.dispatchingInFlightForClient("client-a") == 0);
        assertThat(local.dispatchingClientCount()).isZero();
    }

    /** DOD-02 / REQ-05: cancelling a waiting lane entry withdraws it and consumes no slot. */
    private void cancellationReturnsNoLeakedSlot() {
        CapDispatcher held = newDispatcher();
        ContactSubmissionService local = startService(held, 1, 3, 4, 0, 0L, 1);
        held.holdAll = true;

        ContactSubmissionResponse a1 = local.submit(request("k-c-a1", "in flight"), "client-a");
        awaitCondition(() -> held.dispatchOrder().contains(a1.id() + "@1"));
        ContactSubmissionResponse a2 = local.submit(request("k-c-a2", "capped, cancelled"), "client-a");
        ContactSubmissionResponse b1 = local.submit(request("k-c-b1", "queued behind"), "client-b");
        assertThat(waitingLaneEntries(local, "client-a")).containsExactly(a2.id() + "@1");

        // The waiting entry never counted toward the cap, so cancelling it must not move the count.
        assertThat(local.cancel(a2.id()).status()).isEqualTo(ContactStatus.CANCELLED);
        assertThat(local.dispatchingInFlightForClient("client-a")).isEqualTo(1);
        assertThat(waitingLaneEntries(local, "client-a")).isEmpty();

        held.release();
        assertThat(pollUntil(local, a1.id(), ContactStatus.DELIVERED).status())
                .isEqualTo(ContactStatus.DELIVERED);
        assertThat(pollUntil(local, b1.id(), ContactStatus.DELIVERED).status())
                .isEqualTo(ContactStatus.DELIVERED);
        // The cancelled generation was withdrawn from its lane, so it is never dispatched late.
        assertThat(held.dispatchOrder()).containsExactly(a1.id() + "@1", b1.id() + "@1");
        awaitCondition(() -> local.dispatchingInFlightForClient("client-a") == 0
                && local.dispatchingInFlightForClient("client-b") == 0);
        assertThat(local.dispatchingClientCount()).isZero();
    }

    /** DOD-02 / REQ-05: retention eviction and purge leave the dispatching map empty. */
    private void evictionAndPurgeLeaveNoResidualSlot() {
        CapDispatcher plain = newDispatcher();
        ContactSubmissionService local = startService(plain, 2, 3, 4, 0, 1L, 1);

        ContactSubmissionResponse a1 = local.submit(request("k-e-a1", "evicted"), "client-a");
        assertThat(pollUntil(local, a1.id(), ContactStatus.DELIVERED).status())
                .isEqualTo(ContactStatus.DELIVERED);
        clock.advance(2);
        assertThat(local.evictExpiredSubmissions(clock.instant())).isEqualTo(1);
        assertThat(local.dispatchingInFlightForClient("client-a")).isZero();
        assertThat(local.dispatchingClientCount()).isZero();

        // Another client's queued submission dispatches, and the evicted client can submit again.
        ContactSubmissionResponse b1 = local.submit(request("k-e-b1", "after eviction"), "client-b");
        assertThat(pollUntil(local, b1.id(), ContactStatus.DELIVERED).status())
                .isEqualTo(ContactStatus.DELIVERED);
        ContactSubmissionResponse a2 = local.submit(request("k-e-a2", "client A again"), "client-a");
        assertThat(pollUntil(local, a2.id(), ContactStatus.DELIVERED).status())
                .isEqualTo(ContactStatus.DELIVERED);
        awaitCondition(() -> local.dispatchingClientCount() == 0);

        // Purge path: maxAttempts=1, so the single failed attempt dead-letters and the row is
        // reclaimable; the purge then drops the row and its generation's lane entry.
        CapDispatcher failing = newDispatcher();
        failing.failSubmissions.add("all");
        ContactSubmissionService quarantining = startService(failing, 1, 1, 4, 0, 0L, 1);
        ContactSubmissionResponse q1 = quarantining.submit(request("k-e-q1", "quarantined"), "client-a");
        assertThat(pollUntil(quarantining, q1.id(), ContactStatus.DEAD_LETTERED).status())
                .isEqualTo(ContactStatus.DEAD_LETTERED);
        awaitCondition(() -> quarantining.dispatchingInFlightForClient("client-a") == 0);
        ContactPurgeRecord tombstone = quarantining.purge(q1.id(), 1);
        assertThat(tombstone.submissionId()).isEqualTo(q1.id());
        assertThat(quarantining.dispatchingInFlightForClient("client-a")).isZero();
        assertThat(quarantining.dispatchingClientCount()).isZero();
        assertThat(quarantining.purgeLog(10).purges()).hasSize(1);

        // The purged client's slots are free: it can submit again and another client dispatches.
        failing.failSubmissions.clear();
        ContactSubmissionResponse q2 = quarantining.submit(request("k-e-q2", "after purge"), "client-a");
        assertThat(pollUntil(quarantining, q2.id(), ContactStatus.DELIVERED).status())
                .isEqualTo(ContactStatus.DELIVERED);
        ContactSubmissionResponse q3 = quarantining.submit(request("k-e-q3", "other client"), "client-b");
        assertThat(pollUntil(quarantining, q3.id(), ContactStatus.DELIVERED).status())
                .isEqualTo(ContactStatus.DELIVERED);
        awaitCondition(() -> quarantining.dispatchingClientCount() == 0);
        assertThat(quarantining.dispatchingClientCount()).isZero();
    }

    /**
     * DOD-02 / REQ-05: a duplicate (stale) completion is a no-op — the ticket's one-shot release
     * makes it impossible to decrement another generation's or another client's count, and the
     * client stays capped so the duplicate never buys it a second in-flight worker.
     */
    @Test
    @DisplayName("DOD-02: a duplicate or stale completion leaves the per-client count unchanged")
    void duplicateOrStaleCompletionLeavesCountUnchanged() {
        CapDispatcher held = newDispatcher();
        ContactSubmissionService local = startService(held, 2, 3, 4, 0, 0L, 1);
        held.holdAll = true;

        ContactSubmissionResponse a1 = local.submit(request("k-dup-a1", "in flight"), "client-a");
        ContactSubmissionResponse a2 = local.submit(request("k-dup-a2", "capped"), "client-a");
        ContactSubmissionResponse a3 = local.submit(request("k-dup-a3", "capped behind a2"), "client-a");
        ContactSubmissionResponse b1 = local.submit(request("k-dup-b1", "in flight"), "client-b");
        awaitCondition(() -> held.dispatchOrder().contains(a1.id() + "@1")
                && held.dispatchOrder().contains(b1.id() + "@1"));
        assertThat(waitingLaneEntries(local, "client-a")).containsExactly(a2.id() + "@1", a3.id() + "@1");
        assertThat(local.dispatchingInFlightForClient("client-a")).isEqualTo(1);
        assertThat(local.dispatchingInFlightForClient("client-b")).isEqualTo(1);

        // Reserve one ticket for client-a exactly the way the dispatcher does (the same
        // registryLock-guarded method, against the genuinely waiting lane entry) and then release it
        // twice: the second release is the duplicate / stale completion.
        Object entry = firstWaitingEntry(local, "client-a");
        Object slot = reserveSlot(local, entry, "client-a");
        assertThat(local.dispatchingInFlightForClient("client-a")).isEqualTo(2);
        releaseSlot(local, slot);
        assertThat(local.dispatchingInFlightForClient("client-a")).isEqualTo(1);
        releaseSlot(local, slot);
        assertThat(local.dispatchingInFlightForClient("client-a")).isEqualTo(1);
        assertThat(local.dispatchingInFlightForClient("client-b")).isEqualTo(1);
        assertThat(local.dispatchingClientCount()).isEqualTo(2);

        // The duplicate bought client-a no extra worker slot: it is still capped, its entries are
        // still queued and nothing new was dispatched. (Their two pool threads record the hand-offs
        // concurrently, so only the membership of the pair is asserted - not the order.)
        assertThat(held.dispatchOrder())
                .containsExactlyInAnyOrder(a1.id() + "@1", b1.id() + "@1");
        assertThat(waitingLaneEntries(local, "client-a")).containsExactly(a2.id() + "@1", a3.id() + "@1");

        // Drain: a2 then a3 (each on its own released slot), and the map empties completely.
        held.release();
        assertThat(pollUntil(local, a2.id(), ContactStatus.DELIVERED).status())
                .isEqualTo(ContactStatus.DELIVERED);
        assertThat(pollUntil(local, a3.id(), ContactStatus.DELIVERED).status())
                .isEqualTo(ContactStatus.DELIVERED);
        assertThat(pollUntil(local, a1.id(), ContactStatus.DELIVERED).status())
                .isEqualTo(ContactStatus.DELIVERED);
        assertThat(pollUntil(local, b1.id(), ContactStatus.DELIVERED).status())
                .isEqualTo(ContactStatus.DELIVERED);
        assertThat(held.dispatchOrder()).containsExactlyInAnyOrder(a1.id() + "@1", b1.id() + "@1",
                a2.id() + "@1", a3.id() + "@1");
        awaitCondition(() -> local.dispatchingInFlightForClient("client-a") == 0
                && local.dispatchingInFlightForClient("client-b") == 0);
        assertThat(local.dispatchingClientCount()).isZero();
    }

    /**
     * DOD-03 / REQ-03: with every non-empty lane at the cap the dispatcher parks (proved by the
     * frozen {@code pollNextLocked} sweep counter and the dispatcher thread's WAITING state, not by
     * sleeping) and resumes on the next slot release, then again on new work.
     */
    @Test
    @DisplayName("DOD-03: the dispatcher parks when every non-empty lane is capped and resumes on a slot release")
    void dispatcherParksWhenAllLanesCappedAndResumesOnRelease() {
        CapDispatcher held = newDispatcher();
        ContactSubmissionService local = startService(held, 2, 3, 4, 0, 0L, 1);
        held.holdAll = true;

        ContactSubmissionResponse a1 = local.submit(request("k-p-a1", "in flight"), "client-a");
        awaitCondition(() -> held.dispatchOrder().contains(a1.id() + "@1"));
        // Second submission from the capped client: the only non-empty lane is client-a and it is
        // at the cap, while a second worker slot is still free - so the loop must park, not spin.
        ContactSubmissionResponse a2 = local.submit(request("k-p-a2", "capped"), "client-a");
        assertThat(waitingLaneEntries(local, "client-a")).containsExactly(a2.id() + "@1");

        awaitCondition(() -> dispatcherThread(local).getState() == Thread.State.WAITING);
        long sweepsWhileParked = local.pollSweepCount();
        // Bounded observation window: a spinning dispatcher would sweep many times in 250 ms.
        sleepBounded(250);
        assertThat(local.pollSweepCount()).isEqualTo(sweepsWhileParked);
        assertThat(dispatcherThread(local).getState()).isEqualTo(Thread.State.WAITING);
        assertThat(local.dispatchingInFlightForClient("client-a")).isEqualTo(1);

        // Releasing the worker slot wakes the parked dispatcher, which serves the capped lane.
        held.release();
        assertThat(pollUntil(local, a2.id(), ContactStatus.DELIVERED).status())
                .isEqualTo(ContactStatus.DELIVERED);
        assertThat(held.dispatchOrder()).containsExactly(a1.id() + "@1", a2.id() + "@1");
        assertThat(local.pollSweepCount()).isGreaterThan(sweepsWhileParked);

        // New work wakes it too: re-arm the hold, park again on client-a (a3 in flight, a4 capped)
        // and let a brand new client's submission arrive.
        held.rearm();
        ContactSubmissionResponse a3 = local.submit(request("k-p-a3", "third from A"), "client-a");
        awaitCondition(() -> held.dispatchOrder().contains(a3.id() + "@1"));
        ContactSubmissionResponse a4 = local.submit(request("k-p-a4", "capped behind a3"), "client-a");
        awaitCondition(() -> dispatcherThread(local).getState() == Thread.State.WAITING);
        long sweepsWhileParkedAgain = local.pollSweepCount();
        sleepBounded(200);
        assertThat(local.pollSweepCount()).isEqualTo(sweepsWhileParkedAgain);
        assertThat(local.dispatchingInFlightForClient("client-a")).isEqualTo(1);

        // New work is the wake source: a fresh client's submission dispatches while a3 is still
        // parked, so the parked dispatcher is proven to be woken by the enqueue itself.
        held.holdAll = false;
        ContactSubmissionResponse c1 = local.submit(request("k-p-c1", "new client"), "client-c");
        assertThat(pollUntil(local, c1.id(), ContactStatus.DELIVERED).status())
                .isEqualTo(ContactStatus.DELIVERED);
        assertThat(held.dispatchOrder()).contains(a3.id() + "@1", c1.id() + "@1");
        assertThat(waitingLaneEntries(local, "client-a")).containsExactly(a4.id() + "@1");
        assertThat(local.dispatchingInFlightForClient("client-c")).isZero();

        // Releasing a3 drains the capped lane: a4 is served on the freed slot.
        held.release();
        assertThat(pollUntil(local, a4.id(), ContactStatus.DELIVERED).status())
                .isEqualTo(ContactStatus.DELIVERED);
        awaitCondition(() -> local.dispatchingInFlightForClient("client-a") == 0
                && local.dispatchingInFlightForClient("client-c") == 0);
        assertThat(local.dispatchingClientCount()).isZero();
    }

    /**
     * DOD-03 / REQ-03 / REQ-04 (mixed state): while one client's lane sits at the cap, an uncapped
     * client with several queued submissions keeps taking the free workers instead of being
     * throttled behind the capped lane — the dispatcher must not park while an eligible uncapped
     * entry exists — and the capped lane's queued entries stay queued until their client's slots
     * return.
     */
    @Test
    @DisplayName("DOD-03: an uncapped client keeps dispatching on free workers while another lane is capped")
    void uncappedClientKeepsDispatchingWhileAnotherLaneIsCapped() {
        CapDispatcher held = newDispatcher();
        ContactSubmissionService local = startService(held, 4, 3, 4, 0, 0L, 2);
        held.holdAll = true;

        ContactSubmissionResponse a1 = local.submit(request("k-m-a1", "A in flight"), "client-a");
        ContactSubmissionResponse a2 = local.submit(request("k-m-a2", "A in flight too"), "client-a");
        awaitCondition(() -> held.dispatchOrder().contains(a1.id() + "@1")
                && held.dispatchOrder().contains(a2.id() + "@1"));
        // client-a is now at the cap of two with a pending entry; client-b queues three behind it.
        ContactSubmissionResponse a3 = local.submit(request("k-m-a3", "A capped"), "client-a");
        ContactSubmissionResponse b1 = local.submit(request("k-m-b1", "B first"), "client-b");
        ContactSubmissionResponse b2 = local.submit(request("k-m-b2", "B second"), "client-b");
        ContactSubmissionResponse b3 = local.submit(request("k-m-b3", "B third"), "client-b");

        // Two worker slots are still free and client-b is uncapped, so BOTH of client-b's eligible
        // submissions must be handed off: the capped lane can neither consume client-b's turns nor
        // park the dispatcher with idle workers (REQ-03 / REQ-04). Each hand-off is recorded by its
        // own pool thread, so the whole four-element set is awaited before its membership is
        // asserted - waiting on b2 alone could observe the set a few microseconds before b1's
        // worker thread records its hand-off.
        awaitCondition(() -> {
            List<String> order = held.dispatchOrder();
            return order.contains(a1.id() + "@1") && order.contains(a2.id() + "@1")
                    && order.contains(b1.id() + "@1") && order.contains(b2.id() + "@1");
        });
        assertThat(held.dispatchOrder()).containsExactlyInAnyOrder(a1.id() + "@1", b1.id() + "@1",
                a2.id() + "@1", b2.id() + "@1");
        // The cap is per client: client-a's third submission and client-b's third submission are
        // both capped out and stay in their lanes, uncounted.
        assertThat(held.dispatchOrder()).doesNotContain(a3.id() + "@1", b3.id() + "@1");
        assertThat(waitingLaneEntries(local, "client-a")).containsExactly(a3.id() + "@1");
        assertThat(waitingLaneEntries(local, "client-b")).containsExactly(b3.id() + "@1");
        assertThat(local.dispatchingInFlightForClient("client-a")).isEqualTo(2);
        assertThat(local.dispatchingInFlightForClient("client-b")).isEqualTo(2);
        assertThat(local.dispatchingClientCount()).isEqualTo(2);
        assertThat(dispatchStartedOf(local, a3.id())).isFalse();
        assertThat(dispatchStartedOf(local, b3.id())).isFalse();

        // All four worker slots are busy, so the dispatcher is now parked on the worker budget
        // rather than on the cap: releasing the held attempts drains every queued entry.
        held.release();
        for (ContactSubmissionResponse drained : List.of(a1, a2, a3, b1, b2, b3)) {
            assertThat(pollUntil(local, drained.id(), ContactStatus.DELIVERED).status())
                    .isEqualTo(ContactStatus.DELIVERED);
        }
        assertThat(held.dispatchOrder()).containsExactlyInAnyOrder(a1.id() + "@1", b1.id() + "@1",
                a2.id() + "@1", b2.id() + "@1", a3.id() + "@1", b3.id() + "@1");
        awaitCondition(() -> local.dispatchingInFlightForClient("client-a") == 0
                && local.dispatchingInFlightForClient("client-b") == 0);
        assertThat(local.dispatchingClientCount()).isZero();
        assertThat(lanes(local)).isEmpty();
    }

    /**
     * DOD-07 / REQ-04: a skipped capped lane keeps its entries, its lane and its ring slot, is
     * never marked served, and an uncapped client queued behind it still dispatches in the same
     * round; the capped client cannot take a second turn inside that round either.
     */
    @Test
    @DisplayName("DOD-07: a capped lane keeps its turn and entries while an uncapped client dispatches in the same round")
    void cappedLaneKeepsItsTurnAndUncappedClientStillDispatches() {
        CapDispatcher held = newDispatcher();
        ContactSubmissionService local = startService(held, 2, 3, 4, 0, 0L, 1);
        held.holdAll = true;

        ContactSubmissionResponse a1 = local.submit(request("k-q-a1", "A first"), "client-a");
        awaitCondition(() -> held.dispatchOrder().contains(a1.id() + "@1"));
        ContactSubmissionResponse a2 = local.submit(request("k-q-a2", "A second"), "client-a");
        // client-a is now capped with a pending entry; client-b queues behind it in the ring.
        ContactSubmissionResponse b1 = local.submit(request("k-q-b1", "B first"), "client-b");

        awaitCondition(() -> held.dispatchOrder().contains(b1.id() + "@1"));
        // Same round, same sweep: the capped client-a lane was rotated to the tail, so client-b was
        // served without client-a consuming its turn - and client-a was not marked served.
        assertThat(held.dispatchOrder()).containsExactlyInAnyOrder(a1.id() + "@1", b1.id() + "@1");
        assertThat(waitingLaneEntries(local, "client-a")).containsExactly(a2.id() + "@1");
        // The capped lane kept its ring slot (client-b's lane emptied, so only client-a is ringed)
        // and was never marked served, so its turn is intact for the next round.
        assertThat(laneRing(local)).containsExactly("client-a");
        assertThat(servedThisRound(local)).doesNotContain("client-a");

        ContactSubmissionResponse b2 = local.submit(request("k-q-b2", "B second"), "client-b");
        ContactSubmissionResponse a3 = local.submit(request("k-q-a3", "A third"), "client-a");
        assertThat(held.dispatchOrder()).containsExactlyInAnyOrder(a1.id() + "@1", b1.id() + "@1");
        assertThat(waitingLaneEntries(local, "client-a"))
                .containsExactly(a2.id() + "@1", a3.id() + "@1");
        assertThat(waitingLaneEntries(local, "client-b")).containsExactly(b2.id() + "@1");

        // Releasing both workers frees two slots: client-a's capped lane is served one entry (a2)
        // and client-b's next entry (b2) is served in the same round - client-a gets no second
        // turn, so a3 stays queued behind b2.
        held.holdSubmissions.add(a2.id()); // keep a2 in flight so the round stays observable
        held.holdAll = false;
        held.release();
        assertThat(pollUntil(local, a1.id(), ContactStatus.DELIVERED).status())
                .isEqualTo(ContactStatus.DELIVERED);
        assertThat(pollUntil(local, b1.id(), ContactStatus.DELIVERED).status())
                .isEqualTo(ContactStatus.DELIVERED);
        awaitCondition(() -> held.dispatchOrder().contains(a2.id() + "@1"));
        // client-a is capped again by a2, so a3 gets no second turn in the same round and stays
        // queued; the uncapped client-b lane is served on the free worker instead of being parked
        // behind the capped lane (REQ-03).
        assertThat(local.dispatchingInFlightForClient("client-a")).isEqualTo(1);
        assertThat(held.dispatchOrder()).doesNotContain(a3.id() + "@1");
        assertThat(pollUntil(local, b2.id(), ContactStatus.DELIVERED).status())
                .isEqualTo(ContactStatus.DELIVERED);
        assertThat(waitingLaneEntries(local, "client-a")).containsExactly(a3.id() + "@1");
        assertThat(waitingLaneEntries(local, "client-b")).isEmpty();

        held.releaseSubmission(a2.id());
        assertThat(pollUntil(local, a2.id(), ContactStatus.DELIVERED).status())
                .isEqualTo(ContactStatus.DELIVERED);
        assertThat(pollUntil(local, a3.id(), ContactStatus.DELIVERED).status())
                .isEqualTo(ContactStatus.DELIVERED);
        assertThat(held.dispatchOrder()).containsExactlyInAnyOrder(a1.id() + "@1", b1.id() + "@1",
                a2.id() + "@1", b2.id() + "@1", a3.id() + "@1");

        awaitCondition(() -> local.dispatchingInFlightForClient("client-a") == 0
                && local.dispatchingInFlightForClient("client-b") == 0);
        assertThat(local.dispatchingClientCount()).isZero();
        assertThat(lanes(local)).isEmpty();
    }

    // ---------------------------------------------------------------------
    //  Service / dispatcher plumbing
    // ---------------------------------------------------------------------

    /**
     * Full-args construction: {@code cleanupIntervalMs=0} makes the scheduled sweeps inert (the
     * test-only kill switch), so reaping and eviction run only when a test calls them, and
     * {@code retentionSeconds=0} disables retention so rows stay visible to the assertions.
     */
    private ContactSubmissionService startService(ContactDispatcher target, int workerCount,
            int maxAttempts, int maxActive, int defaultDeadlineSeconds, long retentionSeconds,
            int maxDispatchingPerClient) {
        ContactSubmissionService started = new ContactSubmissionService(target, workerCount, 8,
                retentionSeconds, maxAttempts, EXECUTION_LEASE_SECONDS, 1000, 0, clock, 1000,
                60_000, 1000, 3, maxActive, 100, defaultDeadlineSeconds, 20,
                maxDispatchingPerClient);
        services.add(started);
        return started;
    }

    private CapDispatcher newDispatcher() {
        CapDispatcher created = new CapDispatcher();
        dispatchers.add(created);
        return created;
    }

    /**
     * Swaps the service's bounded pool for one that refuses the first {@code execute(...)} call
     * with {@link RejectedExecutionException} (DOD-02 executor-rejection path). Installed before
     * any submission, so no hand-off can race the swap; {@code service.shutdown()} shuts down
     * whichever pool is in the field.
     */
    private static void installRejectOnceExecutor(ContactSubmissionService target,
            AtomicInteger rejections) {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(8), runnable -> {
                    Thread thread = new Thread(runnable, "contact-dispatch-reject-once");
                    thread.setDaemon(true);
                    return thread;
                }, new ThreadPoolExecutor.AbortPolicy()) {
            @Override
            public void execute(Runnable command) {
                if (rejections.compareAndSet(0, 1)) {
                    throw new RejectedExecutionException("pool refused the hand-off");
                }
                super.execute(command);
            }
        };
        try {
            Field executor = ContactSubmissionService.class.getDeclaredField("executor");
            executor.setAccessible(true);
            executor.set(target, pool);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static ContactSubmissionRequest request(String key, String message) {
        return new ContactSubmissionRequest("Ada", "ada@example.com", message, key);
    }

    private static ContactSubmissionResponse pollUntil(ContactSubmissionService target, String id,
            ContactStatus status) {
        long deadline = System.currentTimeMillis() + 5_000;
        ContactSubmissionResponse snapshot;
        while (true) {
            snapshot = target.get(id);
            if (snapshot.status() == status) {
                return snapshot;
            }
            if (System.currentTimeMillis() >= deadline) {
                throw new AssertionError("submission " + id + " never reached " + status
                        + " (last " + snapshot.status() + ")");
            }
            sleepBounded(20);
        }
    }

    private static void awaitCondition(java.util.function.Supplier<Boolean> condition) {
        long deadline = System.currentTimeMillis() + 5_000;
        while (!condition.get()) {
            if (System.currentTimeMillis() >= deadline) {
                throw new AssertionError("condition never matched");
            }
            sleepBounded(20);
        }
    }

    private static void sleepBounded(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    /** Pending lane entries of one client, as {@code submissionId@generation}. */
    private static List<String> waitingLaneEntries(ContactSubmissionService target, String clientKey) {
        Object lock = readField(target, "registryLock");
        Map<String, Deque<Object>> live = readField(target, "lanes");
        List<String> entries = new ArrayList<>();
        synchronized (lock) {
            Deque<Object> lane = live.get(clientKey);
            if (lane == null) {
                return entries;
            }
            for (Object entry : lane) {
                entries.add(entryOf(entry));
            }
        }
        return entries;
    }

    /** The first waiting entry of one client's lane, or {@code null}. */
    private static Object firstWaitingEntry(ContactSubmissionService target, String clientKey) {
        Object lock = readField(target, "registryLock");
        Map<String, Deque<Object>> live = readField(target, "lanes");
        synchronized (lock) {
            Deque<Object> lane = live.get(clientKey);
            return lane == null ? null : lane.peekFirst();
        }
    }

    private static List<String> laneRing(ContactSubmissionService target) {
        Object lock = readField(target, "registryLock");
        Deque<String> ring = readField(target, "laneOrder");
        synchronized (lock) {
            return new ArrayList<>(ring);
        }
    }

    /** Snapshot of the round marks, taken under the registry lock like every other seam read. */
    private static Set<String> servedThisRound(ContactSubmissionService target) {
        Object lock = readField(target, "registryLock");
        Set<String> served = readField(target, "servedThisRound");
        synchronized (lock) {
            return Set.copyOf(served);
        }
    }

    private static Map<String, Deque<Object>> lanes(ContactSubmissionService target) {
        Object lock = readField(target, "registryLock");
        Map<String, Deque<Object>> live = readField(target, "lanes");
        synchronized (lock) {
            return Map.copyOf(live);
        }
    }

    private static String entryOf(Object laneEntry) {
        String submissionId = readField(laneEntry, "submissionId");
        int generation = (Integer) readField(laneEntry, "generation");
        return submissionId + "@" + generation;
    }

    /** The service's own {@code reserveSlotLocked}, invoked against a real lane entry. */
    private static Object reserveSlot(ContactSubmissionService target, Object laneEntry,
            String clientKey) {
        Object lock = readField(target, "registryLock");
        try {
            Method reserve = ContactSubmissionService.class.getDeclaredMethod("reserveSlotLocked",
                    laneEntry.getClass(), String.class);
            reserve.setAccessible(true);
            synchronized (lock) {
                return reserve.invoke(target, laneEntry, clientKey);
            }
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    /** The service's own {@code releaseSlotLocked}; a repeat call is the duplicate completion. */
    private static void releaseSlot(ContactSubmissionService target, Object slot) {
        Object lock = readField(target, "registryLock");
        try {
            Method release = ContactSubmissionService.class.getDeclaredMethod("releaseSlotLocked",
                    slot.getClass());
            release.setAccessible(true);
            synchronized (lock) {
                release.invoke(target, slot);
            }
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    /** The execution fence of one row: {@code true} only once a worker entered {@code dispatch}. */
    private static boolean dispatchStartedOf(ContactSubmissionService target, String id) {
        Object lock = readField(target, "registryLock");
        Map<String, Object> rows = readField(target, "submissions");
        synchronized (lock) {
            return Boolean.TRUE.equals(readField(rows.get(id), "dispatchStarted"));
        }
    }

    /** The daemon dispatcher thread this service owns. */
    private static Thread dispatcherThread(ContactSubmissionService target) {
        Thread thread = readField(target, "fairDispatcher");
        assertThat(thread).isNotNull();
        return thread;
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

    /**
     * Dispatcher stub: records every hand-off, holds the attempts it is told to hold (either all of
     * them or the named submission ids) until {@link #release()}, then fails the named ids.
     */
    private static final class CapDispatcher implements ContactDispatcher {
        final Queue<String> dispatchOrder = new ConcurrentLinkedQueue<>();
        final Set<String> holdSubmissions = ConcurrentHashMap.newKeySet();
        final Set<String> releasedSubmissions = ConcurrentHashMap.newKeySet();
        final Set<String> failSubmissions = ConcurrentHashMap.newKeySet();
        volatile boolean holdAll;
        private final Object monitor = new Object();
        private boolean open;

        /** Opens the general hold: every dispatch parked on it returns. Idempotent and one-shot. */
        void release() {
            synchronized (monitor) {
                open = true;
                monitor.notifyAll();
            }
        }

        /** Opens the per-submission hold for one submission (see {@link #holdSubmissions}). */
        void releaseSubmission(String submissionId) {
            synchronized (monitor) {
                releasedSubmissions.add(submissionId);
                monitor.notifyAll();
            }
        }

        /** Closes the hold again, so the next dispatched attempt parks until the next release. */
        void rearm() {
            synchronized (monitor) {
                open = false;
            }
        }

        List<String> dispatchOrder() {
            return List.copyOf(dispatchOrder);
        }

        @Override
        public void dispatch(String submissionId, int generation) throws Exception {
            dispatchOrder.add(submissionId + "@" + generation);
            if (holdSubmissions.contains(submissionId)) {
                synchronized (monitor) {
                    while (!releasedSubmissions.contains(submissionId)) {
                        monitor.wait(30_000L); // bounded, interrupt-responsive
                    }
                }
            } else if (holdAll) {
                synchronized (monitor) {
                    while (!open) {
                        monitor.wait(30_000L); // bounded, interrupt-responsive
                    }
                }
            }
            if (failSubmissions.contains(submissionId) || failSubmissions.contains("all")) {
                throw new IllegalStateException("dispatcher failure for " + submissionId);
            }
        }
    }

    /** Mutable clock: the service stamps every lease, deadline and eviction instant from it. */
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
