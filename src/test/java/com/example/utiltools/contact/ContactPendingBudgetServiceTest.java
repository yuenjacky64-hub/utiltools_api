package com.example.utiltools.contact;

import com.example.utiltools.audit.model.JournalState;
import com.example.utiltools.audit.service.AuditJournalService;
import com.example.utiltools.ratelimit.ClientKeyResolver;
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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Service-level contract for the per-client pending-admission budget
 * ({@code utiltools.contact.max-pending-submissions-per-client}) — REQ-01..REQ-04 / DOD-01, DOD-02,
 * DOD-03, DOD-04, DOD-07.
 *
 * <p>A gate dispatcher holds every attempt inside {@code dispatch(...)} until the test releases it,
 * so a row keeps the pending slot it took at admission for as long as the assertions need; the
 * counters under test are the package-private seams {@code pendingAttemptsForClient},
 * {@code pendingAttemptsTotal} and {@code assertPendingConservation}.</p>
 */
class ContactPendingBudgetServiceTest {

    private static final int EXECUTION_LEASE_SECONDS = 30;

    private final MutableClock clock = new MutableClock();
    private final List<GateDispatcher> dispatchers = new ArrayList<>();
    private final List<ContactSubmissionService> services = new ArrayList<>();

    @AfterEach
    void tearDown() {
        for (GateDispatcher started : dispatchers) {
            started.release();
        }
        for (ContactSubmissionService started : services) {
            started.shutdown();
        }
    }

    /**
     * DOD-01 / REQ-01: the property exists with default {@code 0}, a negative and an over-quota
     * value fail construction naming {@code utiltools.contact.max-pending-submissions-per-client},
     * {@code 0} / {@code 1} / {@code maxActive} are accepted, and {@code 0} reproduces the
     * pre-existing admission behaviour (one client may occupy the whole global pending gate, and
     * the refusal that follows is {@code CONTACT_QUEUE_FULL}, never the pending budget).
     */
    @Test
    @DisplayName("DOD-01: the per-client pending budget defaults to 0 and rejects out-of-range values by name")
    void maxPendingSubmissionsPerClientValidationAndZeroDefault() {
        assertThat(ContactSubmissionService.DEFAULT_MAX_PENDING_SUBMISSIONS_PER_CLIENT).isZero();

        // max-active-submissions-per-client = 4 here, so -1 and 5 are the out-of-range pair.
        for (int invalid : new int[] {-1, 5}) {
            assertThatThrownBy(() -> start(new GateDispatcher(), 2, 8, 3, 4, invalid))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("utiltools.contact.max-pending-submissions-per-client");
        }
        for (int accepted : new int[] {0, 1, 4}) {
            ContactSubmissionService ok = start(new GateDispatcher(), 2, 8, 3, 4, accepted);
            assertThat(ok.quarantineStatus().maxPendingSubmissionsPerClient()).isEqualTo(accepted);
        }

        // 0 (the default): the global workerCount + queueCapacity gate governs unchanged.
        GateDispatcher heldZero = newDispatcher();
        ContactSubmissionService uncapped = start(heldZero, 1, 2, 3, 20, 0);
        heldZero.holdAll = true;
        for (int i = 1; i <= 3; i++) {
            uncapped.submit(request("k-0-" + i, "fills the global gate " + i), "client-a");
        }
        assertThat(uncapped.pendingAttemptsForClient("client-a")).isEqualTo(3);
        assertThat(uncapped.quarantineStatus().maxPendingSubmissionsPerClient()).isZero();
        assertThatThrownBy(
                () -> uncapped.submit(request("k-0-4", "over the global gate"), "client-a"))
                .isInstanceOf(ContactQueueFullException.class);
        uncapped.assertPendingConservation();

        // 1: the same flood is refused earlier by the per-client pending budget.
        GateDispatcher heldOne = newDispatcher();
        ContactSubmissionService capped = start(heldOne, 1, 8, 3, 20, 1);
        heldOne.holdAll = true;
        ContactSubmissionResponse first = capped.submit(request("k-1-1", "first"), "client-a");
        awaitCondition(() -> heldOne.dispatchOrder().contains(first.id() + "@1"));
        assertThatThrownBy(() -> capped.submit(request("k-1-2", "second"), "client-a"))
                .isInstanceOf(ContactPendingLimitExceededException.class)
                .hasMessageContaining("limit=1");
        assertThat(heldOne.dispatchOrder()).containsExactly(first.id() + "@1");
    }

    /**
     * DOD-02 / REQ-02: the per-client pending count equals the number of that client's rows with
     * {@code pendingHeld}, the per-client counts sum to {@code pendingAttempts}, and the invariant
     * holds after every lifecycle step (submit, pause, resume, cancel, completion).
     */
    @Test
    @DisplayName("DOD-02: the derived per-client pending count equals the pendingHeld rows and sums to pendingAttempts")
    void pendingCountIsDerivedFromPendingHeldRowsAndConserved() {
        GateDispatcher held = newDispatcher();
        ContactSubmissionService local = start(held, 1, 8, 3, 10, 3);
        held.holdAll = true;

        ContactSubmissionResponse a1 = local.submit(request("k-a1", "a first"), "client-a");
        ContactSubmissionResponse a2 = local.submit(request("k-a2", "a second"), "client-a");
        ContactSubmissionResponse b1 = local.submit(request("k-b1", "b first"), "client-b");
        awaitCondition(() -> held.dispatchOrder().contains(a1.id() + "@1"));

        assertDerivedPending(local, "client-a", 2, "client-b", 1);
        assertThat(local.pendingAttemptsTotal()).isEqualTo(3);

        // pause a lane-waiting row: its pending slot goes, its quota charge stays.
        local.pause(a2.id(), 1, "operator pause");
        assertDerivedPending(local, "client-a", 1, "client-b", 1);
        assertThat(activeSubmissionsOf(local, "client-a")).isEqualTo(2);

        // resume re-takes exactly one pending slot.
        local.resume(a2.id(), 1);
        assertDerivedPending(local, "client-a", 2, "client-b", 1);
        assertThat(activeSubmissionsOf(local, "client-a")).isEqualTo(2);

        // cancel the resumed row: one pending slot goes, the quota charge goes with it.
        local.cancel(a2.id());
        assertDerivedPending(local, "client-a", 1, "client-b", 1);
        assertThat(activeSubmissionsOf(local, "client-a")).isEqualTo(1);

        // completion of the in-flight rows drains the remaining slots to zero.
        held.release();
        awaitCondition(() -> local.pendingAttemptsTotal() == 0);
        awaitCondition(() -> local.get(b1.id()).status() == ContactStatus.DELIVERED);
        assertDerivedPending(local, "client-a", 0, "client-b", 0);
        assertThat(local.pendingAttemptsTotal()).isZero();
        local.assertPendingConservation();
    }

    /**
     * DOD-03 / REQ-03: with {@code max-pending-submissions-per-client=2} client A holds at most two
     * rows with pending slots, its third submit is refused with the per-client code while client B
     * still submits and reaches the fair lane scheduler in the same round.
     */
    @Test
    @DisplayName("DOD-03: a client at the pending budget is refused while another client still reaches the fair lane")
    void submitRefusesAtPerClientPendingBudgetAndAdmitsOtherClient() {
        GateDispatcher held = newDispatcher();
        ContactSubmissionService local = start(held, 3, 8, 3, 4, 2);
        held.holdAll = true;

        ContactSubmissionResponse a1 = local.submit(request("k-a1", "a first"), "client-a");
        ContactSubmissionResponse a2 = local.submit(request("k-a2", "a second"), "client-a");
        awaitCondition(() -> held.dispatchOrder().contains(a1.id() + "@1"));
        awaitCondition(() -> held.dispatchOrder().contains(a2.id() + "@1"));
        assertThat(local.pendingAttemptsForClient("client-a")).isEqualTo(2);

        assertThatThrownBy(() -> local.submit(request("k-a3", "a third"), "client-a"))
                .isInstanceOf(ContactPendingLimitExceededException.class)
                .satisfies(thrown -> {
                    ContactPendingLimitExceededException refusal =
                            (ContactPendingLimitExceededException) thrown;
                    assertThat(refusal.limit()).isEqualTo(2);
                    assertThat(refusal.pending()).isEqualTo(2);
                });
        assertThat(local.pendingAttemptsForClient("client-a")).isEqualTo(2);
        assertThat(local.pendingAttemptsForClient("client-b")).isZero();

        // client-b is still admitted and is handed to the fair lane scheduler (the third worker).
        ContactSubmissionResponse b1 = local.submit(request("k-b1", "b first"), "client-b");
        awaitCondition(() -> held.dispatchOrder().contains(b1.id() + "@1"));
        assertThat(local.pendingAttemptsForClient("client-b")).isEqualTo(1);
        assertThat(local.pendingAttemptsTotal()).isEqualTo(3);
        assertThat(local.pendingAttemptsForClient("client-a")).isLessThanOrEqualTo(2);
        assertThat(local.dispatchingInFlightForClient("client-a")).isEqualTo(2);
        assertThat(local.dispatchingInFlightForClient("client-b")).isEqualTo(1);
        assertThat(held.dispatchOrder()).containsExactlyInAnyOrder(
                a1.id() + "@1", a2.id() + "@1", b1.id() + "@1");
        assertDerivedPending(local, "client-a", 2, "client-b", 1);
    }

    /**
     * DOD-04 / REQ-03: a refused submit creates no row and no idempotency mapping, appends no audit
     * entry, mutates no counter, and leaves the refused idempotency key usable once a pending slot
     * is released.
     */
    @Test
    @DisplayName("DOD-04: a refused submit writes no audit entry, creates no row or key mapping and moves no counter")
    void refusedSubmitMutatesNothingAndWritesNoAuditEntry() {
        AuditJournalService journal = newJournal();
        GateDispatcher held = newDispatcher();
        ContactSubmissionService local = start(held, 1, 8, 3, 3, 2);
        local.setAuditJournal(journal);
        held.holdAll = true;

        ContactSubmissionResponse a1 = local.submit(request("k-a1", "a first"), "client-a");
        ContactSubmissionResponse a2 = local.submit(request("k-a2", "a second"), "client-a");
        awaitCondition(() -> held.dispatchOrder().contains(a1.id() + "@1"));

        int rowsBefore = local.list(100).size();
        int pendingEntriesBefore = journal.list(100, JournalState.PENDING).size();
        int succeededEntriesBefore = journal.list(100, JournalState.SUCCEEDED).size();
        int failedEntriesBefore = journal.list(100, JournalState.FAILED).size();
        int pendingTotalBefore = local.pendingAttemptsTotal();
        int inFlightBefore = local.dispatchingInFlightForClient("client-a");

        assertThatThrownBy(() -> local.submit(request("k-a3", "a third"), "client-a"))
                .isInstanceOf(ContactPendingLimitExceededException.class);

        assertThat(local.list(100)).hasSize(rowsBefore);
        assertThat(journal.list(100, JournalState.PENDING)).hasSize(pendingEntriesBefore);
        assertThat(journal.list(100, JournalState.SUCCEEDED)).hasSize(succeededEntriesBefore);
        assertThat(journal.list(100, JournalState.FAILED)).hasSize(failedEntriesBefore);
        assertThat(local.pendingAttemptsTotal()).isEqualTo(pendingTotalBefore);
        assertThat(local.pendingAttemptsForClient("client-a")).isEqualTo(2);
        assertThat(local.dispatchingInFlightForClient("client-a")).isEqualTo(inFlightBefore);
        assertThat(local.dispatchingClientCount()).isEqualTo(1);
        local.assertPendingConservation();

        // The refused key is still unmapped: freeing one pending slot admits it as a fresh row.
        local.pause(a2.id(), 1, "free one pending slot");
        ContactSubmissionResponse admitted = local.submit(request("k-a3", "a third"), "client-a");
        assertThat(admitted.id()).isNotEqualTo(a1.id()).isNotEqualTo(a2.id());
        assertThat(admitted.attempt()).isEqualTo(1);
        assertThat(local.pendingAttemptsForClient("client-a")).isEqualTo(2);
        local.assertPendingConservation();
    }

    /**
     * DOD-07 / REQ-04: pause, completion, failure, cancel, abort, purge, deadline expiry and
     * shutdown each release the client's pending budget exactly once, with no negative and no
     * double-decremented count; the conservation invariant holds at every step.
     */
    @Test
    @DisplayName("DOD-07: pause, completion, failure, cancel, abort, purge, deadline expiry and shutdown each release one slot")
    void everyReleasePathDecrementsExactlyOnce() {
        pauseReleasesOneSlot();
        completionReleasesOneSlot();
        failureReleasesOneSlot();
        cancelReleasesOneSlot();
        abortAndPurgeReleaseOneSlot();
        deadlineExpiryReleasesOneSlot();
        shutdownReleasesOneSlot();
    }

    private void pauseReleasesOneSlot() {
        GateDispatcher held = newDispatcher();
        ContactSubmissionService local = start(held, 1, 8, 3, 4, 2);
        held.holdAll = true;

        ContactSubmissionResponse a1 = local.submit(request("p-a1", "first"), "client-a");
        ContactSubmissionResponse a2 = local.submit(request("p-a2", "second"), "client-a");
        awaitCondition(() -> held.dispatchOrder().contains(a1.id() + "@1"));
        assertThat(local.pendingAttemptsForClient("client-a")).isEqualTo(2);

        local.pause(a2.id(), 1, "hold");
        assertThat(local.pendingAttemptsForClient("client-a")).isEqualTo(1);
        assertThat(local.pendingAttemptsTotal()).isEqualTo(1);
        // An idempotent repeat pause writes nothing and releases nothing twice.
        local.pause(a2.id(), 1, "hold");
        assertThat(local.pendingAttemptsForClient("client-a")).isEqualTo(1);
        // A terminal transition out of PAUSED cannot release the slot a second time.
        assertThat(local.cancel(a2.id()).status()).isEqualTo(ContactStatus.CANCELLED);
        assertThat(local.pendingAttemptsForClient("client-a")).isEqualTo(1);
        assertThat(local.pendingAttemptsTotal()).isEqualTo(1);
        local.assertPendingConservation();
    }

    private void completionReleasesOneSlot() {
        ContactSubmissionService local = start(newDispatcher(), 1, 8, 3, 4, 2);

        ContactSubmissionResponse a1 = local.submit(request("c-a1", "first"), "client-a");
        awaitCondition(() -> local.get(a1.id()).status() == ContactStatus.DELIVERED);
        assertThat(local.pendingAttemptsForClient("client-a")).isZero();
        assertThat(local.pendingAttemptsTotal()).isZero();
        local.assertPendingConservation();
    }

    private void failureReleasesOneSlot() {
        GateDispatcher failing = newDispatcher();
        failing.failGenerations.add(1);
        ContactSubmissionService local = start(failing, 1, 8, 1, 4, 2);

        local.submit(request("f-a1", "first"), "client-a");
        awaitCondition(() -> local.pendingAttemptsForClient("client-a") == 0);
        assertThat(local.pendingAttemptsForClient("client-a")).isZero();
        assertThat(local.pendingAttemptsTotal()).isZero();
        local.assertPendingConservation();
    }

    private void cancelReleasesOneSlot() {
        GateDispatcher held = newDispatcher();
        ContactSubmissionService local = start(held, 1, 8, 3, 4, 2);
        held.holdAll = true;

        ContactSubmissionResponse a1 = local.submit(request("x-a1", "first"), "client-a");
        ContactSubmissionResponse a2 = local.submit(request("x-a2", "second"), "client-a");
        awaitCondition(() -> held.dispatchOrder().contains(a1.id() + "@1"));

        assertThat(local.cancel(a2.id()).status()).isEqualTo(ContactStatus.CANCELLED);
        assertThat(local.pendingAttemptsForClient("client-a")).isEqualTo(1);
        assertThat(local.pendingAttemptsTotal()).isEqualTo(1);
        // A repeat cancel of the terminal row is a zero-write no-op.
        assertThat(local.cancel(a2.id()).status()).isEqualTo(ContactStatus.CANCELLED);
        assertThat(local.pendingAttemptsForClient("client-a")).isEqualTo(1);
        local.assertPendingConservation();
    }

    private void abortAndPurgeReleaseOneSlot() {
        GateDispatcher held = newDispatcher();
        ContactSubmissionService local = start(held, 2, 8, 3, 4, 4);
        held.holdAll = true;

        ContactSubmissionResponse a1 = local.submit(request("b-a1", "a first"), "client-a");
        ContactSubmissionResponse b1 = local.submit(request("b-b1", "b first"), "client-b");
        awaitCondition(() -> held.dispatchOrder().contains(a1.id() + "@1"));
        awaitCondition(() -> held.dispatchOrder().contains(b1.id() + "@1"));
        assertThat(local.pendingAttemptsTotal()).isEqualTo(2);

        assertThat(local.abort(a1.id(), 1, "operator abort").status())
                .isEqualTo(ContactStatus.DEAD_LETTERED);
        assertThat(local.pendingAttemptsForClient("client-a")).isZero();
        assertThat(local.pendingAttemptsTotal()).isEqualTo(1);
        // A repeat abort of the quarantined row writes nothing and releases nothing twice.
        local.abort(a1.id(), 1, "operator abort");
        assertThat(local.pendingAttemptsTotal()).isEqualTo(1);
        local.assertPendingConservation();

        // The purge drops the row whose pending slot already went at the abort: the surviving
        // client's slot is untouched and no count goes negative.
        local.purge(a1.id(), 1);
        assertThat(local.pendingAttemptsForClient("client-a")).isZero();
        assertThat(local.pendingAttemptsForClient("client-b")).isEqualTo(1);
        assertThat(local.pendingAttemptsTotal()).isEqualTo(1);
        local.assertPendingConservation();
    }

    private void deadlineExpiryReleasesOneSlot() {
        GateDispatcher held = newDispatcher();
        ContactSubmissionService local = start(held, 1, 8, 3, 4, 2);
        held.holdAll = true;

        ContactSubmissionResponse a1 = local.submit(request("d-a1", "bounded life", 20), "client-a");
        awaitCondition(() -> held.dispatchOrder().contains(a1.id() + "@1"));
        assertThat(local.pendingAttemptsForClient("client-a")).isEqualTo(1);

        clock.advance(21);
        assertThat(local.reapExpiredDeadlines()).isEqualTo(1);
        assertThat(local.get(a1.id()).status()).isEqualTo(ContactStatus.FAILED);
        assertThat(local.pendingAttemptsForClient("client-a")).isZero();
        assertThat(local.pendingAttemptsTotal()).isZero();
        // The reaper is idempotent: a second pass cannot drive the count negative.
        assertThat(local.reapExpiredDeadlines()).isZero();
        assertThat(local.pendingAttemptsForClient("client-a")).isZero();
        assertThat(local.pendingAttemptsTotal()).isZero();
        local.assertPendingConservation();
    }

    private void shutdownReleasesOneSlot() {
        ContactSubmissionService local = start(new SlowDispatcher(500), 2,8, 3, 4, 3);

        local.submit(request("s-a1", "a first"), "client-a");
        local.submit(request("s-a2", "a second"), "client-a");
        local.submit(request("s-a3", "a third"), "client-a");
        assertThat(local.pendingAttemptsForClient("client-a")).isEqualTo(3);

        local.shutdown();
        assertThat(local.pendingAttemptsForClient("client-a")).isZero();
        assertThat(local.pendingAttemptsTotal()).isZero();
        // The drain is idempotent: a second shutdown cannot drive the count negative.
        local.shutdown();
        assertThat(local.pendingAttemptsForClient("client-a")).isZero();
        assertThat(local.pendingAttemptsTotal()).isZero();
        local.assertPendingConservation();
    }

    // ------------------------------------------------------------------
    //  Helpers
    // ------------------------------------------------------------------

    private ContactSubmissionService start(ContactDispatcher target, int workerCount,
            int queueCapacity, int maxAttempts, int maxActive, int maxPending) {
        return start(target, workerCount, queueCapacity, maxAttempts, maxActive, 0, maxPending);
    }

    private ContactSubmissionService start(ContactDispatcher target, int workerCount,
            int queueCapacity, int maxAttempts, int maxActive, int defaultDeadlineSeconds,
            int maxPending) {
        ContactSubmissionService started = new ContactSubmissionService(target, workerCount,
                queueCapacity, 3600L, maxAttempts, EXECUTION_LEASE_SECONDS, 200, 0, clock, 1000,
                60_000, 1000, 3, maxActive, 100, defaultDeadlineSeconds, 20, 0, 5, maxPending);
        services.add(started);
        return started;
    }

    private GateDispatcher newDispatcher() {
        GateDispatcher created = new GateDispatcher();
        dispatchers.add(created);
        return created;
    }

    private static ContactSubmissionRequest request(String key, String message) {
        return new ContactSubmissionRequest("Ada", "ada@example.com", message, key);
    }

    private static ContactSubmissionRequest request(String key, String message,
            int deadlineSeconds) {
        return new ContactSubmissionRequest("Ada", "ada@example.com", message, key,
                deadlineSeconds);
    }

    private static AuditJournalService newJournal() {
        return new AuditJournalService(new ObjectMapper(), 5_000, 10_000_000, 60L);
    }

    /**
     * Asserts the two halves of the invariant the budget rests on: the derived per-client count
     * equals the number of that client's rows with {@code pendingHeld}, and every count sums to
     * {@code pendingAttempts} (via the service's own conservation assertion).
     */
    private static void assertDerivedPending(ContactSubmissionService target, String firstClient,
            int firstExpected, String secondClient, int secondExpected) {
        target.assertPendingConservation();
        Map<String, Integer> rowsHolding = rowsHoldingPending(target);
        assertThat(target.pendingAttemptsForClient(firstClient)).isEqualTo(firstExpected);
        assertThat(target.pendingAttemptsForClient(secondClient)).isEqualTo(secondExpected);
        assertThat(target.pendingAttemptsForClient(firstClient))
                .isEqualTo(rowsHolding.getOrDefault(firstClient, 0));
        assertThat(target.pendingAttemptsForClient(secondClient))
                .isEqualTo(rowsHolding.getOrDefault(secondClient, 0));
        int derivedTotal = rowsHolding.values().stream().mapToInt(Integer::intValue).sum();
        assertThat(derivedTotal).isEqualTo(target.pendingAttemptsTotal());
    }

    /** The retained rows' {@code pendingHeld} rows per client key, read reflectively (REQ-02). */
    @SuppressWarnings("unchecked")
    private static Map<String, Integer> rowsHoldingPending(ContactSubmissionService target) {
        Map<String, Object> rows = (Map<String, Object>) readField(target, "submissions");
        Map<String, Integer> counts = new HashMap<>();
        for (Object row : rows.values()) {
            if (!Boolean.TRUE.equals(readField(row, "pendingHeld"))) {
                continue;
            }
            Object key = readField(row, "clientKey");
            counts.merge(key == null ? ClientKeyResolver.UNKNOWN_CLIENT : key.toString(), 1,
                    Integer::sum);
        }
        return counts;
    }

    /** The named client's active (charged) row count, read from the quota map. */
    @SuppressWarnings("unchecked")
    private static int activeSubmissionsOf(ContactSubmissionService target, String client) {
        Map<String, Integer> active = (Map<String, Integer>) readField(target, "activeSubmissions");
        Integer count = active.get(client);
        return count == null ? 0 : count;
    }

    private static Object readField(Object target, String name) {
        try {
            Field field = target.getClass().getDeclaredField(name);
            field.setAccessible(true);
            return field.get(target);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("cannot read " + name, e);
        }
    }

    private static void awaitCondition(BooleanSupplier condition) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(5);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
        throw new AssertionError("condition not met within 5 s");
    }

    /**
     * Dispatcher that records the hand-off order and, while {@code holdAll} is set, blocks every
     * attempt until {@link #release()} (interrupt-responsive, so a reaper- or abort-reclaimed lane
     * leaves immediately).
     */
    private static final class GateDispatcher implements ContactDispatcher {

        private final ConcurrentLinkedQueue<String> handOffs = new ConcurrentLinkedQueue<>();
        final Set<Integer> failGenerations = ConcurrentHashMap.newKeySet();
        private final Object monitor = new Object();
        private boolean open;
        volatile boolean holdAll;

        List<String> dispatchOrder() {
            return new ArrayList<>(handOffs);
        }

        void release() {
            synchronized (monitor) {
                open = true;
                monitor.notifyAll();
            }
        }

        @Override
        public void dispatch(String submissionId, int generation) throws Exception {
            handOffs.add(submissionId + "@" + generation);
            if (holdAll) {
                synchronized (monitor) {
                    while (!open) {
                        monitor.wait(60_000L);
                    }
                }
            }
            if (failGenerations.contains(generation)) {
                throw new IllegalStateException("dispatcher failure for generation " + generation);
            }
        }
    }

    /** Dispatcher whose attempts complete after a short, bounded delay (shutdown-drain path). */
    private static final class SlowDispatcher implements ContactDispatcher {

        private final long millis;

        SlowDispatcher(long millis) {
            this.millis = millis;
        }

        @Override
        public void dispatch(String submissionId, int generation) throws Exception {
            Thread.sleep(millis);
        }
    }

    /** Mutable clock: the service stamps every lease, deadline and journal time from it. */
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
