package com.example.utiltools.contact;

import com.example.utiltools.audit.model.AuditEntry;
import com.example.utiltools.audit.model.OperationType;
import com.example.utiltools.audit.model.JournalState;
import com.example.utiltools.audit.service.AuditJournalService;
import com.example.utiltools.common.RequestContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Invariant tests for {@link ContactSubmissionService}: plain JUnit 5 + AssertJ, no Spring
 * context. A controllable dispatcher decides per generation whether to fail, hold, or complete,
 * so fencing, retry, idempotency, and reaper semantics are asserted deterministically against a
 * mutable clock.
 */
class ContactSubmissionServiceTest {

    private static final int LEASE_SECONDS = 30;

    private final MutableClock clock = new MutableClock();
    private ControllableDispatcher dispatcher;
    private ContactSubmissionService service;

    @AfterEach
    void tearDown() {
        if (dispatcher != null) {
            dispatcher.holdAll = false;
            dispatcher.holdGenerations.clear();
            dispatcher.release().countDown();
        }
        if (service != null) {
            service.shutdown();
        }
    }

    private ContactSubmissionService startService(int maxAttempts) {
        dispatcher = new ControllableDispatcher();
        service = new ContactSubmissionService(dispatcher, 1, 1, 0L, maxAttempts, LEASE_SECONDS,
                clock);
        return service;
    }

    /** startService plus an explicit redrive budget (REQ-04), for the redrive-ceiling cases. */
    private ContactSubmissionService startServiceWithRedrives(int maxAttempts, int maxRedrives) {
        dispatcher = new ControllableDispatcher();
        service = new ContactSubmissionService(dispatcher, 1, 1, 0L, maxAttempts, LEASE_SECONDS,
                1000, 0, clock, 1000, 60_000, 1000, maxRedrives);
        return service;
    }

    /** startService plus an explicit purge-tombstone capacity (REQ-04), for the bound cases. */
    private ContactSubmissionService startServiceWithPurgeCapacity(int maxAttempts,
            int purgeTombstoneCapacity) {
        dispatcher = new ControllableDispatcher();
        service = new ContactSubmissionService(dispatcher, 1, 1, 0L, maxAttempts, LEASE_SECONDS,
                1000, 0, clock, 1000, 60_000, 1000, 3, 20, purgeTombstoneCapacity);
        return service;
    }

    /** startService plus explicit backoff base/cap (seconds), for the automatic-retry scans. */
    private ContactSubmissionService startServiceWithBackoff(int maxAttempts, int baseSeconds,
            int capSeconds) {
        dispatcher = new ControllableDispatcher();
        service = new ContactSubmissionService(dispatcher, 1, 1, 0L, maxAttempts, LEASE_SECONDS,
                1000, 0, clock, baseSeconds * 1000, capSeconds * 1000, 1000);
        return service;
    }

    /** startService with an explicit worker/queue shape and per-client admission quota (REQ-02). */
    private ContactSubmissionService startServiceForQuota(int workerCount, int queueCapacity,
            int maxAttempts, int maxActive) {
        dispatcher = new ControllableDispatcher();
        service = new ContactSubmissionService(dispatcher, workerCount, queueCapacity, 0L,
                maxAttempts, LEASE_SECONDS, 1000, 0, clock, 1000, 60_000, 1000, 3, maxActive);
        return service;
    }

    /** startService for quota plus an explicit per-client dispatching cap (REQ-01). */
    private ContactSubmissionService startServiceForDispatchCap(int workerCount, int queueCapacity,
            int maxActive, int maxDispatchingPerClient) {
        dispatcher = new ControllableDispatcher();
        service = new ContactSubmissionService(dispatcher, workerCount, queueCapacity, 0L, 3,
                LEASE_SECONDS, 1000, 0, clock, 1000, 60_000, 1000, 3, maxActive,
                ContactSubmissionService.DEFAULT_PURGE_TOMBSTONE_CAPACITY, 0,
                ContactSubmissionService.DEFAULT_MAX_CLIENT_DISPATCH_GATES,
                maxDispatchingPerClient);
        return service;
    }

    /**
     * DOD-04 / REQ-01: a negative cap and a cap above maxActiveSubmissionsPerClient both fail
     * startup with an error naming max-dispatching-per-client, the quota itself is the inclusive
     * upper bound, and the default cap of 0 reproduces the existing unlimited execution share.
     */
    @Test
    @DisplayName("DOD-04: the dispatching cap fails startup out of range and a cap of 0 stays unlimited")
    void maxDispatchingPerClientValidationAndZeroCap() {
        assertThatThrownBy(() -> startServiceForDispatchCap(2, 2, 20, -1))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("max-dispatching-per-client");
        assertThatThrownBy(() -> startServiceForDispatchCap(2, 2, 20, 21))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("max-dispatching-per-client");
        // The admission quota itself is the inclusive upper bound for the cap.
        assertThat(startServiceForDispatchCap(2, 2, 20, 20)).isNotNull();
        service.shutdown();

        // Cap 0: one client still occupies every worker slot, exactly as before the cap existed.
        startServiceForDispatchCap(2, 8, 20, 0);
        dispatcher.holdAll = true;
        String a1 = service.submit(request("k-cap-a1", "a1"), "client-a").id();
        String a2 = service.submit(request("k-cap-a2", "a2"), "client-a").id();
        awaitCondition(() -> dispatcher.dispatchOrder().contains(a1 + "@1")
                && dispatcher.dispatchOrder().contains(a2 + "@1"));
        assertThat(service.dispatchingInFlightForClient("client-a")).isEqualTo(2);
        assertThat(service.dispatchingClientCount()).isEqualTo(1);

        dispatcher.release().countDown();
        pollUntil(a1, ContactStatus.DELIVERED);
        pollUntil(a2, ContactStatus.DELIVERED);
        awaitCondition(() -> service.dispatchingClientCount() == 0);
        assertThat(service.dispatchingInFlightForClient("client-a")).isZero();
    }

    private static ContactSubmissionRequest request(String key, String message) {
        return new ContactSubmissionRequest("Ada", "ada@example.com", message, key);
    }

    /** The named client's active (charged, non-terminal) submission count as tracked by the quota. */
    private static int activeSubmissionsOf(ContactSubmissionService service, String client) {
        Map<String, Integer> active = readField(service, "activeSubmissions");
        Integer count = active.get(client);
        return count == null ? 0 : count;
    }

    /** DOD-03 evidence: the global pending counter and, when zero, an empty per-client quota map. */
    private static void assertCounters(ContactSubmissionService service, int pending) {
        Object pendingAttempts = readField(service, "pendingAttempts");
        assertThat(pendingAttempts).isEqualTo(pending);
        if (pending == 0) {
            Map<String, Integer> activeSubmissions = readField(service, "activeSubmissions");
            assertThat(activeSubmissions).isEmpty();
        }
    }

    /**
     * DOD-01 / REQ-02 / REQ-04: with maxActiveSubmissionsPerClient=1, a client's second
     * non-terminal submission is rejected before any row, mapping or counter moves, another
     * client's first submission is still admitted, and the over-quota client's same-key duplicate
     * returns its existing row without a second slot or a second dispatch.
     */
    @Test
    @DisplayName("DOD-01: a client at its quota is rejected while the next client is still admitted")
    void shouldIsolateQuotaPerClientAndReuseDuplicateRow() {
        startServiceForQuota(1, 1, 3, 1); // gate 2, one non-terminal row per client
        dispatcher.holdGenerations.add(1); // client A's attempt stays in flight, keeping its charge

        ContactSubmissionResponse a1 = service.submit(request("k-a", "a payload"), "client-a");
        awaitCondition(() -> dispatcher.dispatchOrder().contains(a1.id() + "@1"));

        // Client A holds its one quota slot: the second submission is refused with the bounded
        // counts, before touching a row, an idempotency mapping or a counter (INV-CQ1).
        assertThatThrownBy(() -> service.submit(request("k-a2", "a second"), "client-a"))
                .isInstanceOf(ContactQuotaExceededException.class)
                .satisfies(ex -> {
                    ContactQuotaExceededException quota = (ContactQuotaExceededException) ex;
                    assertThat(quota.limit()).isEqualTo(1);
                    assertThat(quota.activeSubmissions()).isEqualTo(1);
                });
        assertThat(submissionRegistry()).hasSize(1);
        assertThat(activeSubmissionsOf(service, "client-a")).isEqualTo(1);
        assertThat(activeSubmissionsOf(service, "client-b")).isEqualTo(0);
        assertThat((Object) readField(service, "pendingAttempts")).isEqualTo(1);

        // ...while client B's first submission is still admitted (REQ-02 isolation).
        ContactSubmissionResponse b1 = service.submit(request(null, "b payload"), "client-b");
        assertThat(b1.status()).isEqualTo(ContactStatus.DISPATCHING);
        assertThat(activeSubmissionsOf(service, "client-b")).isEqualTo(1);
        Object pendingAttempts = readField(service, "pendingAttempts");
        assertThat(pendingAttempts).isEqualTo(2); // the whole gate is charged

        // A's same-key duplicate returns its existing row - no second quota, no second slot.
        ContactSubmissionResponse duplicate = service.submit(request("k-a", "a payload"), "client-a");
        assertThat(duplicate.id()).isEqualTo(a1.id());
        assertThat(duplicate.status()).isEqualTo(a1.status());
        assertThat(dispatcher.dispatchOrder()).containsExactly(a1.id() + "@1");
        assertThat(activeSubmissionsOf(service, "client-a")).isEqualTo(1);
        assertThat(activeSubmissionsOf(service, "client-b")).isEqualTo(1);
        assertThat((Object) readField(service, "pendingAttempts")).isEqualTo(2);
    }

    /**
     * DOD-02 / REQ-03: with one worker and a latch-blocked dispatcher, A1, A2, B1 submitted in
     * that order dispatch A1, then B1, then A2 - B is never queued behind A's whole lane.
     */
    @Test
    @DisplayName("DOD-02: round-robin across client lanes dispatches A1, then B1, then A2")
    void shouldDispatchRoundRobinAcrossClientLanes() {
        startServiceForQuota(1, 4, 3, 20); // one worker, latch-blocked dispatcher
        dispatcher.holdAll = true;

        String a1 = service.submit(request(null, "a1"), "client-a").id();
        String a2 = service.submit(request(null, "a2"), "client-a").id();
        String b1 = service.submit(request(null, "b1"), "client-b").id();

        // The first hand-off takes client A's lane head; one worker, so the rest wait in lanes.
        awaitCondition(() -> dispatcher.dispatchOrder().contains(a1 + "@1"));
        assertThat(dispatcher.dispatchOrder()).containsExactly(a1 + "@1");

        // Release the held A1: B's single attempt is served before A's remaining lane entry.
        dispatcher.release().countDown();
        awaitCondition(() -> dispatcher.dispatchOrder().size() >= 3);
        assertThat(dispatcher.dispatchOrder()).containsExactly(a1 + "@1", b1 + "@1", a2 + "@1");
        pollUntil(a2, ContactStatus.DELIVERED);
        pollUntil(b1, ContactStatus.DELIVERED);
    }

    /**
     * DOD-03 / REQ-04: DELIVERED, FAILED, CANCELLED and DEAD_LETTERED each release the client's
     * quota and the pending slot exactly once; a rejected retry / redrive / queue-full retry
     * restores the exact pre-admission snapshot and releases nothing; retention eviction moves
     * rows without touching a counter a second time.
     */
    @Test
    @DisplayName("DOD-03: quota and pending slots are released exactly once on every terminal path")
    void shouldReleaseClientQuotaExactlyOnceAcrossTerminalTransitions() {
        // workerCount 1, gate 2, two non-terminal rows per client, retry budget 2, and a cap large
        // enough that the inline admission sweep never drops a row this section still needs.
        dispatcher = new ControllableDispatcher();
        service = new ContactSubmissionService(dispatcher, 1, 1, 0L, 2, LEASE_SECONDS, 1000, 0,
                clock, 1000, 60_000, 1000, 3, 2);

        // -- DELIVERED: the completion releases both the client's charge and the pending slot.
        String delivered = service.submit(request("k-d", "delivered"), "client-a").id();
        pollUntil(delivered, ContactStatus.DELIVERED);
        assertCounters(service, 0);

        // -- FAILED: attempt 1 of 2 fails; the terminal transition releases the charge too.
        dispatcher.failGenerations.add(1);
        String failed = service.submit(request("k-f", "failed"), "client-a").id();
        pollUntil(failed, ContactStatus.FAILED);
        assertCounters(service, 0);

        // -- CANCELLED: one held row in flight, a second row waiting in its lane.
        dispatcher.holdGenerations.add(1);
        dispatcher.failGenerations.clear();
        String held = service.submit(request("k-h", "held"), "client-a").id();
        awaitCondition(() -> dispatcher.dispatchOrder().contains(held + "@1"));
        String waiting = service.submit(request("k-w", "waiting"), "client-a").id();
        assertCounters(service, 2); // both rows charged, one in flight
        assertThat(service.cancel(waiting).status()).isEqualTo(ContactStatus.CANCELLED);
        assertCounters(service, 1); // only the held row still holds a slot

        // -- DEAD_LETTERED: the held row fails attempt 1, its retry fails attempt 2.
        dispatcher.failGenerations.add(1);
        dispatcher.failGenerations.add(2);
        dispatcher.holdGenerations.clear();
        dispatcher.release().countDown();
        pollUntil(held, ContactStatus.FAILED);
        assertCounters(service, 0);
        assertThat(service.retry(held).attempt()).isEqualTo(2);
        pollUntil(held, ContactStatus.DEAD_LETTERED);
        assertCounters(service, 0);

        // -- Rejected retry / redrive: the quota-full client-a rows keep both slots, so a retry of
        //    the FAILED row and a redrive of the DEAD_LETTERED row are refused and each row is
        //    restored byte-for-byte with the counters untouched (no slot released twice, none lost).
        // The release gate is re-armed (a latch counts down only once), so q1 stays in flight.
        dispatcher.rearmHold();
        dispatcher.holdGenerations.add(1);
        dispatcher.failGenerations.clear();
        String q1 = service.submit(request("k-q1", "q1"), "client-a").id();
        awaitCondition(() -> dispatcher.dispatchOrder().contains(q1 + "@1"));
        String q2 = service.submit(request("k-q2", "q2"), "client-a").id();
        Map<String, String> rowsBefore = submissionRowSnapshot();
        assertThat((Object) readField(service, "pendingAttempts")).isEqualTo(2);
        assertThatThrownBy(() -> service.retry(failed))
                .isInstanceOf(ContactQuotaExceededException.class);
        assertThatThrownBy(() -> service.redrive(held))
                .isInstanceOf(ContactQuotaExceededException.class);
        assertThat(submissionRowSnapshot()).isEqualTo(rowsBefore);
        assertCounters(service, 2);
        assertThat(activeSubmissionsOf(service, "client-a")).isEqualTo(2);
        // Both held rows complete: the slot they charged comes back exactly once each.
        dispatcher.release().countDown();
        pollUntil(q2, ContactStatus.DELIVERED);
        assertCounters(service, 0);

        // -- Queue-full rejected retry: client-b's two rows fill the gate of 2; client-a's FAILED
        //    row fails the gate after passing the quota, and its pre-admission snapshot survives.
        dispatcher.rearmHold(); // keep the gate closed so b1 stays in flight and b2 waits in its lane
        String b1 = service.submit(request("k-b1", "b1"), "client-b").id();
        awaitCondition(() -> dispatcher.dispatchOrder().contains(b1 + "@1"));
        String b2 = service.submit(request("k-b2", "b2"), "client-b").id();
        ContactSubmissionResponse failedBefore = service.get(failed);
        assertThatThrownBy(() -> service.retry(failed)).isInstanceOf(ContactQueueFullException.class);
        assertThat(service.get(failed)).isEqualTo(failedBefore);
        assertCounters(service, 2);
        assertThat(activeSubmissionsOf(service, "client-b")).isEqualTo(2);
        dispatcher.release().countDown();
        pollUntil(b2, ContactStatus.DELIVERED);
        assertCounters(service, 0);

        // -- Retention eviction (INV-C6): a fresh registry with a cap of two. Eight rows are
        //    admitted while none of them is terminal, so the inline admission sweep cannot drop any
        //    of them; every row then releases its charge exactly once on completion, and the sweep
        //    drops six rows without touching a counter a second time.
        service.shutdown(); // releases the first registry's workers before the eviction phase
        dispatcher = new ControllableDispatcher();
        dispatcher.holdAll = true; // admitted but none terminal: the cap sweep has no candidate
        service = new ContactSubmissionService(dispatcher, 1, 8, 0L, 2, LEASE_SECONDS, 2, 0,
                clock, 1000, 60_000, 1000, 3, 20);
        java.util.List<String> admitted = new java.util.ArrayList<>();
        for (int i = 0; i < 8; i++) {
            admitted.add(service.submit(request("k-e" + i, "e" + i), "client-a").id());
        }
        assertCounters(service, 8); // every row charged; the cap has dropped nothing yet
        dispatcher.release().countDown();
        for (String id : admitted) {
            pollUntil(id, ContactStatus.DELIVERED);
        }
        assertCounters(service, 0); // each row released its charge once, on its transition
        assertThat(service.evictExpiredSubmissions(clock.instant())).isEqualTo(6);
        assertCounters(service, 0); // the sweep released nothing twice
        String kept = admitted.get(admitted.size() - 1);
        assertThat(service.get(kept).status()).isEqualTo(ContactStatus.DELIVERED); // kept row intact
        // Re-admission after the sweep: the freed slots are usable again by the same client.
        String after = service.submit(request("k-after", "after"), "client-a").id();
        assertThat(after).isNotBlank(); // admitted, not refused with a stale quota charge
        pollUntil(after, ContactStatus.DELIVERED);
        assertCounters(service, 0);
    }

    /**
     * DOD-05 / INV-CQ6: the legacy {@code submit(request)} overload still compiles and charges
     * the {@code unknown} client at the default quota of 20.
     */
    @Test
    @DisplayName("DOD-05: the legacy submit(request) overload charges the unknown client")
    void shouldChargeUnknownClientThroughLegacySubmitOverload() {
        startService(3); // the default per-client quota of 20
        dispatcher.holdGenerations.add(1);
        ContactSubmissionResponse legacy = service.submit(request(null, "legacy payload"));
        assertThat(legacy.status()).isEqualTo(ContactStatus.DISPATCHING);
        assertThat(service.quarantineStatus().maxActiveSubmissionsPerClient()).isEqualTo(20);
        assertThat(activeSubmissionsOf(service,
                com.example.utiltools.ratelimit.ClientKeyResolver.UNKNOWN_CLIENT)).isEqualTo(1);
        assertThat((Object) readField(service, "pendingAttempts")).isEqualTo(1);
        dispatcher.release().countDown();
        pollUntil(legacy.id(), ContactStatus.DELIVERED);
        assertCounters(service, 0);
    }

    /**
     * DOD-06 / REQ-05: the quarantine projection carries the effective per-client quota next to
     * the counts it bounds - with a service configured to 1 the projection reports 1 while
     * {@code pendingCount} still matches the live row, and a second poll is a pure read.
     */
    @Test
    @DisplayName("DOD-06: the quarantine projection exposes the effective per-client quota")
    void shouldExposeEffectivePerClientQuotaOnQuarantineStatus() {
        startServiceForQuota(1, 1, 3, 1); // an effective quota of 1
        dispatcher.holdGenerations.add(1);
        ContactSubmissionResponse held = service.submit(request("k-held", "held"), "client-a");
        awaitCondition(() -> dispatcher.dispatchOrder().contains(held.id() + "@1"));

        ContactQuarantineStatusResponse projection = service.quarantineStatus();
        assertThat(projection.maxActiveSubmissionsPerClient()).isEqualTo(1);
        assertThat(projection.pendingCount()).isEqualTo(1); // the held DISPATCHING row
        assertThat(projection.retainedSubmissionCount()).isEqualTo(1);

        // Pure read: the counters and the registry are untouched, and the projection is stable.
        Map<String, String> rowsBefore = submissionRowSnapshot();
        assertThat(service.quarantineStatus()).isEqualTo(projection);
        assertThat(submissionRowSnapshot()).isEqualTo(rowsBefore);
        assertThat((Object) readField(service, "pendingAttempts")).isEqualTo(1);
        dispatcher.release().countDown();
        pollUntil(held.id(), ContactStatus.DELIVERED);
    }

    // ---------------------------------------------------------------------------------------
    // Total-life deadline (REQ-01..REQ-07). One fixed-clock suite for the frozen bound, the
    // deadline-first reaper, the late-worker fence, the deadline-aware manual/automatic paths and
    // the idempotency/config surface.
    // ---------------------------------------------------------------------------------------

    /** A request carrying a total-life bound, so the effective deadline comes from the request. */
    private static ContactSubmissionRequest request(String key, String message, int deadlineSeconds) {
        return new ContactSubmissionRequest("Ada", "ada@example.com", message, key,
                deadlineSeconds);
    }

    /** startService plus an explicit server default total-life bound (REQ-02). */
    private ContactSubmissionService startServiceWithDeadline(int maxAttempts,
            int defaultDeadlineSeconds) {
        dispatcher = new ControllableDispatcher();
        service = new ContactSubmissionService(dispatcher, 1, 1, 0L, maxAttempts, LEASE_SECONDS,
                1000, 0, clock, 1000, 60_000, 1000, 3, 20, 100, defaultDeadlineSeconds);
        return service;
    }

    /**
     * DOD-01 / REQ-02 / REQ-05: the admitted snapshot exposes the frozen {@code deadlineAt}
     * ({@code admittedAt + deadlineSeconds}) and a heartbeat cannot move it; at that instant the
     * guarded {@code reapPass} sweep fails the row exactly once as
     * {@code CONTACT_DEADLINE_EXCEEDED} - and when the lease has lapsed too, deadline expiry wins
     * over lease expiry - with no lease, no heartbeat, no {@code nextRetryAt}, exactly one closed
     * attempt journal entry and one released quota charge.
     */
    @Test
    @DisplayName("DOD-01: the frozen deadlineAt is reaped exactly once as CONTACT_DEADLINE_EXCEEDED")
    void shouldReapDeadlineExactlyOnceAtTheFrozenDeadline() {
        AuditJournalService journal = newJournal();
        startService(3);
        service.setAuditJournal(journal);
        dispatcher.holdGenerations.add(1);
        try {
            // Submission A: a 20 s bound inside the 30 s lease, so only the deadline can fire.
            Instant t0 = clock.instant();
            ContactSubmissionResponse a = service.submit(
                    request("k-deadline", "bounded life", 20), "client-a");
            assertThat(a.status()).isEqualTo(ContactStatus.DISPATCHING);
            assertThat(a.deadlineAt()).isEqualTo(t0.plusSeconds(20));
            awaitCondition(() -> dispatcher.dispatchOrder().contains(a.id() + "@1"));

            // Half-way through its life a heartbeat extends the lease but never moves the bound.
            clock.advance(10);
            ContactSubmissionResponse renewed = service.heartbeat(a.id(), 1);
            assertThat(renewed.deadlineAt()).isEqualTo(a.deadlineAt());
            assertThat(renewed.currentAttempt().executionLeaseExpiresAt())
                    .isEqualTo(clock.instant().plusSeconds(LEASE_SECONDS));

            // Submission B: a 60 s bound admitted at t=10, so its lease (t=40) lapses well before
            // its deadline (t=70) - the ordering case where both have expired.
            ContactSubmissionResponse b = service.submit(
                    request("k-deadline-b", "bounded life b", 60), "client-a");
            Instant bDeadline = b.deadlineAt();
            assertThat(bDeadline).isEqualTo(clock.instant().plusSeconds(60));
            // A holds the single dispatch lane (its worker is parked on generation 1), so B's
            // dispatch is queued behind it: only the admitted attempt counters are observable here.
            assertThat((Object) readField(service, "pendingAttempts")).isEqualTo(2);
            assertThat(activeSubmissionsOf(service, "client-a")).isEqualTo(2);

            // One millisecond before A's bound: nothing is reaped.
            clock.advanceMillis(10_000L - 1L);
            assertThat(service.reapPass()).isEqualTo(0);
            assertThat(service.get(a.id()).status()).isEqualTo(ContactStatus.DISPATCHING);

            // Exactly at A's bound: A is failed as CONTACT_DEADLINE_EXCEEDED, B is untouched.
            clock.advanceMillis(1L);
            assertThat(clock.instant()).isEqualTo(a.deadlineAt());
            assertThat(service.reapPass()).isEqualTo(1);

            ContactSubmissionResponse expired = service.get(a.id());
            assertThat(expired.status()).isEqualTo(ContactStatus.FAILED);
            assertThat(expired.attempt()).isEqualTo(1);
            assertThat(expired.deadlineAt()).isEqualTo(a.deadlineAt()); // frozen, never moved
            assertThat(expired.currentAttempt().error())
                    .isEqualTo(ContactSubmissionService.CONTACT_DEADLINE_EXCEEDED);
            assertThat(expired.currentAttempt().completedAt()).isEqualTo(clock.instant());
            assertThat(expired.currentAttempt().lastHeartbeatAt()).isNull();
            assertThat(expired.currentAttempt().executionLeaseExpiresAt()).isNull();
            assertThat(expired.currentAttempt().nextRetryAt()).isNull();
            assertThat(expired.currentAttempt().auditEntryId()).isNull();
            assertThat(service.get(b.id()).status()).isEqualTo(ContactStatus.DISPATCHING);

            // A's quota charge came back exactly once; B still holds its slot.
            assertThat((Object) readField(service, "pendingAttempts")).isEqualTo(1);
            assertThat(activeSubmissionsOf(service, "client-a")).isEqualTo(1);
            assertThat(journal.list(10, JournalState.FAILED)).hasSize(1);
            assertThat(journal.list(10, JournalState.FAILED).get(0).errorCode())
                    .isEqualTo(ContactSubmissionService.CONTACT_DEADLINE_EXCEEDED);

            // At B's bound both its lease and its deadline are in the past: deadline expiry wins,
            // so the bounded code is the deadline one and never the lease one.
            clock.advance(50);
            assertThat(clock.instant()).isEqualTo(bDeadline);
            assertThat(service.reapPass()).isEqualTo(1);
            ContactSubmissionResponse expiredB = service.get(b.id());
            assertThat(expiredB.status()).isEqualTo(ContactStatus.FAILED);
            assertThat(expiredB.currentAttempt().error())
                    .isEqualTo(ContactSubmissionService.CONTACT_DEADLINE_EXCEEDED);
            assertThat(journal.list(10, JournalState.FAILED)).hasSize(2);
            assertThat(journal.list(10, JournalState.PENDING)).isEmpty();
            assertThat((Object) readField(service, "pendingAttempts")).isEqualTo(0);
            assertThat(activeSubmissionsOf(service, "client-a")).isEqualTo(0);

            // A further sweep is a no-op: each transition happened exactly once.
            assertThat(service.reapPass()).isEqualTo(0);
            assertThat(journal.list(10, JournalState.FAILED)).hasSize(2);
            assertThat((Object) readField(service, "pendingAttempts")).isEqualTo(0);

            // The released slot is usable again by the same client.
            dispatcher.holdGenerations.clear();
            assertThat(service.submit(request("k-after-deadline", "after", 60), "client-a").id())
                    .isNotBlank();
        } finally {
            dispatcher.release().countDown();
        }
    }

    /**
     * DOD-02 / REQ-06: a dispatcher that returns success after the reaper already terminalized
     * its generation leaves the snapshot {@code FAILED} / {@code CONTACT_DEADLINE_EXCEEDED}; the
     * late completion changes neither status, error, timestamps nor the quota accounting.
     */
    @Test
    @DisplayName("DOD-02: a late completion after the deadline reaper is fenced out")
    void shouldFenceLateCompletionAfterDeadlineReap() {
        AuditJournalService journal = newJournal();
        startService(3);
        service.setAuditJournal(journal);
        dispatcher.holdGenerations.add(1);
        dispatcher.interruptsToIgnore = 1; // the reaper's interrupt is swallowed; the call returns
        try {
            ContactSubmissionResponse submitted = service.submit(
                    request("k-late", "late worker", 60), "client-a");
            awaitCondition(() -> dispatcher.dispatchOrder().contains(submitted.id() + "@1"));

            clock.advance(60);
            assertThat(service.reapPass()).isEqualTo(1);
            ContactSubmissionResponse expired = service.get(submitted.id());
            assertThat(expired.status()).isEqualTo(ContactStatus.FAILED);
            assertThat(expired.currentAttempt().error())
                    .isEqualTo(ContactSubmissionService.CONTACT_DEADLINE_EXCEEDED);

            // The worker finishes successfully after the fence: the completion must be dropped.
            dispatcher.release().countDown();
            awaitCondition(() -> dispatcher.completedGenerations.contains(1));
            Thread.sleep(100L); // give a (wrong) completion write a chance to land

            assertThat(service.get(submitted.id())).isEqualTo(expired);
            assertThat(submissionRowSnapshot()).hasSize(1);
            assertThat((Object) readField(service, "pendingAttempts")).isEqualTo(0);
            assertThat(activeSubmissionsOf(service, "client-a")).isEqualTo(0);
            assertThat(journal.list(10, JournalState.FAILED)).hasSize(1);
            assertThat(journal.list(10, JournalState.SUCCEEDED)).isEmpty();
            assertThat(journal.list(10, JournalState.PENDING)).isEmpty();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        } finally {
            dispatcher.release().countDown();
        }
    }

    /**
     * DOD-03 / REQ-06: a heartbeat after the bound - with the lease still alive - is refused with
     * the existing bounded conflict and moves neither the lease, the heartbeat, the deadline, the
     * idempotency mapping nor the quota count.
     */
    @Test
    @DisplayName("DOD-03: heartbeat after the deadline is refused and mutates nothing")
    void shouldRefuseHeartbeatAfterDeadline() {
        startService(3);
        dispatcher.holdGenerations.add(1);
        try {
            // A 20 s bound inside the 30 s lease, so only the deadline gate can refuse.
            ContactSubmissionResponse submitted = service.submit(
                    request("k-hb", "heartbeat too late", 20), "client-a");
            awaitCondition(() -> dispatcher.dispatchOrder().contains(submitted.id() + "@1"));
            ContactSubmissionResponse inFlight = service.get(submitted.id());
            Map<String, String> rowsBefore = submissionRowSnapshot();
            assertThat((Object) readField(service, "pendingAttempts")).isEqualTo(1);

            clock.advance(20);
            assertThatThrownBy(() -> service.heartbeat(submitted.id(), 1))
                    .isInstanceOf(ContactTransitionConflictException.class)
                    .hasMessageContaining("total-life deadline");

            assertThat(service.get(submitted.id())).isEqualTo(inFlight);
            assertThat(service.get(submitted.id()).currentAttempt().executionLeaseExpiresAt())
                    .isEqualTo(inFlight.currentAttempt().executionLeaseExpiresAt());
            assertThat(submissionRowSnapshot()).isEqualTo(rowsBefore);
            assertThat((Object) readField(service, "pendingAttempts")).isEqualTo(1);
            assertThat(activeSubmissionsOf(service, "client-a")).isEqualTo(1);
            // The idempotency mapping still points at the same row: no second submission.
            assertThat(service.submit(request("k-hb", "heartbeat too late", 20), "client-a").id())
                    .isEqualTo(submitted.id());
        } finally {
            dispatcher.release().countDown();
        }
    }

    /**
     * DOD-03 / REQ-06: manual {@code retry} of a retryable {@code FAILED} row and manual
     * {@code redrive} of a {@code DEAD_LETTERED} row are both refused at or after the bound with
     * the existing bounded conflict, and each row's snapshot, attempt, redrive count and lease
     * fields are byte-identical afterwards.
     */
    @Test
    @DisplayName("DOD-03: retry and redrive after the deadline are refused and mutate nothing")
    void shouldRefuseRetryAndRedriveAfterDeadline() {
        startService(2);
        dispatcher.failGenerations.add(1);
        ContactSubmissionResponse submitted = service.submit(
                request("k-retry", "retry too late", 20), "client-a");
        ContactSubmissionResponse failed = pollUntil(submitted.id(), ContactStatus.FAILED);
        assertThat(failed.currentAttempt().nextRetryAt()).isNotNull(); // retryable below budget

        clock.advance(20);
        Map<String, String> rowsBefore = submissionRowSnapshot();
        assertThatThrownBy(() -> service.retry(submitted.id()))
                .isInstanceOf(ContactTransitionConflictException.class)
                .hasMessageContaining("total-life deadline");
        assertThat(service.get(submitted.id())).isEqualTo(failed);
        assertThat(submissionRowSnapshot()).isEqualTo(rowsBefore);
        assertThat(activeSubmissionsOf(service, "client-a")).isEqualTo(0);

        // Dead-lettered before its bound: the redrive gate refuses it too, without consuming a
        // redrive or moving the attempt.
        startServiceWithRedrives(1, 2);
        dispatcher.failGenerations.add(1);
        ContactSubmissionResponse quarantined = service.submit(
                request("k-redrive", "redrive too late", 20), "client-a");
        ContactSubmissionResponse deadLettered =
                pollUntil(quarantined.id(), ContactStatus.DEAD_LETTERED);
        clock.advance(20);
        Map<String, String> deadRowsBefore = submissionRowSnapshot();
        assertThatThrownBy(() -> service.redrive(quarantined.id()))
                .isInstanceOf(ContactTransitionConflictException.class)
                .hasMessageContaining("total-life deadline");
        assertThat(service.get(quarantined.id())).isEqualTo(deadLettered);
        assertThat(submissionRowSnapshot()).isEqualTo(deadRowsBefore);
        assertThat(service.quarantineStatus().retainedSubmissionCount()).isEqualTo(1);
        assertThat(dispatcher.calls()).containsExactly(1);
    }

    /**
     * DOD-03 / REQ-06: the automatic retry scan admits nothing past the bound and quiesces the
     * stale schedule, so a due {@code nextRetryAt} that falls after {@code deadlineAt} never
     * becomes an attempt.
     */
    @Test
    @DisplayName("DOD-03: the automatic retry scan admits nothing past the deadline")
    void shouldNotScheduleAutomaticRetryPastDeadline() {
        startServiceWithBackoff(3, 60, 60); // a 60 s backoff inside a 90 s bound
        dispatcher.failGenerations.add(1);
        ContactSubmissionResponse submitted = service.submit(
                request("k-auto", "auto retry past bound", 90), "client-a");
        ContactSubmissionResponse failed = pollUntil(submitted.id(), ContactStatus.FAILED);
        Instant dueAt = failed.currentAttempt().nextRetryAt();
        assertThat(dueAt).isEqualTo(clock.instant().plusSeconds(60));

        // The backoff slot is not due yet, so the scan admits nothing.
        assertThat(service.retryDueSubmissions(clock.instant())).isEqualTo(0);
        clock.advance(90); // ...but the whole life bound elapsed before that slot
        assertThat(clock.instant()).isAfter(dueAt);

        assertThat(service.retryDueSubmissions(clock.instant())).isEqualTo(0);
        ContactSubmissionResponse quiesced = service.get(submitted.id());
        assertThat(quiesced.status()).isEqualTo(ContactStatus.FAILED);
        assertThat(quiesced.attempt()).isEqualTo(1);
        assertThat(quiesced.currentAttempt().nextRetryAt()).isNull();
        assertThat(quiesced.currentAttempt().error())
                .isEqualTo(ContactSubmissionService.CONTACT_DISPATCH_FAILED); // truthful, INV-D3
        assertThat(dispatcher.calls()).containsExactly(1);
        assertThat((Object) readField(service, "pendingAttempts")).isEqualTo(0);
    }

    /**
     * DOD-04 / REQ-03: the effective deadline is part of the fingerprint - the same key with the
     * same payload and the same bound replays the original snapshot with no second dispatch,
     * while a different bound conflicts before any row or quota change.
     */
    @Test
    @DisplayName("DOD-04: equal deadlines replay, a different deadline conflicts")
    void shouldFingerprintTheEffectiveDeadline() {
        startService(3);
        dispatcher.failGenerations.add(1);
        ContactSubmissionResponse first = service.submit(
                request("k-idem", "same payload", 60), "client-a");
        ContactSubmissionResponse failed = pollUntil(first.id(), ContactStatus.FAILED);
        assertThat(failed.deadlineAt()).isEqualTo(first.deadlineAt());

        // Same key + payload + deadline: the existing snapshot comes back, no second dispatch.
        ContactSubmissionResponse replay = service.submit(
                request("k-idem", "same payload", 60), "client-a");
        assertThat(replay.id()).isEqualTo(first.id());
        assertThat(replay.status()).isEqualTo(ContactStatus.FAILED);
        assertThat(replay.deadlineAt()).isEqualTo(first.deadlineAt());
        assertThat(dispatcher.calls()).containsExactly(1);
        assertThat(submissionRowSnapshot()).hasSize(1);
        assertThat((Object) readField(service, "pendingAttempts")).isEqualTo(0);

        // Same key + payload, different deadline: 409 before any row or quota change.
        Map<String, String> rowsBefore = submissionRowSnapshot();
        assertThatThrownBy(() -> service.submit(request("k-idem", "same payload", 30), "client-a"))
                .isInstanceOf(ContactIdempotencyConflictException.class);
        assertThat(submissionRowSnapshot()).isEqualTo(rowsBefore);
        assertThat((Object) readField(service, "pendingAttempts")).isEqualTo(0);
        assertThat(activeSubmissionsOf(service, "client-a")).isEqualTo(0);
        assertThat(dispatcher.calls()).containsExactly(1);
        // A request that falls back to the server default (0 = disabled, so no bound) conflicts too.
        assertThatThrownBy(() -> service.submit(request("k-idem", "same payload"), "client-a"))
                .isInstanceOf(ContactIdempotencyConflictException.class);
    }

    /**
     * DOD-05 / REQ-02: an omitted {@code deadlineSeconds} takes the configured server default
     * ({@code utiltools.contact.default-deadline-seconds}), the request value wins when supplied,
     * the default {@code 0} disables the bound, and an out-of-range default fails construction.
     */
    @Test
    @DisplayName("DOD-05: the server default deadline applies, is overridable, and is validated")
    void shouldApplyAndValidateTheServerDefaultDeadline() {
        startServiceWithDeadline(3, 45);
        Instant admittedAt = clock.instant();
        ContactSubmissionResponse byDefault = service.submit(
                request("k-default", "server default"), "client-a");
        assertThat(byDefault.deadlineAt()).isEqualTo(admittedAt.plusSeconds(45));
        pollUntil(byDefault.id(), ContactStatus.DELIVERED);

        // The request's own bound wins over the server default.
        ContactSubmissionResponse byRequest = service.submit(
                request("k-default-2", "request bound", 120), "client-a");
        assertThat(byRequest.deadlineAt()).isEqualTo(admittedAt.plusSeconds(120));
        pollUntil(byRequest.id(), ContactStatus.DELIVERED);

        // 0 disables the bound: no deadlineAt on the snapshot.
        startServiceWithDeadline(3, 0);
        ContactSubmissionResponse unbounded = service.submit(
                request("k-off", "no bound"), "client-a");
        assertThat(unbounded.deadlineAt()).isNull();
        pollUntil(unbounded.id(), ContactStatus.DELIVERED);

        // Out-of-range server defaults fail startup instead of silently mis-bounding.
        assertThatThrownBy(() -> startServiceWithDeadline(3, 3601))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("default-deadline-seconds");
        assertThatThrownBy(() -> startServiceWithDeadline(3, -1))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("default-deadline-seconds");
    }

    /**
     * REQ-03 / REQ-04 (this task): every admission path that already checks the process-wide gate
     * also honours a per-client gate. A new submit, a manual retry and a redrive for the gated
     * client all answer {@code CONTACT_DISPATCH_SUSPENDED} before any capacity, attempt, redrive,
     * idempotency or journal state moves; a due automatic retry is deferred without mutation; the
     * other client is still admitted and delivered; and after the gate is resumed the deferred
     * retry is admitted at its pushed slot. The gated client's already-terminal rows are never
     * rewritten by the gate moves themselves (REQ-04 drain-not-drop).
     */
    @Test
    @DisplayName("REQ-03/REQ-04: a per-client gate refuses submit, retry and redrive and defers the due scan until resume")
    void perClientGateRefusesSubmitRetryRedriveAndDeferredScanAdmitsAfterResume() {
        AuditJournalService journal = newJournal();
        startServiceForQuota(1, 8, 3, 20);
        service.setAuditJournal(journal);
        // Generations 1-3 fail while the two fixture rows are driven: the seed row's attempt 1 and
        // the three attempts of the DEAD_LETTERED row (attempt ceiling with maxAttempts=3). The
        // dispatcher is generation-keyed, so the failures are cleared once the fixture exists.
        dispatcher.failGenerations.addAll(Set.of(1, 2, 3));

        ContactSubmissionResponse seed = service.submit(request("k-gate-1", "first"), "client-a");
        ContactSubmissionResponse failed = pollUntil(seed.id(), ContactStatus.FAILED);
        assertThat(failed.attempt()).isEqualTo(1);
        assertThat(failed.currentAttempt().nextRetryAt()).isNotNull();

        ContactSubmissionResponse doomed = service.submit(request("k-gate-2", "second"), "client-a");
        pollUntil(doomed.id(), ContactStatus.FAILED);
        service.retry(doomed.id());
        pollUntil(doomed.id(), ContactStatus.FAILED);
        service.retry(doomed.id());
        ContactSubmissionResponse deadLettered = pollUntil(doomed.id(), ContactStatus.DEAD_LETTERED);
        assertThat(deadLettered.attempt()).isEqualTo(3);
        // Everything from here on dispatches successfully: client-b's admission and the seed
        // row's resumed automatic retry.
        dispatcher.failGenerations.clear();

        // REQ-01 / REQ-02: the gate opens from the seed selector under registryLock and reports the
        // opaque suspension id, the selector, the opening instant and the reason.
        ContactClientDispatchGateResponse gate =
                service.suspendClientDispatch(seed.id(), "noisy client");
        assertThat(gate.suspended()).isTrue();
        assertThat(gate.suspensionId()).isNotBlank();
        assertThat(gate.submissionId()).isEqualTo(seed.id());
        assertThat(gate.suspendedAt()).isEqualTo(clock.instant());
        assertThat(gate.reason()).isEqualTo("noisy client");

        // REQ-04: the gate fences one client only - client-b is admitted and delivered as before.
        ContactSubmissionResponse other =
                service.submit(request("k-gate-b", "hello from b"), "client-b");
        assertThat(pollUntil(other.id(), ContactStatus.DELIVERED).attempt()).isEqualTo(1);

        Map<String, String> rowsBefore = submissionRowSnapshot();
        Map<String, String> idempotencyBefore = new LinkedHashMap<>(idempotencyIndex());
        Object pendingBefore = readField(service, "pendingAttempts");
        int activeBefore = activeSubmissionsOf(service, "client-a");
        int journalBefore = journal.size();
        List<Integer> callsBefore = dispatcher.calls();

        // REQ-03: submit, retry and redrive are refused before any state is written.
        assertThatThrownBy(() -> service.submit(request("k-gate-3", "third"), "client-a"))
                .isInstanceOf(ContactDispatchSuspendedException.class)
                .hasMessageContaining("suspended");
        assertThatThrownBy(() -> service.retry(seed.id()))
                .isInstanceOf(ContactDispatchSuspendedException.class);
        assertThatThrownBy(() -> service.redrive(doomed.id()))
                .isInstanceOf(ContactDispatchSuspendedException.class);

        assertThat(submissionRowSnapshot()).isEqualTo(rowsBefore);
        assertThat(idempotencyIndex()).isEqualTo(idempotencyBefore);
        assertThat((Object) readField(service, "pendingAttempts")).isEqualTo(pendingBefore);
        assertThat(activeSubmissionsOf(service, "client-a")).isEqualTo(activeBefore);
        assertThat(journal.size()).isEqualTo(journalBefore);
        assertThat(dispatcher.calls()).isEqualTo(callsBefore);

        // REQ-03: a due automatic retry is deferred, not dropped - the row keeps its status,
        // attempt and error, only its schedule moves to the next backoff slot, and neither a
        // journal entry nor a dispatch happens.
        clock.advance(2L); // past the seed row's nextRetryAt (t0 + 1 s backoff base)
        Instant scanNow = clock.instant();
        assertThat(service.retryDueSubmissions(scanNow)).isZero();
        ContactSubmissionResponse deferred = service.get(seed.id());
        assertThat(deferred.status()).isEqualTo(ContactStatus.FAILED);
        assertThat(deferred.attempt()).isEqualTo(1);
        assertThat(deferred.currentAttempt().error()).isEqualTo(failed.currentAttempt().error());
        assertThat(deferred.currentAttempt().nextRetryAt()).isAfter(scanNow);
        assertThat(journal.size()).isEqualTo(journalBefore);
        assertThat(dispatcher.calls()).isEqualTo(callsBefore);
        assertThat((Object) readField(service, "pendingAttempts")).isEqualTo(pendingBefore);
        assertThat(activeSubmissionsOf(service, "client-a")).isEqualTo(activeBefore);

        // REQ-02 / REQ-03: after resume the deferred retry is admitted at the pushed slot.
        clock.advance(10L);
        assertThat(service.resumeClientDispatch(gate.suspensionId()).suspended()).isFalse();
        assertThat(service.clientDispatchGates()).isEmpty();
        assertThat(service.retryDueSubmissions(clock.instant())).isEqualTo(1);
        ContactSubmissionResponse admitted = pollUntil(seed.id(), ContactStatus.DELIVERED);
        assertThat(admitted.attempt()).isEqualTo(2);
        assertThat(journal.size()).isGreaterThan(journalBefore);
        assertThat(service.get(doomed.id()).status()).isEqualTo(ContactStatus.DEAD_LETTERED);
        assertThat(service.get(doomed.id())).isEqualTo(deadLettered);
    }

    private ContactSubmissionResponse pollUntil(String id,
            java.util.function.Predicate<ContactStatus> match) {
        long deadline = System.currentTimeMillis() + 5_000;
        ContactSubmissionResponse snapshot;
        while (true) {
            snapshot = service.get(id);
            if (match.test(snapshot.status())) {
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

    private ContactSubmissionResponse pollUntil(String id, ContactStatus status) {
        return pollUntil(id, candidate -> candidate == status);
    }

    /** Polls an arbitrary condition on the same 5s budget as {@link #pollUntil(String, ContactStatus)}. */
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

    /**
     * DOD-06 / REQ-03 / REQ-05: the contact projection reports the configured budget, the
     * DEAD_LETTERED population, the subset whose redrive budget is spent, the in-flight count and the
     * dispatch gate for a hand-built registry - and mutates neither a row nor {@code pendingAttempts}.
     */
    @Test
    @DisplayName("quarantineStatus - projects maxRedrives and the DEAD_LETTERED / redrive-exhausted / pending counts")
    void quarantineStatusCountsDeadLetteredAndRedriveExhausted() throws Exception {
        startServiceWithRedrives(3, 2);
        putSubmissionRow("sub-exhausted", ContactStatus.DEAD_LETTERED, 2, 3);
        putSubmissionRow("sub-quarantined", ContactStatus.DEAD_LETTERED, 1, 3);
        putSubmissionRow("sub-queued", ContactStatus.QUEUED, 0, 1);
        putSubmissionRow("sub-dispatching", ContactStatus.DISPATCHING, 0, 1);
        putSubmissionRow("sub-delivered", ContactStatus.DELIVERED, 0, 1);

        Map<String, String> before = submissionRowSnapshot();
        ContactQuarantineStatusResponse projection = service.quarantineStatus();

        assertThat(projection.maxRedrives()).isEqualTo(2);
        assertThat(projection.deadLetteredCount()).isEqualTo(2);
        assertThat(projection.redriveExhaustedCount()).isEqualTo(1);
        assertThat(projection.pendingCount()).isEqualTo(2);
        assertThat(projection.pendingDispatchGate()).isEqualTo(2);
        assertThat(projection.retainedSubmissionCount()).isEqualTo(5);
        // Pure read: the same projection again, and nothing in the registry or the gate moved.
        assertThat(service.quarantineStatus()).isEqualTo(projection);
        assertThat(submissionRowSnapshot()).isEqualTo(before);
        Object pendingAttempts = readField(service, "pendingAttempts");
        assertThat(pendingAttempts).isEqualTo(0);
    }

    /**
     * DOD-06 / REQ-03: polling the projection opens no CONTACT_SUBMIT journal entry and leaves
     * {@code pendingAttempts} where the workflow left it (INV-QS-C2), so a quiescent registry reports
     * no pending row while {@code pendingDispatchGate} still reports the static
     * {@code workerCount + queueCapacity} capacity.
     */
    @Test
    @DisplayName("quarantineStatus - opens no CONTACT_SUBMIT journal entry and leaves pendingAttempts untouched")
    void quarantineStatusIsAPureReadAndJournalsNothing() {
        AuditJournalService journal = newJournal();
        startServiceWithRedrives(3, 2);
        service.setAuditJournal(journal);
        ContactSubmissionResponse submitted = service.submit(request("quarantine-status-key", "hello there"));
        pollUntil(submitted.id(), ContactStatus.DELIVERED);

        int entriesBefore = journal.size();
        Map<String, String> rowsBefore = submissionRowSnapshot();
        ContactQuarantineStatusResponse first = service.quarantineStatus();
        ContactQuarantineStatusResponse second = service.quarantineStatus();

        assertThat(entriesBefore).isPositive();
        assertThat(journal.size()).isEqualTo(entriesBefore);
        assertThat(submissionRowSnapshot()).isEqualTo(rowsBefore);
        assertThat(second).isEqualTo(first);
        Object pendingAttempts = readField(service, "pendingAttempts");
        assertThat(pendingAttempts).isEqualTo(0);
        assertThat(first.pendingCount()).isZero();
        assertThat(first.pendingDispatchGate()).isEqualTo(2);
        assertThat(first.deadLetteredCount()).isZero();
        assertThat(first.retainedSubmissionCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("quarantineStatus - blocks while registryLock is held and answers once it is released")
    void quarantineStatusBlocksUntilRegistryLockIsReleased() throws Exception {
        AuditJournalService journal = newJournal();
        startServiceWithRedrives(3, 2);
        service.setAuditJournal(journal);

        Object registryLock = readField(service, "registryLock");
        ExecutorService caller = Executors.newSingleThreadExecutor();
        try {
            Future<ContactQuarantineStatusResponse> call;
            synchronized (registryLock) {
                call = caller.submit(service::quarantineStatus);
                assertThatThrownBy(() -> call.get(250, TimeUnit.MILLISECONDS))
                        .isInstanceOf(TimeoutException.class);
                assertThat(call.isDone()).isFalse();
            }
            ContactQuarantineStatusResponse projection = call.get(10, TimeUnit.SECONDS);
            assertThat(projection.maxRedrives()).isEqualTo(2);
            assertThat(projection.retainedSubmissionCount()).isZero();
            assertThat(journal.size()).isZero();
        } finally {
            caller.shutdownNow();
        }
    }

    /**
     * Hand-builds one registry row so a projection test does not have to drive the workflow: no lane
     * task is enqueued and no journal entry is opened, so only the projection reads the row.
     */
    private void putSubmissionRow(String id, ContactStatus status, int redrives, int attempt)
            throws Exception {
        Class<?> rowType = Class.forName(ContactSubmissionService.class.getName() + "$MutableSubmission");
        Constructor<?> constructor = rowType.getDeclaredConstructor(String.class, String.class,
                String.class, String.class, String.class, String.class, Instant.class, long.class,
                int.class, Instant.class);
        constructor.setAccessible(true);
        Object row = constructor.newInstance(id, "Ada Lovelace", "ada@example.com", "hello there",
                null, "fp-" + id, clock.instant(), 0L, 3, null);
        setField(row, "status", status);
        setField(row, "redrives", redrives);
        setField(row, "attempt", attempt);
        if (status == ContactStatus.DEAD_LETTERED) {
            setField(row, "error", ContactSubmissionService.CONTACT_DISPATCH_FAILED);
        }
        submissionRegistry().put(id, row);
    }

    /** The live {@code submissions} registry, seen as raw rows so a test can snapshot it. */
    private Map<String, Object> submissionRegistry() {
        return readField(service, "submissions");
    }

    /**
     * The live {@code idempotencyIndex}, projected to (caller-supplied key -> submission id), so a
     * purge test can assert the key really was released.
     *
     * <p>UTILTOOLS-244: the live index is keyed by the composite {@code (client, key)} pair; every
     * caller of this helper is single-client, so dropping the client component is lossless.
     */
    private Map<String, String> idempotencyIndex() {
        Map<ContactSubmissionService.ClientScopedKey, String> index =
                readField(service, "idempotencyIndex");
        Map<String, String> byKey = new LinkedHashMap<>();
        index.forEach((scoped, submissionId) -> byKey.put(scoped.idempotencyKey(), submissionId));
        return byKey;
    }

    /** Every row's observable state, so a purity assertion is a single map comparison. */
    private Map<String, String> submissionRowSnapshot() {
        Map<String, String> rows = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : submissionRegistry().entrySet()) {
            Object row = entry.getValue();
            rows.put(entry.getKey(), readField(row, "status") + "|" + readField(row, "redrives")
                    + "|" + readField(row, "attempt") + "|" + readField(row, "error")
                    + "|" + readField(row, "maxAttempts")
                    + "|" + readField(row, "executionLeaseExpiresAt")
                    + "|" + readField(row, "lastHeartbeatAt")
                    + "|" + readField(row, "nextRetryAt"));
        }
        return rows;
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

    /** White-box write used only to reach a transient registry state (QUEUED) from a test. */
    private static void setField(Object target, String name, Object value) {
        try {
            Field field = target.getClass().getDeclaredField(name);
            field.setAccessible(true);
            field.set(target, value);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static AuditJournalService newJournal() {
        return new AuditJournalService(new ObjectMapper(), 5_000, 10_000_000, 60L);
    }

    @Test
    @DisplayName("DOD-02: a failed dispatch ends FAILED with the bounded code, preserves the payload, and retry starts attempt+1")
    void failedDispatchPreservesPayloadAndRetryStartsNextAttempt() {
        startService(3);
        dispatcher.failGenerations.add(1);
        ContactSubmissionResponse submitted = service.submit(request(null, "hello there"));
        assertThat(submitted.status()).isIn(ContactStatus.QUEUED, ContactStatus.DISPATCHING,
                ContactStatus.DELIVERED, ContactStatus.FAILED);

        ContactSubmissionResponse failed = pollUntil(submitted.id(), ContactStatus.FAILED);
        assertThat(failed.attempt()).isEqualTo(1);
        assertThat(failed.message()).isEqualTo("hello there");
        assertThat(failed.currentAttempt().error())
                .isEqualTo(ContactSubmissionService.CONTACT_DISPATCH_FAILED);

        ContactSubmissionResponse retrying = service.retry(submitted.id());
        assertThat(retrying.attempt()).isEqualTo(2);
        assertThat(retrying.message()).isEqualTo("hello there");
        ContactSubmissionResponse delivered = pollUntil(retrying.id(), ContactStatus.DELIVERED);
        assertThat(delivered.attempt()).isEqualTo(2);
        // the dispatcher was driven for generation 2: the retried attempt.
        assertThat(dispatcher.calls()).contains(2);
        assertThat(delivered.currentAttempt().error()).isNull();
    }

    @Test
    @DisplayName("DOD-04: the lease reaper terminalizes an expired DISPATCHING attempt and a late worker from it cannot overwrite the newer attempt")
    void reaperTerminalizesStaleAttemptAndFencesLateWorker() throws Exception {
        startService(3);
        dispatcher.holdGenerations.add(1);
        ContactSubmissionResponse submitted = service.submit(request(null, "stalled"));
        pollUntil(submitted.id(), ContactStatus.DISPATCHING);

        clock.advance(LEASE_SECONDS + 1L);
        assertThat(service.reapStaleDispatching()).isEqualTo(1);
        ContactSubmissionResponse reaped = service.get(submitted.id());
        assertThat(reaped.status()).isEqualTo(ContactStatus.FAILED);
        assertThat(reaped.currentAttempt().error())
                .isEqualTo(ContactSubmissionService.CONTACT_DELIVERY_LEASE_EXPIRED);
        Instant reapedCompletedAt = reaped.currentAttempt().completedAt();
        assertThat(reapedCompletedAt).isEqualTo(clock.instant());

        // Attempt 2 is admitted at reservation time and its own lane is held: DISPATCHING even
        // though generation 1's late return is still fenced out, with the lease re-stamped.
        dispatcher.holdGenerations.add(2);
        ContactSubmissionResponse retrying = service.retry(submitted.id());
        assertThat(retrying.attempt()).isEqualTo(2);
        assertThat(retrying.status()).isEqualTo(ContactStatus.DISPATCHING);
        Instant startedAt2 = retrying.currentAttempt().startedAt();

        // The held generation-1 worker now returns: its completion must be fenced out, and
        // attempt 2 then completes on the freed worker.
        dispatcher.release().countDown();
        ContactSubmissionResponse delivered = pollUntil(retrying.id(), ContactStatus.DELIVERED);
        Instant deliveredAt = delivered.currentAttempt().completedAt();

        ContactSubmissionResponse intact = service.get(submitted.id());
        assertThat(intact.status()).isEqualTo(ContactStatus.DELIVERED);
        assertThat(intact.attempt()).isEqualTo(2);
        assertThat(intact.currentAttempt().completedAt()).isEqualTo(deliveredAt);
        assertThat(intact.currentAttempt().startedAt()).isEqualTo(startedAt2);
        assertThat(intact.currentAttempt().error()).isNull();
        assertThat(service.reapStaleDispatching()).isZero();
    }

    @Test
    @DisplayName("DOD-03: an idempotent duplicate returns the same id without a second dispatch")
    void idempotentDuplicateReturnsSameSubmission() {
        startService(3);
        ContactSubmissionResponse first = service.submit(request("k-key", "same payload"));
        pollUntil(first.id(), ContactStatus.DELIVERED);
        int dispatches = dispatcher.calls().size();
        assertThat(dispatches).isEqualTo(1);

        ContactSubmissionResponse duplicate = service.submit(request("k-key", "same payload"));
        assertThat(duplicate.id()).isEqualTo(first.id());
        assertThat(dispatcher.calls()).hasSize(dispatches);
        // INV-13: a duplicate never consumes a retry.
        assertThat(duplicate.attempt()).isEqualTo(1);
        assertThat(duplicate.status()).isEqualTo(ContactStatus.DELIVERED);
    }

    @Test
    @DisplayName("DOD-03: the same key with a different payload answers CONTACT_IDEMPOTENCY_CONFLICT and leaves the original untouched")
    void conflictingPayloadKeepsOriginalSubmission() {
        startService(3);
        ContactSubmissionResponse original = service.submit(request("k-conflict", "original text"));
        pollUntil(original.id(), ContactStatus.DELIVERED);
        int dispatches = dispatcher.calls().size();

        assertThatThrownBy(() -> service.submit(request("k-conflict", "different text")))
                .isInstanceOf(ContactIdempotencyConflictException.class)
                .satisfies(ex -> {
                    ContactIdempotencyConflictException conflict =
                            (ContactIdempotencyConflictException) ex;
                    assertThat(conflict.idempotencyKey()).isEqualTo("k-conflict");
                    assertThat(conflict.existingSubmissionId()).isEqualTo(original.id());
                });

        assertThat(service.get(original.id()).message()).isEqualTo("original text");
        assertThat(dispatcher.calls()).hasSize(dispatches);
    }

    @Test
    @DisplayName("DOD-03: a saturated bounded pool answers CONTACT_QUEUE_FULL and rolls back atomically")
    void queueFullLeavesNoResidue() throws Exception {
        startService(3);
        dispatcher.holdAll = true; // every attempt occupies its slot until released
        ContactSubmissionResponse a = service.submit(request(null, "first"));
        // Same deterministic-saturation guard: only once the worker has picked up `a`'s task
        // (one dispatcher call recorded) is the single queue slot free, so `b` fills it for
        // sure instead of racing the worker and hitting the AbortPolicy under load.
        awaitCondition(() -> dispatcher.calls().size() >= 1);
        ContactSubmissionResponse b = service.submit(request(null, "second"));
        pollUntil(a.id(), ContactStatus.DISPATCHING);
        pollUntil(b.id(), ContactStatus.DISPATCHING);

        // workerCount + queueCapacity == 2 slots: the third admission must 429.
        assertThatThrownBy(() -> service.submit(request("k-new", "third")))
                .isInstanceOf(ContactQueueFullException.class);

        // INV-C4: no row, no idempotency mapping, no pending reservation behind the 429.
        Map<String, ?> submissions = readField(service, "submissions");
        Map<String, String> index = readField(service, "idempotencyIndex");
        assertThat(submissions).hasSize(2);
        assertThat(submissions.keySet()).containsExactlyInAnyOrder(a.id(), b.id());
        assertThat(index).doesNotContainKey("k-new");
        assertThat((Object) readField(service, "pendingAttempts")).isEqualTo(2);
    }

    @Test
    @DisplayName("DOD-03/INV-03: retry from a non-FAILED state answers CONTACT_TRANSITION_CONFLICT without mutation")
    void illegalTransitionLeavesSnapshotUntouched() throws Exception {
        startService(3);
        dispatcher.holdGenerations.add(1);
        ContactSubmissionResponse dispatched = service.submit(request(null, "still going"));
        pollUntil(dispatched.id(), ContactStatus.DISPATCHING);
        // Admission stamps DISPATCHING at reservation time, before the worker thread reaches
        // the dispatch seam — wait on the call itself, not the status.
        long deadline = System.currentTimeMillis() + 5_000;
        while (dispatcher.calls().isEmpty() && System.currentTimeMillis() < deadline) {
            Thread.sleep(25);
        }
        int dispatches = dispatcher.calls().size();
        assertThat(dispatches).isOne();

        assertThatThrownBy(() -> service.retry(dispatched.id()))
                .isInstanceOf(ContactTransitionConflictException.class)
                .satisfies(ex -> {
                    ContactTransitionConflictException conflict =
                            (ContactTransitionConflictException) ex;
                    assertThat(conflict.submissionId()).isEqualTo(dispatched.id());
                    assertThat(conflict.status()).isEqualTo(ContactStatus.DISPATCHING);
                    assertThat(conflict.attempt()).isEqualTo(1);
                    assertThat(conflict.maxAttempts()).isEqualTo(3);
                    assertThat(conflict.reason()).contains("FAILED");
                });

        ContactSubmissionResponse intact = service.get(dispatched.id());
        assertThat(intact.status()).isEqualTo(ContactStatus.DISPATCHING);
        assertThat(intact.attempt()).isEqualTo(1);
        assertThat(dispatcher.calls()).hasSize(dispatches);
    }

    @Test
    @DisplayName("INV-04/REQ-01: a budget-exhausted failure is DEAD_LETTERED, so retry answers CONTACT_TRANSITION_CONFLICT")
    void exhaustedBudgetRefusesRetry() {
        startService(1);
        dispatcher.failGenerations.add(1);
        ContactSubmissionResponse failed = pollUntil(
                service.submit(request(null, "doomed")).id(), ContactStatus.DEAD_LETTERED);
        assertThat(failed.attempt()).isEqualTo(1);

        assertThatThrownBy(() -> service.retry(failed.id()))
                .isInstanceOf(ContactTransitionConflictException.class)
                .satisfies(ex -> {
                    ContactTransitionConflictException conflict =
                            (ContactTransitionConflictException) ex;
                    assertThat(conflict.status()).isEqualTo(ContactStatus.DEAD_LETTERED);
                    assertThat(conflict.reason()).contains("FAILED");
                });
        assertThat(service.get(failed.id()).attempt()).isEqualTo(1);
        assertThat(service.get(failed.id()).status()).isEqualTo(ContactStatus.DEAD_LETTERED);
    }

    @Test
    @DisplayName("REQ-06/DOD-01: a due scan dispatches exactly one new generation, never before nextRetryAt, and repeats admit nothing")
    void dueScanDispatchesExactlyOneGeneration() {
        startServiceWithBackoff(3, 2, 8);
        dispatcher.failGenerations.add(1);
        Instant t0 = clock.instant();
        ContactSubmissionResponse submitted = service.submit(request(null, "auto retry"));
        ContactSubmissionResponse failed = pollUntil(submitted.id(), ContactStatus.FAILED);
        assertThat(failed.currentAttempt().nextRetryAt()).isEqualTo(t0.plusSeconds(2));

        // DOD-02: the scan admits nothing while the schedule is in the future.
        assertThat(service.retryDueSubmissions(clock.instant())).isZero();
        assertThat(dispatcher.calls()).containsExactly(1);

        // DOD-02: exactly one dispatch when due; a repeated scan at the same instant adds none.
        clock.advance(2L);
        assertThat(service.retryDueSubmissions(clock.instant())).isEqualTo(1);
        pollUntil(submitted.id(), ContactStatus.DELIVERED);
        assertThat(dispatcher.calls()).containsExactly(1, 2);
        assertThat(service.retryDueSubmissions(clock.instant())).isZero();
    }

    @Test
    @DisplayName("REQ-06/DOD-03: automatic backoff grows base, base*2, base*4 up to the configured cap")
    void backoffGrowsExponentiallyUpToCap() {
        startServiceWithBackoff(4, 2, 3);
        dispatcher.failGenerations.add(1);
        dispatcher.failGenerations.add(2);
        dispatcher.failGenerations.add(3);
        Instant t0 = clock.instant();
        ContactSubmissionResponse submitted = service.submit(request(null, "capped"));
        pollUntil(submitted.id(), ContactStatus.FAILED); // wait for the terminal handler

        clock.advance(2L); // due at t0 + 2s (base)
        assertThat(service.retryDueSubmissions(clock.instant())).isEqualTo(1);
        pollUntil(submitted.id(), ContactStatus.FAILED);
        assertThat(service.get(submitted.id()).currentAttempt().nextRetryAt()).isEqualTo(t0.plusSeconds(5));

        clock.advance(3L); // due at t0 + 5s (base*2 clamped to the 3s cap)
        assertThat(service.retryDueSubmissions(clock.instant())).isEqualTo(1);
        pollUntil(submitted.id(), ContactStatus.FAILED);
        assertThat(service.get(submitted.id()).currentAttempt().nextRetryAt()).isEqualTo(t0.plusSeconds(8));

        clock.advance(3L); // still capped
        assertThat(service.retryDueSubmissions(clock.instant())).isEqualTo(1);
        ContactSubmissionResponse delivered = pollUntil(submitted.id(), ContactStatus.DELIVERED);
        assertThat(delivered.attempt()).isEqualTo(4);
        assertThat(dispatcher.calls()).containsExactly(1, 2, 3, 4);
    }

    @Test
    @DisplayName("REQ-06/DOD-03: at the attempt ceiling no schedule is set and the scan never dispatches")
    void noDispatchAtAttemptCeiling() {
        startServiceWithBackoff(3, 2, 8);
        dispatcher.failGenerations.add(1);
        dispatcher.failGenerations.add(2);
        dispatcher.failGenerations.add(3);
        ContactSubmissionResponse submitted = service.submit(request(null, "doomed auto"));
        ContactSubmissionResponse failed1 = pollUntil(submitted.id(), ContactStatus.FAILED);
        assertThat(failed1.currentAttempt().nextRetryAt()).isNotNull();

        clock.advance(2L);
        assertThat(service.retryDueSubmissions(clock.instant())).isEqualTo(1);
        pollUntil(submitted.id(), ContactStatus.FAILED);

        clock.advance(4L);
        assertThat(service.retryDueSubmissions(clock.instant())).isEqualTo(1);
        // REQ-02: the attempt budget is exhausted, so the third failure is quarantined with no
        // automatic schedule left for the scanner to pick up.
        ContactSubmissionResponse failed3 = pollUntil(submitted.id(), ContactStatus.DEAD_LETTERED);
        assertThat(failed3.attempt()).isEqualTo(3);
        assertThat(failed3.currentAttempt().nextRetryAt()).isNull();
        assertThat(failed3.currentAttempt().status()).isEqualTo(ContactStatus.DEAD_LETTERED);

        clock.advance(60L);
        assertThat(service.retryDueSubmissions(clock.instant())).isZero();
        assertThat(dispatcher.calls()).containsExactly(1, 2, 3);
    }

    @Test
    @DisplayName("REQ-06/DOD-04: a manual retry before the schedule clears it, and the due scan admits no second attempt")
    void manualRetryBeforeScheduleWinsWithoutDoubleDispatch() {
        startServiceWithBackoff(3, 2, 8);
        dispatcher.failGenerations.add(1);
        ContactSubmissionResponse submitted = service.submit(request(null, "raced"));
        ContactSubmissionResponse failed = pollUntil(submitted.id(), ContactStatus.FAILED);
        Instant scheduled = failed.currentAttempt().nextRetryAt();
        assertThat(scheduled).isNotNull();

        // DOD-04: the manual retry clears the pending schedule before admission.
        clock.advance(2L);
        ContactSubmissionResponse retried = service.retry(submitted.id());
        assertThat(retried.attempt()).isEqualTo(2);
        assertThat(service.get(submitted.id()).currentAttempt().nextRetryAt()).isNull();
        pollUntil(submitted.id(), ContactStatus.DELIVERED);

        // The scan that would have due-admitted generation 2 now finds nothing to admit.
        assertThat(service.retryDueSubmissions(clock.instant())).isZero();
        assertThat(dispatcher.calls()).containsExactly(1, 2);
    }

    @Test
    @DisplayName("REQ-04/DOD-05: a saturated pool preserves the FAILED row and a later scan succeeds once capacity frees")
    void saturatedPoolPreservesFailedRowAndRetriesLater() throws Exception {
        startServiceWithBackoff(3, 2, 8);
        dispatcher.failGenerations.add(1);
        Instant t0 = clock.instant();
        ContactSubmissionResponse x = service.submit(request(null, "queued for later"));
        ContactSubmissionResponse failed = pollUntil(x.id(), ContactStatus.FAILED);
        assertThat(failed.currentAttempt().nextRetryAt()).isEqualTo(t0.plusSeconds(2));

        // Saturate the pool: both slots busy with held attempts.
        dispatcher.failGenerations.clear();
        dispatcher.holdAll = true;
        ContactSubmissionResponse a = service.submit(request(null, "hold one"));
        // Synchronize saturation deterministically: `x`'s failed attempt 1 already recorded one
        // dispatcher call, so two calls mean the worker picked up `a`'s task and the single
        // queue slot is free — `b` fills it for sure instead of racing the worker and hitting
        // the AbortPolicy under load.
        awaitCondition(() -> dispatcher.calls().size() >= 2);
        ContactSubmissionResponse b = service.submit(request(null, "hold two"));
        pollUntil(a.id(), ContactStatus.DISPATCHING);
        pollUntil(b.id(), ContactStatus.DISPATCHING);

        clock.advance(2L);
        // The scan cannot reserve capacity: the row stays FAILED with attempt and error intact
        // and its schedule pushed to the next backoff slot.
        assertThat(service.retryDueSubmissions(clock.instant())).isZero();
        ContactSubmissionResponse preserved = service.get(x.id());
        assertThat(preserved.status()).isEqualTo(ContactStatus.FAILED);
        assertThat(preserved.attempt()).isEqualTo(1);
        assertThat(preserved.currentAttempt().error())
                .isEqualTo(ContactSubmissionService.CONTACT_DISPATCH_FAILED);
        assertThat(preserved.currentAttempt().nextRetryAt()).isEqualTo(t0.plusSeconds(4));
        assertThat((Object) readField(service, "pendingAttempts")).isEqualTo(2);

        // Free a slot: the scan that pushed the schedule now finds it due and admits the
        // pending automatic retry.
        dispatcher.release().countDown();
        pollUntil(a.id(), ContactStatus.DELIVERED);
        pollUntil(b.id(), ContactStatus.DELIVERED);
        clock.advance(2L); // due at the pushed slot t0 + 4s
        assertThat(service.retryDueSubmissions(clock.instant())).isEqualTo(1);
        pollUntil(x.id(), ContactStatus.DELIVERED);
        assertThat(service.get(x.id()).attempt()).isEqualTo(2);
        assertThat(dispatcher.calls()).contains(2);
    }

    @Test
    @DisplayName("REQ-08: every started attempt gets exactly one journal entry, closed exactly once")
    void journalEntriesCloseExactlyOncePerAttempt() throws Exception {
        AuditJournalService journal =
                new AuditJournalService(new ObjectMapper(), 5_000, 10_000_000, 60L);
        startService(2);
        service.setAuditJournal(journal);
        dispatcher.holdGenerations.add(1);
        ContactSubmissionResponse submitted = service.submit(request(null, "audit me"));
        pollUntil(submitted.id(), ContactStatus.DISPATCHING);
        String entry1 = service.get(submitted.id()).currentAttempt().auditEntryId();
        assertThat(entry1).isNotBlank();

        clock.advance(LEASE_SECONDS + 1L);
        assertThat(service.reapStaleDispatching()).isEqualTo(1);
        AuditEntry closed1 = journal.find(entry1).orElseThrow();
        assertThat(closed1.state()).isEqualTo(JournalState.FAILED);
        assertThat(closed1.errorCode())
                .isEqualTo(ContactSubmissionService.CONTACT_DELIVERY_LEASE_EXPIRED);
        assertThat(service.get(submitted.id()).currentAttempt().auditEntryId()).isNull();

        // Retry as attempt 2: admitted DISPATCHING, then the freed worker delivers it.
        service.retry(submitted.id());
        dispatcher.release().countDown();
        pollUntil(submitted.id(), ContactStatus.DELIVERED);
        assertThat(service.get(submitted.id()).currentAttempt().auditEntryId()).isNull();
        AuditEntry succeeded2 = journal.list(10, JournalState.SUCCEEDED).stream()
                .filter(entry -> entry.id().equals(entry1)).findAny().orElse(null);
        assertThat(succeeded2).isNull(); // attempt 1's entry is FAILED, not SUCCEEDED
        assertThat(journal.list(10, JournalState.SUCCEEDED)).hasSize(1);
        assertThat(journal.list(10, JournalState.FAILED)).hasSize(1);
        assertThat(journal.list(10, JournalState.PENDING)).isEmpty();
    }

    /**
     * REQ-01/REQ-02/REQ-03 (DOD-01/03): a queued attempt is cancelled before its worker enters
     * the dispatcher; the repeat cancel is idempotent with exactly-once journal closure; the
     * late worker that later dequeues the task is fenced out and never touches the dispatcher
     * or the counters.
     */
    @Test
    @DisplayName("DOD-01/03: pre-dispatch cancel terminalizes CANCELLED, closes the journal once, and fences the late worker")
    void preDispatchCancelFencesLateWorker() throws Exception {
        AuditJournalService journal =
                new AuditJournalService(new ObjectMapper(), 5_000, 10_000_000, 60L);
        startService(2);
        service.setAuditJournal(journal);
        dispatcher.holdGenerations.add(1); // the lone worker holds generation 1
        ContactSubmissionResponse a = service.submit(request(null, "worker holder"));
        pollUntil(a.id(), ContactStatus.DISPATCHING);
        awaitCondition(() -> dispatcher.calls().size() >= 1);

        // `b` is admitted while the worker is held: it sits in the executor queue, stamped
        // DISPATCHING at reservation but not yet inside the dispatcher (fence not passed).
        ContactSubmissionResponse b = service.submit(request(null, "withdraw me"));
        pollUntil(b.id(), ContactStatus.DISPATCHING);
        String bEntry = service.get(b.id()).currentAttempt().auditEntryId();
        assertThat(bEntry).isNotBlank();
        assertThat((Object) readField(service, "pendingAttempts")).isEqualTo(2);

        // The cancellation wins the fence race: terminal CANCELLED, code stamped, schedule
        // cleared, and the pending slot released exactly once (2 -> 1).
        ContactSubmissionResponse cancelled = service.cancel(b.id());
        assertThat(cancelled.status()).isEqualTo(ContactStatus.CANCELLED);
        assertThat(cancelled.currentAttempt().error())
                .isEqualTo(ContactSubmissionService.CONTACT_SUBMISSION_CANCELLED);
        assertThat(cancelled.currentAttempt().nextRetryAt()).isNull();
        assertThat(cancelled.currentAttempt().completedAt()).isEqualTo(clock.instant());
        assertThat(cancelled.message()).isEqualTo("withdraw me");
        assertThat((Object) readField(service, "pendingAttempts")).isEqualTo(1);
        AuditEntry closed = journal.find(bEntry).orElseThrow();
        assertThat(closed.state()).isEqualTo(JournalState.FAILED);
        assertThat(closed.errorCode())
                .isEqualTo(ContactSubmissionService.CONTACT_SUBMISSION_CANCELLED);
        assertThat(service.get(b.id()).currentAttempt().auditEntryId()).isNull();

        // Repeat cancel: idempotent 200 with the same snapshot and zero further writes —
        // exactly one journal entry exists for `b`, still in its closed state.
        ContactSubmissionResponse repeat = service.cancel(b.id());
        assertThat(repeat.status()).isEqualTo(ContactStatus.CANCELLED);
        assertThat(repeat.currentAttempt().error())
                .isEqualTo(ContactSubmissionService.CONTACT_SUBMISSION_CANCELLED);
        assertThat(journal.find(bEntry).orElseThrow().state()).isEqualTo(JournalState.FAILED);
        long matchingFailed = journal.list(10, JournalState.FAILED).stream()
                .filter(entry -> entry.id().equals(bEntry))
                .count();
        assertThat(matchingFailed).isOne();

        // Release the worker: `a` delivers; the late `b` task is dequeued and fenced out.
        dispatcher.release().countDown();
        pollUntil(a.id(), ContactStatus.DELIVERED);
        ThreadPoolExecutor pool = readField(service, "executor");
        awaitCondition(pool.getQueue()::isEmpty); // `b`'s late task was consumed and dropped
        assertThat(dispatcher.calls()).containsExactly(1); // never driven for `b`
        assertThat(service.get(b.id()).status()).isEqualTo(ContactStatus.CANCELLED);
        assertThat((Object) readField(service, "pendingAttempts")).isEqualTo(0);
        assertThat(journal.list(10, JournalState.SUCCEEDED)).hasSize(1); // only `a`
        assertThat(journal.list(10, JournalState.PENDING)).isEmpty();
    }

    @Test
    @DisplayName("DOD-02: cancelling while the dispatcher is running is 409 and the attempt still terminalizes normally")
    void inFlightCancelRefusedAndDispatchCompletes() throws Exception {
        AuditJournalService journal =
                new AuditJournalService(new ObjectMapper(), 5_000, 10_000_000, 60L);
        startService(2);
        service.setAuditJournal(journal);
        dispatcher.holdGenerations.add(1);
        ContactSubmissionResponse submitted = service.submit(request(null, "in flight"));
        pollUntil(submitted.id(), ContactStatus.DISPATCHING);
        // The dispatcher call itself is the proof the worker passed the execution-start
        // fence: from this point cancellation must be refused, not re-queued.
        awaitCondition(() -> dispatcher.calls().size() >= 1);
        String entry = service.get(submitted.id()).currentAttempt().auditEntryId();
        assertThat(journal.find(entry).orElseThrow().state()).isEqualTo(JournalState.PENDING);

        assertThatThrownBy(() -> service.cancel(submitted.id()))
                .isInstanceOf(ContactTransitionConflictException.class)
                .satisfies(ex -> {
                    ContactTransitionConflictException conflict =
                            (ContactTransitionConflictException) ex;
                    assertThat(conflict.submissionId()).isEqualTo(submitted.id());
                    assertThat(conflict.status()).isEqualTo(ContactStatus.DISPATCHING);
                    assertThat(conflict.reason()).contains("in flight");
                });

        // The refusal left the row, its counters, and its journal byte-identical.
        ContactSubmissionResponse intact = service.get(submitted.id());
        assertThat(intact.status()).isEqualTo(ContactStatus.DISPATCHING);
        assertThat((Object) readField(service, "pendingAttempts")).isEqualTo(1);
        assertThat(journal.find(entry).orElseThrow().state()).isEqualTo(JournalState.PENDING);

        // When the dispatcher returns, the attempt still terminalizes normally.
        dispatcher.release().countDown();
        ContactSubmissionResponse delivered = pollUntil(submitted.id(), ContactStatus.DELIVERED);
        assertThat(delivered.currentAttempt().error()).isNull();
        assertThat(journal.find(entry).orElseThrow().state()).isEqualTo(JournalState.SUCCEEDED);
    }

    @Test
    @DisplayName("DOD-04: DELIVERED and FAILED submissions refuse cancellation, row byte-identical")
    void terminalStatesRefuseCancel() {
        // A budget above the first attempt keeps the failure retryable (FAILED), which is the
        // state this test is about; a ceiling failure would be DEAD_LETTERED instead (REQ-02).
        startService(3);
        ContactSubmissionResponse delivered = pollUntil(
                service.submit(request(null, "done")).id(), ContactStatus.DELIVERED);
        Instant deliveredAt = delivered.currentAttempt().completedAt();
        assertThatThrownBy(() -> service.cancel(delivered.id()))
                .isInstanceOf(ContactTransitionConflictException.class)
                .satisfies(ex -> {
                    ContactTransitionConflictException conflict =
                            (ContactTransitionConflictException) ex;
                    assertThat(conflict.status()).isEqualTo(ContactStatus.DELIVERED);
                    assertThat(conflict.reason()).contains("terminal");
                });
        assertThat(service.get(delivered.id())).isEqualTo(delivered);
        assertThat(service.get(delivered.id()).currentAttempt().completedAt()).isEqualTo(deliveredAt);
        assertThat(service.get(delivered.id()).currentAttempt().error()).isNull();

        dispatcher.failGenerations.add(1);
        ContactSubmissionResponse failed = pollUntil(
                service.submit(request(null, "doomed")).id(), ContactStatus.FAILED);
        String failedError = failed.currentAttempt().error();
        Instant failedAt = failed.currentAttempt().completedAt();
        assertThatThrownBy(() -> service.cancel(failed.id()))
                .isInstanceOf(ContactTransitionConflictException.class)
                .satisfies(ex -> {
                    ContactTransitionConflictException conflict =
                            (ContactTransitionConflictException) ex;
                    assertThat(conflict.status()).isEqualTo(ContactStatus.FAILED);
                    assertThat(conflict.reason()).contains("terminal");
                });
        ContactSubmissionResponse unchanged = service.get(failed.id());
        assertThat(unchanged.status()).isEqualTo(ContactStatus.FAILED);
        assertThat(unchanged.currentAttempt().error()).isEqualTo(failedError);
        assertThat(unchanged.currentAttempt().completedAt()).isEqualTo(failedAt);
    }

    @Test
    @DisplayName("REQ-02: cancelling an unknown id answers CONTACT_SUBMISSION_NOT_FOUND")
    void cancelUnknownIdNotFound() {
        startService(1);
        assertThatThrownBy(() -> service.cancel("never-submitted"))
                .isInstanceOf(ContactSubmissionNotFoundException.class);
    }

    // ── Dead-letter quarantine + redrive (REQ-02 … REQ-05) ──────────────────────

    @Test
    @DisplayName("REQ-02/DOD-02: an attempt-ceiling dispatch failure quarantines DEAD_LETTERED with one closed CONTACT_DEAD_LETTERED entry")
    void attemptCeilingFailureDeadLetters() {
        AuditJournalService journal = newJournal();
        startService(1);
        service.setAuditJournal(journal);
        dispatcher.failGenerations.add(1);
        Instant t0 = clock.instant();

        ContactSubmissionResponse submitted = service.submit(request("k-quarantine", "quarantine me"));
        ContactSubmissionResponse dead = pollUntil(submitted.id(), ContactStatus.DEAD_LETTERED);

        assertThat(dead.attempt()).isEqualTo(1);
        assertThat(dead.maxAttempts()).isEqualTo(1);
        // The original bounded error and completion time survive; the execution stamps do not.
        assertThat(dead.currentAttempt().error())
                .isEqualTo(ContactSubmissionService.CONTACT_DISPATCH_FAILED);
        assertThat(dead.currentAttempt().completedAt()).isEqualTo(t0);
        assertThat(dead.currentAttempt().startedAt()).isNull();
        assertThat(dead.currentAttempt().lastHeartbeatAt()).isNull();
        assertThat(dead.currentAttempt().executionLeaseExpiresAt()).isNull();
        assertThat(dead.currentAttempt().nextRetryAt()).isNull();
        assertThat(dead.currentAttempt().auditEntryId()).isNull();
        assertThat((Object) readField(service, "pendingAttempts")).isEqualTo(0);

        // Exactly one CONTACT_SUBMIT entry, closed once with the quarantine detail.
        assertThat(journal.list(10, JournalState.FAILED)).hasSize(1);
        assertThat(journal.list(10, JournalState.FAILED).get(0).errorCode())
                .isEqualTo(ContactSubmissionService.CONTACT_DEAD_LETTERED);
        assertThat(journal.list(10, JournalState.SUCCEEDED)).isEmpty();
        assertThat(journal.list(10, JournalState.PENDING)).isEmpty();

        // REQ-06: an idempotent duplicate answers the existing DEAD_LETTERED snapshot, no dispatch.
        int dispatches = dispatcher.calls().size();
        ContactSubmissionResponse duplicate = service.submit(request("k-quarantine", "quarantine me"));
        assertThat(duplicate.id()).isEqualTo(dead.id());
        assertThat(duplicate.status()).isEqualTo(ContactStatus.DEAD_LETTERED);
        assertThat(dispatcher.calls()).hasSize(dispatches);
    }

    @Test
    @DisplayName("REQ-02/DOD-02: a lease expiry at the ceiling quarantines DEAD_LETTERED keeping CONTACT_DELIVERY_LEASE_EXPIRED")
    void leaseExpiryAtCeilingDeadLetters() {
        AuditJournalService journal = newJournal();
        startService(1);
        service.setAuditJournal(journal);
        dispatcher.holdGenerations.add(1);
        ContactSubmissionResponse submitted = service.submit(request(null, "stalled at the ceiling"));
        pollUntil(submitted.id(), ContactStatus.DISPATCHING);

        clock.advance(LEASE_SECONDS + 1L);
        assertThat(service.reapStaleDispatching()).isEqualTo(1);

        ContactSubmissionResponse dead = service.get(submitted.id());
        assertThat(dead.status()).isEqualTo(ContactStatus.DEAD_LETTERED);
        assertThat(dead.currentAttempt().error())
                .isEqualTo(ContactSubmissionService.CONTACT_DELIVERY_LEASE_EXPIRED);
        assertThat(dead.currentAttempt().completedAt()).isEqualTo(clock.instant());
        assertThat(dead.currentAttempt().nextRetryAt()).isNull();
        assertThat((Object) readField(service, "pendingAttempts")).isEqualTo(0);
        assertThat(journal.list(10, JournalState.FAILED).get(0).errorCode())
                .isEqualTo(ContactSubmissionService.CONTACT_DEAD_LETTERED);
        assertThat(journal.list(10, JournalState.PENDING)).isEmpty();
    }

    @Test
    @DisplayName("REQ-02/DOD-02: a shutdown-cancelled in-flight failure at the ceiling stays FAILED, never DEAD_LETTERED")
    void shutdownCancelledFailureAtCeilingStaysFailed() throws Exception {
        AuditJournalService journal = newJournal();
        startServiceWithRedrives(2, 3);
        service.setAuditJournal(journal);
        dispatcher.failGenerations.add(1);
        ContactSubmissionResponse failed = pollUntil(
                service.submit(request(null, "drain me")).id(), ContactStatus.FAILED);
        assertThat(failed.attempt()).isEqualTo(1);

        // White-box: rebuild an in-flight generation 2 that has already passed the dispatch fence,
        // so the drain's ``DISPATCHING -> FAILED(CONTACT_SUBMISSION_CANCELLED)`` branch runs at the
        // attempt ceiling — the one failure shape that must never be quarantined.
        Object row = ((Map<String, Object>) readField(service, "submissions")).get(failed.id());
        setField(row, "attempt", 2);
        setField(row, "status", ContactStatus.DISPATCHING);
        setField(row, "dispatchStarted", true);
        setField(row, "error", (String) null);
        setField(row, "completedAt", (Instant) null);
        setField(row, "startedAt", clock.instant());
        setField(row, "lastHeartbeatAt", clock.instant());
        setField(row, "executionLeaseExpiresAt", clock.instant().plusSeconds(LEASE_SECONDS));

        service.shutdown(); // drain: an in-flight dispatch force-fails as CONTACT_SUBMISSION_CANCELLED

        ContactSubmissionResponse drained = service.get(failed.id());
        assertThat(drained.status()).isEqualTo(ContactStatus.FAILED);
        assertThat(drained.attempt()).isEqualTo(2);
        assertThat(drained.currentAttempt().error())
                .isEqualTo(ContactSubmissionService.CONTACT_SUBMISSION_CANCELLED);
        assertThat(drained.currentAttempt().nextRetryAt()).isNull();
        assertThat(drained.currentAttempt().executionLeaseExpiresAt()).isNull();
        // Only the original attempt-1 entry exists, closed once with its retryable failure code.
        assertThat(journal.list(10, JournalState.FAILED)).hasSize(1);
        assertThat(journal.list(10, JournalState.FAILED).get(0).errorCode())
                .isEqualTo(ContactSubmissionService.CONTACT_DISPATCH_FAILED);
    }

    @Test
    @DisplayName("REQ-03/DOD-03: redrive requeues attempt+1 with an extended budget, a fresh lease and a new journal entry")
    void redriveRequeuesDeadLetteredAsNextAttempt() {
        AuditJournalService journal = newJournal();
        startService(1);
        service.setAuditJournal(journal);
        dispatcher.failGenerations.add(1);
        ContactSubmissionResponse dead = pollUntil(
                service.submit(request(null, "redrive me")).id(), ContactStatus.DEAD_LETTERED);
        String deadEntry = journal.list(10, JournalState.FAILED).get(0).id();

        // REQ-01: retry and DELETE both refuse the quarantined row and leave it byte-identical.
        assertThatThrownBy(() -> service.retry(dead.id()))
                .isInstanceOf(ContactTransitionConflictException.class)
                .satisfies(ex -> {
                    ContactTransitionConflictException conflict =
                            (ContactTransitionConflictException) ex;
                    assertThat(conflict.status()).isEqualTo(ContactStatus.DEAD_LETTERED);
                    assertThat(conflict.reason()).contains("may only be retried while FAILED");
                });
        assertThatThrownBy(() -> service.cancel(dead.id()))
                .isInstanceOf(ContactTransitionConflictException.class);
        assertThat(service.get(dead.id())).isEqualTo(dead);

        // REQ-03: legal only from DEAD_LETTERED -> QUEUED/DISPATCHING as attempt+1.
        Instant admitAt = clock.instant();
        ContactSubmissionResponse requeued = service.redrive(dead.id());
        assertThat(requeued.status()).isEqualTo(ContactStatus.DISPATCHING);
        assertThat(requeued.attempt()).isEqualTo(2);
        assertThat(requeued.maxAttempts()).isEqualTo(2);
        assertThat(requeued.currentAttempt().error()).isNull();
        assertThat(requeued.currentAttempt().completedAt()).isNull();
        assertThat(requeued.currentAttempt().nextRetryAt()).isNull();
        assertThat(requeued.currentAttempt().startedAt()).isEqualTo(admitAt);
        assertThat(requeued.currentAttempt().lastHeartbeatAt()).isEqualTo(admitAt);
        assertThat(requeued.currentAttempt().executionLeaseExpiresAt())
                .isEqualTo(admitAt.plusSeconds(LEASE_SECONDS));
        assertThat(requeued.currentAttempt().auditEntryId()).isNotBlank();
        assertThat(requeued.currentAttempt().auditEntryId()).isNotEqualTo(deadEntry);

        // The requeued attempt dispatches as generation 2 and delivers.
        ContactSubmissionResponse delivered = pollUntil(dead.id(), ContactStatus.DELIVERED);
        assertThat(delivered.attempt()).isEqualTo(2);
        assertThat(delivered.currentAttempt().error()).isNull();
        assertThat(dispatcher.calls()).containsExactly(1, 2);
        assertThat(journal.find(deadEntry).orElseThrow().state()).isEqualTo(JournalState.FAILED);
        assertThat(journal.find(deadEntry).orElseThrow().errorCode())
                .isEqualTo(ContactSubmissionService.CONTACT_DEAD_LETTERED);
        assertThat(journal.list(10, JournalState.SUCCEEDED)).hasSize(1);
        assertThat(journal.list(10, JournalState.PENDING)).isEmpty();
        assertThat((Object) readField(service, "pendingAttempts")).isEqualTo(0);
    }

    @Test
    @DisplayName("REQ-03/DOD-03: redrive answers CONTACT_TRANSITION_CONFLICT for FAILED, QUEUED, DISPATCHING, DELIVERED and CANCELLED rows")
    void redriveRefusedOutsideDeadLettered() throws Exception {
        startServiceWithRedrives(3, 3);
        dispatcher.failGenerations.add(1);
        ContactSubmissionResponse failed = pollUntil(
                service.submit(request(null, "retryable")).id(), ContactStatus.FAILED);
        assertRedriveRefused(failed.id(), ContactStatus.FAILED);

        dispatcher.failGenerations.clear();
        ContactSubmissionResponse delivered = pollUntil(
                service.submit(request(null, "done")).id(), ContactStatus.DELIVERED);
        assertRedriveRefused(delivered.id(), ContactStatus.DELIVERED);

        // A held worker leaves the next row admitted-but-not-started, so the in-flight shape and
        // the transient QUEUED shape are both reachable deterministically.
        dispatcher.holdAll = true;
        ContactSubmissionResponse holder = service.submit(request(null, "hold the worker"));
        awaitCondition(() -> dispatcher.calls().size() >= 3);
        ContactSubmissionResponse pendingRow = service.submit(request(null, "not started yet"));
        pollUntil(pendingRow.id(), ContactStatus.DISPATCHING);
        assertRedriveRefused(pendingRow.id(), ContactStatus.DISPATCHING);

        Map<String, Object> submissions = readField(service, "submissions");
        Object row = submissions.get(pendingRow.id());
        setField(row, "status", ContactStatus.QUEUED);
        assertRedriveRefused(pendingRow.id(), ContactStatus.QUEUED);
        setField(row, "status", ContactStatus.DISPATCHING);

        assertThat(service.cancel(pendingRow.id()).status()).isEqualTo(ContactStatus.CANCELLED);
        assertRedriveRefused(pendingRow.id(), ContactStatus.CANCELLED);

        dispatcher.release().countDown();
        pollUntil(holder.id(), ContactStatus.DELIVERED);

        assertThatThrownBy(() -> service.redrive("never-submitted"))
                .isInstanceOf(ContactSubmissionNotFoundException.class);
    }

    private void assertRedriveRefused(String id, ContactStatus expected) {
        ContactSubmissionResponse before = service.get(id);
        assertThatThrownBy(() -> service.redrive(id))
                .isInstanceOf(ContactTransitionConflictException.class)
                .satisfies(ex -> {
                    ContactTransitionConflictException conflict =
                            (ContactTransitionConflictException) ex;
                    assertThat(conflict.submissionId()).isEqualTo(id);
                    assertThat(conflict.status()).isEqualTo(expected);
                    assertThat(conflict.reason()).contains("may only be redriven while DEAD_LETTERED");
                });
        assertThat(service.get(id)).isEqualTo(before);
    }

    @Test
    @DisplayName("REQ-04/DOD-04: the redrive budget is per submission; an exhausted budget refuses further redrives")
    void redriveBudgetExhaustionRefusesFurtherRedrives() {
        AuditJournalService journal = newJournal();
        startServiceWithRedrives(1, 1);
        service.setAuditJournal(journal);
        dispatcher.failGenerations.add(1);
        ContactSubmissionResponse first = pollUntil(
                service.submit(request(null, "doomed once")).id(), ContactStatus.DEAD_LETTERED);

        dispatcher.failGenerations.add(2);
        ContactSubmissionResponse requeued = service.redrive(first.id());
        assertThat(requeued.attempt()).isEqualTo(2);
        assertThat(requeued.maxAttempts()).isEqualTo(2);

        ContactSubmissionResponse second = pollUntil(first.id(), ContactStatus.DEAD_LETTERED);
        assertThat(second.attempt()).isEqualTo(2);
        assertThat(second.currentAttempt().error())
                .isEqualTo(ContactSubmissionService.CONTACT_DISPATCH_FAILED);
        assertThat(second.currentAttempt().nextRetryAt()).isNull();

        assertThatThrownBy(() -> service.redrive(first.id()))
                .isInstanceOf(ContactTransitionConflictException.class)
                .satisfies(ex -> {
                    ContactTransitionConflictException conflict =
                            (ContactTransitionConflictException) ex;
                    assertThat(conflict.status()).isEqualTo(ContactStatus.DEAD_LETTERED);
                    assertThat(conflict.attempt()).isEqualTo(2);
                    assertThat(conflict.maxAttempts()).isEqualTo(2);
                    assertThat(conflict.reason()).contains("exhausted its 1 redrives");
                });
        assertThat(service.get(first.id())).isEqualTo(second);
        assertThat((Object) readField(service, "pendingAttempts")).isEqualTo(0);
        assertThat(journal.list(10, JournalState.FAILED)).hasSize(2);
        assertThat(journal.list(10, JournalState.PENDING)).isEmpty();
    }

    // ── Operator purge of a quarantined row (REQ-01 … REQ-05) ──────────────────

    /**
     * REQ-01/REQ-03/DOD-01: a legal purge removes the quarantined row, releases its idempotency
     * mapping and its quota charge, and appends exactly one payload-free tombstone that both the
     * payload-free listing and the quarantine projection report.
     */
    @Test
    @DisplayName("REQ-01/REQ-03/DOD-01: purge removes the DEAD_LETTERED row and appends one payload-free tombstone")
    void purgeRemovesDeadLetteredRowAndAppendsTombstone() throws Exception {
        startService(1);
        dispatcher.failGenerations.add(1);
        ContactSubmissionResponse dead = pollUntil(
                service.submit(request("k-purge", "purge me")).id(), ContactStatus.DEAD_LETTERED);
        assertThat(service.quarantineStatus().deadLetteredCount()).isEqualTo(1);

        Instant purgeStamp = clock.instant();
        ContactPurgeRecord tombstone = service.purge(dead.id(), 1);

        // REQ-03: the tombstone is exactly the fenced generation and nothing else.
        assertThat(tombstone.submissionId()).isEqualTo(dead.id());
        assertThat(tombstone.attempt()).isEqualTo(1);
        assertThat(tombstone.priorStatus()).isEqualTo(ContactStatus.DEAD_LETTERED);
        assertThat(tombstone.redrives()).isZero();
        assertThat(tombstone.purgedAt()).isEqualTo(purgeStamp);

        // The row, its idempotency mapping and its quota charge are all gone.
        assertThatThrownBy(() -> service.get(dead.id()))
                .isInstanceOf(ContactSubmissionNotFoundException.class);
        assertThat(submissionRegistry()).isEmpty();
        assertThat(idempotencyIndex()).isEmpty();
        assertCounters(service, 0);

        // REQ-04: one tombstone, newest first, carrying no name / email / message / fingerprint.
        ContactPurgeLogResponse purges = service.purgeLog(null);
        assertThat(purges.purges()).containsExactly(tombstone);
        assertThat(purges.limit()).isEqualTo(ContactSubmissionService.DEFAULT_LIST_LIMIT);
        assertThat(purges.capacity())
                .isEqualTo(ContactSubmissionService.DEFAULT_PURGE_TOMBSTONE_CAPACITY);
        // The tombstone exposes no payload accessor at all: its record shape is the whole contract.
        assertThat(java.util.Arrays.stream(ContactPurgeRecord.class.getRecordComponents())
                .map(java.lang.reflect.RecordComponent::getName).toList())
                .containsExactly("submissionId", "attempt", "priorStatus", "redrives", "purgedAt");

        // REQ-05: the projection reconciles the purged and the still-quarantined populations.
        ContactQuarantineStatusResponse projection = service.quarantineStatus();
        assertThat(projection.purgedCount()).isEqualTo(1);
        assertThat(projection.deadLetteredCount()).isZero();
        assertThat(projection.retainedSubmissionCount()).isZero();

        // REQ-06: a second purge of the same id is 404 and writes no second tombstone.
        assertThatThrownBy(() -> service.purge(dead.id(), 1))
                .isInstanceOf(ContactSubmissionNotFoundException.class);
        assertThat(service.purgeLog(null).purges()).containsExactly(tombstone);
        assertThat(service.quarantineStatus().purgedCount()).isEqualTo(1);
    }

    /**
     * REQ-03/DOD-02: the purge clears the idempotency mapping, so the same key with the same
     * payload creates a brand-new submission instead of returning the removed row or a conflict.
     */
    @Test
    @DisplayName("REQ-03/DOD-03: the purge releases the idempotency key so a fresh submit reuses it")
    void purgeReleasesIdempotencyKeyForReuse() {
        startService(1);
        dispatcher.failGenerations.add(1);
        ContactSubmissionResponse dead = pollUntil(
                service.submit(request("k-reuse", "payload A")).id(), ContactStatus.DEAD_LETTERED);
        service.purge(dead.id(), 1);
        assertThat(idempotencyIndex()).isEmpty();

        dispatcher.failGenerations.clear();
        ContactSubmissionResponse resubmitted = service.submit(request("k-reuse", "payload A"));
        assertThat(resubmitted.id()).isNotEqualTo(dead.id());
        assertThat(resubmitted.message()).isEqualTo("payload A");
        assertThat(resubmitted.idempotencyKey()).isEqualTo("k-reuse");
        assertThat(idempotencyIndex()).containsEntry("k-reuse", resubmitted.id());
        assertThatThrownBy(() -> service.get(dead.id()))
                .isInstanceOf(ContactSubmissionNotFoundException.class);

        pollUntil(resubmitted.id(), ContactStatus.DELIVERED);
        // The tombstone outlives the key: the audit trace is not recycled with the mapping.
        assertThat(service.purgeLog(null).purges()).extracting(ContactPurgeRecord::submissionId)
                .containsExactly(dead.id());
    }

    /**
     * REQ-02/DOD-03: every refusal happens before the first mutation - a live, retryable,
     * terminal, stale-generation or unknown id leaves the row, its idempotency mapping, the quota
     * counters and the tombstone log byte-identical.
     */
    @Test
    @DisplayName("REQ-02/DOD-07: purge refuses every non-DEAD_LETTERED row and unknown ids without writing")
    void purgeRefusesNonDeadLetteredRowsWithoutWriting() throws Exception {
        startServiceWithRedrives(3, 3);
        dispatcher.failGenerations.add(1);
        ContactSubmissionResponse failed = pollUntil(
                service.submit(request("k-failed", "retryable")).id(), ContactStatus.FAILED);
        assertPurgeRefused(failed.id(), ContactStatus.FAILED, 1,
                "may only be purged while DEAD_LETTERED");

        dispatcher.failGenerations.clear();
        ContactSubmissionResponse delivered = pollUntil(
                service.submit(request("k-delivered", "done")).id(), ContactStatus.DELIVERED);
        assertPurgeRefused(delivered.id(), ContactStatus.DELIVERED, 1,
                "may only be purged while DEAD_LETTERED");

        // Hand-built rows reach the shapes a live service only visits transiently.
        putSubmissionRow("row-queued", ContactStatus.QUEUED, 0, 1);
        assertPurgeRefused("row-queued", ContactStatus.QUEUED, 1,
                "may only be purged while DEAD_LETTERED");
        putSubmissionRow("row-dispatching", ContactStatus.DISPATCHING, 0, 1);
        assertPurgeRefused("row-dispatching", ContactStatus.DISPATCHING, 1,
                "may only be purged while DEAD_LETTERED");
        putSubmissionRow("row-cancelled", ContactStatus.CANCELLED, 0, 1);
        assertPurgeRefused("row-cancelled", ContactStatus.CANCELLED, 1,
                "may only be purged while DEAD_LETTERED");

        assertThatThrownBy(() -> service.purge("never-submitted", 1))
                .isInstanceOf(ContactSubmissionNotFoundException.class);
        assertThat(service.purgeLog(null).purges()).isEmpty();
    }

    /**
     * REQ-02/DOD-08: a DEAD_LETTERED row is still fenced by its generation - a stale request is
     * refused with 409 and the row, its snapshot and the tombstone log stay byte-identical.
     */
    @Test
    @DisplayName("REQ-02/DOD-08: a stale attempt generation is refused without writing")
    void purgeRefusesStaleGenerationWithoutWriting() throws Exception {
        startService(1);
        // A quarantined row is still fenced by its generation: the stale request is refused.
        putSubmissionRow("row-dead", ContactStatus.DEAD_LETTERED, 1, 2);
        assertPurgeRefused("row-dead", ContactStatus.DEAD_LETTERED, 1, "the request fences attempt");

        // The same row purges once the caller sends the generation it actually holds.
        ContactPurgeRecord purged = service.purge("row-dead", 2);
        assertThat(purged.submissionId()).isEqualTo("row-dead");
        assertThat(purged.attempt()).isEqualTo(2);
        assertThat(purged.redrives()).isEqualTo(1);
        assertThat(submissionRegistry()).doesNotContainKey("row-dead");
    }

    /** One refusal: 409 with the documented reason plus a byte-identical row and tombstone log. */
    private void assertPurgeRefused(String id, ContactStatus expected, int expectedAttempt,
            String reasonFragment) {
        ContactSubmissionResponse before = service.get(id);
        Map<String, String> rowsBefore = submissionRowSnapshot();
        List<ContactPurgeRecord> purgesBefore = service.purgeLog(null).purges();
        assertThatThrownBy(() -> service.purge(id, expectedAttempt))
                .isInstanceOf(ContactTransitionConflictException.class)
                .satisfies(ex -> {
                    ContactTransitionConflictException conflict =
                            (ContactTransitionConflictException) ex;
                    assertThat(conflict.submissionId()).isEqualTo(id);
                    assertThat(conflict.status()).isEqualTo(expected);
                    assertThat(conflict.reason()).contains(reasonFragment);
                });
        assertThat(service.get(id)).isEqualTo(before);
        assertThat(submissionRowSnapshot()).isEqualTo(rowsBefore);
        assertThat(service.purgeLog(null).purges()).isEqualTo(purgesBefore);
    }

    /**
     * REQ-04/DOD-04: the tombstone log keeps the newest records up to the configured capacity and
     * the listing clamps its limit exactly like the submission listing.
     */
    @Test
    @DisplayName("REQ-04/DOD-10: the purge tombstone log evicts the oldest records beyond its capacity")
    void purgeLogEvictsOldestBeyondCapacity() throws Exception {
        startServiceWithPurgeCapacity(1, 2);
        for (int i = 1; i <= 3; i++) {
            putSubmissionRow("dead-" + i, ContactStatus.DEAD_LETTERED, 0, 1);
            clock.advance(1);
            service.purge("dead-" + i, 1);
        }

        ContactPurgeLogResponse log = service.purgeLog(10);
        assertThat(log.capacity()).isEqualTo(2);
        // Newest first; the oldest tombstone was dropped by the bound.
        assertThat(log.purges()).extracting(ContactPurgeRecord::submissionId)
                .containsExactly("dead-3", "dead-2");
        assertThat(service.purgeLogSize()).isEqualTo(2);

        assertThat(service.purgeLog(1).purges()).hasSize(1);
        assertThat(service.purgeLog(1).purges().get(0).submissionId()).isEqualTo("dead-3");
        assertThat(service.purgeLog(0).limit()).isEqualTo(1);
        assertThat(service.purgeLog(-5).limit()).isEqualTo(1);
        assertThat(service.purgeLog(10_000).limit())
                .isEqualTo(ContactSubmissionService.MAX_LIST_LIMIT);
        assertThat(service.purgeLog(null).limit())
                .isEqualTo(ContactSubmissionService.DEFAULT_LIST_LIMIT);
        assertThat(service.purgeLog(null).purges()).hasSize(2);

        // REQ-05: the projection counts the retained tombstones, not the purged history.
        assertThat(service.quarantineStatus().purgedCount()).isEqualTo(2);

        assertThatThrownBy(() -> startServiceWithPurgeCapacity(1, 0))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("purge-tombstone-capacity");
    }

    /**
     * REQ-04/REQ-05/DOD-04: repeated polling of the tombstone listing and of the quarantine
     * projection is a pure read - registry, quota counters and tombstone log stay byte-identical -
     * and the projection reconciles the purged and the quarantined populations from one snapshot.
     */
    @Test
    @DisplayName("REQ-04/REQ-05/DOD-05: quarantined and purged counts reconcile from the same registry snapshot")
    void quarantineStatusReportsPurgedCountFromSameSnapshot() throws Exception {
        startServiceWithPurgeCapacity(1, 5);
        putSubmissionRow("dead-1", ContactStatus.DEAD_LETTERED, 0, 1);
        putSubmissionRow("dead-2", ContactStatus.DEAD_LETTERED, 0, 1);
        service.purge("dead-1", 1);

        Map<String, String> rowsBefore = submissionRowSnapshot();
        List<ContactPurgeRecord> purgesBefore = service.purgeLog(null).purges();
        ContactPurgeLogResponse first = service.purgeLog(10);
        ContactPurgeLogResponse second = service.purgeLog(10);
        ContactQuarantineStatusResponse projection = service.quarantineStatus();

        assertThat(second).isEqualTo(first);
        assertThat(service.quarantineStatus()).isEqualTo(projection);
        assertThat(submissionRowSnapshot()).isEqualTo(rowsBefore);
        assertThat(service.purgeLog(null).purges()).isEqualTo(purgesBefore);
        assertThat(purgesBefore).hasSize(1);

        assertThat(projection.deadLetteredCount()).isEqualTo(1);
        assertThat(projection.purgedCount()).isEqualTo(1);
        assertThat(projection.retainedSubmissionCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("REQ-05/DOD-05: a rejected redrive restores the exact DEAD_LETTERED row and leaves no orphaned audit entry")
    void rejectedRedriveRestoresDeadLetteredSnapshot() {
        AuditJournalService journal = newJournal();
        startService(1);
        service.setAuditJournal(journal);
        dispatcher.failGenerations.add(1);
        ContactSubmissionResponse dead = pollUntil(
                service.submit(request("k-rollback", "rollback me")).id(), ContactStatus.DEAD_LETTERED);
        ContactSubmissionResponse before = service.get(dead.id());
        String deadEntry = journal.list(10, JournalState.FAILED).get(0).id();

        // The gate (workerCount + queueCapacity = 2) is saturated by two held rows of other
        // clients, so the redrive's admission is rejected at the queue gate, not by the pool.
        dispatcher.failGenerations.clear();
        dispatcher.holdGenerations.add(1);
        String g1 = service.submit(request("k-gate-1", "gate filler one"), "client-a").id();
        awaitCondition(() -> dispatcher.dispatchOrder().contains(g1 + "@1"));
        String g2 = service.submit(request("k-gate-2", "gate filler two"), "client-b").id();
        assertCounters(service, 2);

        assertThatThrownBy(() -> service.redrive(dead.id()))
                .isInstanceOf(ContactQueueFullException.class);

        assertThat(service.get(dead.id())).isEqualTo(before);
        Map<String, Object> submissions = readField(service, "submissions");
        assertThat(submissions).containsKey(dead.id());
        // UTILTOOLS-244: the live index is keyed by the composite (client, key) pair.
        assertThat(idempotencyIndex()).containsEntry("k-rollback", dead.id());
        assertThat((Object) readField(submissions.get(dead.id()), "redrives")).isEqualTo(0);
        assertThat((Object) readField(service, "pendingAttempts")).isEqualTo(2); // the fillers hold both slots
        // Let the fillers finish so their audit entries close as SUCCEEDED and the slots come back.
        dispatcher.holdGenerations.clear();
        dispatcher.release().countDown();
        pollUntil(g2, ContactStatus.DELIVERED);
        assertThat((Object) readField(service, "pendingAttempts")).isEqualTo(0);
        // The entry the rejected redrive opened was closed exactly once with CONTACT_QUEUE_FULL:
        // no orphaned PENDING entry, and the quarantined attempt's entry is untouched.
        assertThat(journal.list(10, JournalState.PENDING)).isEmpty();
        assertThat(journal.list(10, JournalState.FAILED)).hasSize(2);
        assertThat(journal.find(deadEntry).orElseThrow().errorCode())
                .isEqualTo(ContactSubmissionService.CONTACT_DEAD_LETTERED);
        assertThat(journal.list(10, JournalState.FAILED).stream()
                .map(AuditEntry::errorCode)).contains("CONTACT_QUEUE_FULL");
    }

    @Test
    @DisplayName("REQ-03/REQ-07: a late worker from the quarantined generation cannot overwrite the redriven attempt")
    void lateWorkerAfterRedriveIsFenced() throws Exception {
        AuditJournalService journal = newJournal();
        startService(1);
        service.setAuditJournal(journal);
        dispatcher.holdGenerations.add(1);
        ContactSubmissionResponse submitted = service.submit(request(null, "stale worker"));
        pollUntil(submitted.id(), ContactStatus.DISPATCHING);
        awaitCondition(() -> dispatcher.calls().size() >= 1);

        clock.advance(LEASE_SECONDS + 1L);
        assertThat(service.reapStaleDispatching()).isEqualTo(1);
        ContactSubmissionResponse dead = service.get(submitted.id());
        assertThat(dead.status()).isEqualTo(ContactStatus.DEAD_LETTERED);

        // The redriven generation gets its own hold, so attempt 2 is observably DISPATCHING even
        // though the reclaimed lane is free the moment the reaper interrupts generation 1.
        dispatcher.holdGenerations.add(2);
        ContactSubmissionResponse requeued = service.redrive(submitted.id());
        assertThat(requeued.attempt()).isEqualTo(2);
        assertThat(requeued.status()).isEqualTo(ContactStatus.DISPATCHING);

        // The held generation-1 worker now returns: its completion is fenced out, and the
        // redriven generation 2 then delivers on the freed worker.
        dispatcher.release().countDown();
        ContactSubmissionResponse delivered = pollUntil(submitted.id(), ContactStatus.DELIVERED);
        assertThat(delivered.attempt()).isEqualTo(2);
        assertThat(delivered.currentAttempt().error()).isNull();
        assertThat(delivered.currentAttempt().startedAt())
                .isEqualTo(requeued.currentAttempt().startedAt());
        assertThat(dispatcher.calls()).containsExactly(1, 2);
        assertThat((Object) readField(service, "pendingAttempts")).isEqualTo(0);
        assertThat(journal.list(10, JournalState.SUCCEEDED)).hasSize(1);
        assertThat(journal.list(10, JournalState.FAILED)).hasSize(1);
        assertThat(journal.list(10, JournalState.FAILED).get(0).errorCode())
                .isEqualTo(ContactSubmissionService.CONTACT_DEAD_LETTERED);
        assertThat(journal.list(10, JournalState.PENDING)).isEmpty();
    }

    /**
     * REQ-01/REQ-02/REQ-03 (DOD-01): the lease reaper interrupts the blocked dispatch worker, so
     * the bounded lane really frees up — a new submission is delivered on it without the test
     * ever releasing the stalled call's latch.
     */
    @Test
    @DisplayName("DOD-01: the reaper interrupts a blocked dispatch worker and a new submission is delivered on the reclaimed lane")
    void reaperReclaimsBlockedDispatchWorker() {
        startService(3); // workerCount = 1: a single hung dispatcher would pin every later row
        dispatcher.holdGenerations.add(1);
        ContactSubmissionResponse stalled = service.submit(request(null, "stalled on the only lane"));
        pollUntil(stalled.id(), ContactStatus.DISPATCHING);
        awaitCondition(() -> dispatcher.calls().size() >= 1);

        clock.advance(LEASE_SECONDS + 1L);
        assertThat(service.reapStaleDispatching()).isEqualTo(1);

        ContactSubmissionResponse reaped = service.get(stalled.id());
        assertThat(reaped.status()).isEqualTo(ContactStatus.FAILED);
        assertThat(reaped.attempt()).isEqualTo(1);
        assertThat(reaped.currentAttempt().error())
                .isEqualTo(ContactSubmissionService.CONTACT_DELIVERY_LEASE_EXPIRED);
        assertThat(reaped.currentAttempt().completedAt()).isEqualTo(clock.instant());

        // The blocked call ended through InterruptedException: the worker was reclaimed.
        awaitCondition(() -> dispatcher.interruptedGenerations.contains(1));

        // No release(): the interrupted worker frees the lane on its own.
        dispatcher.holdGenerations.remove(1);
        ContactSubmissionResponse next = service.submit(request(null, "next on the freed lane"));
        ContactSubmissionResponse delivered = pollUntil(next.id(), ContactStatus.DELIVERED);
        assertThat(delivered.attempt()).isEqualTo(1);
        assertThat(delivered.currentAttempt().error()).isNull();
        assertThat(dispatcher.calls()).containsExactly(1, 1); // both ran on the single re-used thread
        assertThat(dispatcher.release().getCount()).isEqualTo(1); // the old hold was never released
        assertThat((Object) readField(service, "pendingAttempts")).isEqualTo(0);
    }

    /**
     * REQ-03/REQ-04 (DOD-02): the reclaimed thread starts its next task with a clean interrupt
     * flag, and generation 1's late return leaves the reaped snapshot byte-identical.
     */
    @Test
    @DisplayName("DOD-02: the reclaimed worker starts its next attempt clean and the reaped snapshot survives the late return")
    void reclaimedWorkerStartsNextAttemptClean() throws Exception {
        startService(3);
        dispatcher.holdGenerations.add(1);
        ContactSubmissionResponse stalled = service.submit(request(null, "clean start"));
        pollUntil(stalled.id(), ContactStatus.DISPATCHING);
        awaitCondition(() -> dispatcher.calls().size() >= 1);

        clock.advance(LEASE_SECONDS + 1L);
        assertThat(service.reapStaleDispatching()).isEqualTo(1);
        ContactSubmissionResponse reaped = service.get(stalled.id());
        assertThat(reaped.status()).isEqualTo(ContactStatus.FAILED);
        String reapedError = reaped.currentAttempt().error();
        Instant reapedCompletedAt = reaped.currentAttempt().completedAt();

        // Generation 1 returns through the interrupt; once the pool is idle again its late
        // completion has been fenced out, so nothing about the reaped attempt moved.
        awaitCondition(() -> dispatcher.interruptedGenerations.contains(1));
        ThreadPoolExecutor pool = readField(service, "executor");
        awaitCondition(() -> pool.getActiveCount() == 0 && pool.getQueue().isEmpty());

        ContactSubmissionResponse afterLateReturn = service.get(stalled.id());
        assertThat(afterLateReturn.status()).isEqualTo(ContactStatus.FAILED);
        assertThat(afterLateReturn.attempt()).isEqualTo(1);
        assertThat(afterLateReturn.currentAttempt().error()).isEqualTo(reapedError);
        assertThat(afterLateReturn.currentAttempt().completedAt()).isEqualTo(reapedCompletedAt);
        assertThat(afterLateReturn.currentAttempt().auditEntryId()).isNull();

        // Attempt 2 runs on the very same pooled thread and starts with a clean interrupt flag.
        ContactSubmissionResponse retrying = service.retry(stalled.id());
        assertThat(retrying.attempt()).isEqualTo(2);
        ContactSubmissionResponse delivered = pollUntil(stalled.id(), ContactStatus.DELIVERED);
        assertThat(delivered.attempt()).isEqualTo(2);
        assertThat(delivered.currentAttempt().error()).isNull();
        assertThat(dispatcher.interruptedAtStart).containsEntry(2, false);
        assertThat(dispatcher.interruptedAtStart.get(1)).isFalse();
        assertThat((Object) readField(service, "pendingAttempts")).isEqualTo(0);
    }

    /**
     * REQ-04 (DOD-03): the reaped attempt's journal entry closes exactly once with the lease code,
     * the interrupted worker's late completion writes nothing, and a later retry still succeeds.
     */
    @Test
    @DisplayName("DOD-03: the late completion after a reap is fenced out and the journal closes exactly once")
    void lateCompletionAfterReapIsFencedAndJournalClosesOnce() throws Exception {
        AuditJournalService journal = newJournal();
        startService(3);
        service.setAuditJournal(journal);
        dispatcher.holdGenerations.add(1);
        ContactSubmissionResponse stalled = service.submit(request(null, "fence my late completion"));
        pollUntil(stalled.id(), ContactStatus.DISPATCHING);
        awaitCondition(() -> dispatcher.calls().size() >= 1);
        String entry1 = service.get(stalled.id()).currentAttempt().auditEntryId();
        assertThat(entry1).isNotBlank();

        clock.advance(LEASE_SECONDS + 1L);
        assertThat(service.reapStaleDispatching()).isEqualTo(1);

        awaitCondition(() -> dispatcher.interruptedGenerations.contains(1));
        ThreadPoolExecutor pool = readField(service, "executor");
        awaitCondition(() -> pool.getActiveCount() == 0 && pool.getQueue().isEmpty());

        assertThat(journal.find(entry1).orElseThrow().state()).isEqualTo(JournalState.FAILED);
        assertThat(journal.find(entry1).orElseThrow().errorCode())
                .isEqualTo(ContactSubmissionService.CONTACT_DELIVERY_LEASE_EXPIRED);
        assertThat(journal.list(10, JournalState.FAILED)).hasSize(1);
        assertThat(journal.list(10, JournalState.PENDING)).isEmpty();
        assertThat(journal.list(10, JournalState.SUCCEEDED)).isEmpty();
        // The interrupted worker never completed a dispatch, yet the counter was released once.
        assertThat(dispatcher.completedGenerations).doesNotContain(1);
        assertThat((Object) readField(service, "pendingAttempts")).isEqualTo(0);

        // A later retry still succeeds and opens exactly one new entry.
        dispatcher.holdGenerations.remove(1);
        ContactSubmissionResponse retrying = service.retry(stalled.id());
        assertThat(retrying.attempt()).isEqualTo(2);
        ContactSubmissionResponse delivered = pollUntil(stalled.id(), ContactStatus.DELIVERED);
        assertThat(delivered.attempt()).isEqualTo(2);
        assertThat(delivered.currentAttempt().error()).isNull();
        assertThat(journal.list(10, JournalState.SUCCEEDED)).hasSize(1);
        assertThat(journal.list(10, JournalState.FAILED)).hasSize(1);
        assertThat(journal.list(10, JournalState.PENDING)).isEmpty();
    }

    /**
     * REQ-02 (DOD-04): reclamation is best-effort — an interrupt-hostile dispatcher cannot be
     * stopped, but the reaper never waits on it and still terminalizes the row promptly.
     */
    @Test
    @DisplayName("DOD-04: the reaper returns promptly even when the dispatcher ignores its interrupt")
    void reaperDoesNotBlockOnUninterruptibleDispatcher() throws Exception {
        startService(3);
        dispatcher.holdGenerations.add(1);
        dispatcher.interruptsToIgnore = 1;
        try {
            ContactSubmissionResponse stalled = service.submit(request(null, "hostile dispatcher"));
            pollUntil(stalled.id(), ContactStatus.DISPATCHING);
            awaitCondition(() -> dispatcher.calls().size() >= 1);

            clock.advance(LEASE_SECONDS + 1L);
            long startedNanos = System.nanoTime();
            assertThat(service.reapStaleDispatching()).isEqualTo(1);
            long elapsedMillis = (System.nanoTime() - startedNanos) / 1_000_000L;

            assertThat(elapsedMillis).isLessThan(500L);
            ContactSubmissionResponse reaped = service.get(stalled.id());
            assertThat(reaped.status()).isEqualTo(ContactStatus.FAILED);
            assertThat(reaped.currentAttempt().error())
                    .isEqualTo(ContactSubmissionService.CONTACT_DELIVERY_LEASE_EXPIRED);
            assertThat(reaped.currentAttempt().completedAt()).isEqualTo(clock.instant());
            assertThat((Object) readField(service, "pendingAttempts")).isEqualTo(0);
            // The single interrupt the reaper issued was delivered (and swallowed by the dispatcher).
            awaitCondition(() -> dispatcher.interruptsSeen.contains(1));
        } finally {
            dispatcher.release().countDown(); // never leave the hostile hold running
        }
    }

    /**
     * DOD-01 / REQ-02 / REQ-05: a renewal one millisecond before the old expiry moves the deadline
     * to {@code now + executionLeaseSeconds}, changes nothing else in the snapshot, and makes the
     * reaper's sweep at the old expiry a no-op - the very sweep that would otherwise have
     * terminalized a legitimately long delivery.
     */
    @Test
    @DisplayName("DOD-01: a heartbeat one millisecond before expiry renews the lease and survives the reap at the old expiry")
    void shouldRenewLeaseOneMillisecondBeforeExpiryAndSurviveReap() {
        AuditJournalService journal = newJournal();
        startService(3);
        service.setAuditJournal(journal);
        dispatcher.holdGenerations.add(1);
        try {
            ContactSubmissionResponse submitted = service.submit(request("k-hb", "long delivery"));
            ContactSubmissionResponse inFlight = pollUntil(submitted.id(),
                    ContactStatus.DISPATCHING);
            Instant admittedExpiry = inFlight.currentAttempt().executionLeaseExpiresAt();
            assertThat(admittedExpiry).isEqualTo(clock.instant().plusSeconds(LEASE_SECONDS));
            // Admission already stamps lastHeartbeatAt; the renewal below moves it forward.
            assertThat(inFlight.currentAttempt().lastHeartbeatAt())
                    .isEqualTo(inFlight.currentAttempt().startedAt());

            clock.advanceMillis(LEASE_SECONDS * 1000L - 1L); // one millisecond before expiry
            Instant renewedAt = clock.instant();
            assertThat(renewedAt).isEqualTo(admittedExpiry.minusMillis(1L));

            ContactSubmissionResponse renewed = service.heartbeat(submitted.id(), 1);

            assertThat(renewed.status()).isEqualTo(ContactStatus.DISPATCHING);
            assertThat(renewed.attempt()).isEqualTo(1);
            assertThat(renewed.currentAttempt().lastHeartbeatAt()).isEqualTo(renewedAt);
            assertThat(renewed.currentAttempt().executionLeaseExpiresAt())
                    .isEqualTo(renewedAt.plusSeconds(LEASE_SECONDS));
            // Every other snapshot field is untouched by a renewal.
            assertThat(renewed.name()).isEqualTo(inFlight.name());
            assertThat(renewed.email()).isEqualTo(inFlight.email());
            assertThat(renewed.message()).isEqualTo(inFlight.message());
            assertThat(renewed.idempotencyKey()).isEqualTo(inFlight.idempotencyKey());
            assertThat(renewed.maxAttempts()).isEqualTo(inFlight.maxAttempts());
            assertThat(renewed.currentAttempt().attempt()).isEqualTo(1);
            assertThat(renewed.currentAttempt().startedAt())
                    .isEqualTo(inFlight.currentAttempt().startedAt());
            assertThat(renewed.currentAttempt().completedAt()).isNull();
            assertThat(renewed.currentAttempt().error()).isNull();
            assertThat(renewed.currentAttempt().auditEntryId())
                    .isEqualTo(inFlight.currentAttempt().auditEntryId());
            assertThat(renewed.currentAttempt().nextRetryAt()).isNull();

            // The old expiry instant: the reaper would have reaped the un-renewed attempt, but the
            // renewed lease is alive, so the sweep must leave the row DISPATCHING.
            clock.advanceMillis(1L);
            assertThat(clock.instant()).isEqualTo(admittedExpiry);
            assertThat(service.reapStaleDispatching()).isEqualTo(0);
            assertThat(service.get(submitted.id()).status()).isEqualTo(ContactStatus.DISPATCHING);
            assertThat((Object) readField(service, "pendingAttempts")).isEqualTo(1);
        } finally {
            dispatcher.release().countDown();
        }
    }

    /**
     * DOD-02 / REQ-05: the renewal only buys the configured lease - once the renewed deadline
     * lapses the reaper still terminalizes the attempt exactly once, on the existing
     * {@code FAILED} / {@code CONTACT_DELIVERY_LEASE_EXPIRED} path, closing the attempt's own
     * journal entry once and releasing the pending slot once.
     */
    @Test
    @DisplayName("DOD-02: the renewed lease is still reaped exactly once after it expires")
    void shouldReapRenewedLeaseExactlyOnceAfterItExpires() {
        AuditJournalService journal = newJournal();
        startService(3);
        service.setAuditJournal(journal);
        dispatcher.holdGenerations.add(1);
        try {
            ContactSubmissionResponse submitted = service.submit(request(null, "renewed then lost"));
            pollUntil(submitted.id(), ContactStatus.DISPATCHING);
            awaitCondition(() -> dispatcher.calls().size() >= 1);

            clock.advanceMillis(LEASE_SECONDS * 1000L - 1L);
            ContactSubmissionResponse renewed = service.heartbeat(submitted.id(), 1);
            Instant renewedExpiry = renewed.currentAttempt().executionLeaseExpiresAt();

            clock.advanceMillis(1L); // the old expiry: the renewal already covered it
            assertThat(service.reapStaleDispatching()).isEqualTo(0);

            clock.advanceMillis(LEASE_SECONDS * 1000L); // the renewed lease has lapsed too
            assertThat(clock.instant()).isEqualTo(renewedExpiry.plusMillis(1L));
            assertThat(service.reapStaleDispatching()).isEqualTo(1);

            ContactSubmissionResponse reaped = service.get(submitted.id());
            assertThat(reaped.status()).isEqualTo(ContactStatus.FAILED);
            assertThat(reaped.attempt()).isEqualTo(1);
            assertThat(reaped.currentAttempt().error())
                    .isEqualTo(ContactSubmissionService.CONTACT_DELIVERY_LEASE_EXPIRED);
            assertThat(reaped.currentAttempt().completedAt()).isEqualTo(clock.instant());
            assertThat((Object) readField(service, "pendingAttempts")).isEqualTo(0);

            // Exactly one success (the renewal) and exactly one failed attempt entry.
            assertThat(journal.list(10, JournalState.SUCCEEDED)).hasSize(1);
            assertThat(journal.list(10, JournalState.SUCCEEDED).get(0).operation())
                    .isEqualTo(OperationType.CONTACT_HEARTBEAT);
            assertThat(journal.list(10, JournalState.FAILED)).hasSize(1);
            assertThat(journal.list(10, JournalState.FAILED).get(0).errorCode())
                    .isEqualTo(ContactSubmissionService.CONTACT_DELIVERY_LEASE_EXPIRED);
            assertThat(journal.list(10, JournalState.PENDING)).isEmpty();

            // A second sweep is a no-op: the terminal transition happened exactly once.
            assertThat(service.reapStaleDispatching()).isEqualTo(0);
            assertThat(journal.list(10, JournalState.FAILED)).hasSize(1);
        } finally {
            dispatcher.release().countDown();
        }
    }

    /**
     * DOD-03 / REQ-03: every refusal happens before any mutation. An unknown id is a 404; the
     * {@code QUEUED}, {@code DELIVERED}, {@code FAILED}, {@code DEAD_LETTERED} and
     * {@code CANCELLED} rows are 409 on the status gate; and a live {@code DISPATCHING} attempt
     * heartbeated at the exact expiry instant is refused rather than reviving a dead lease -
     * byte-identical snapshot and journal after every refusal.
     */
    @Test
    @DisplayName("DOD-03: every non-DISPATCHING and dead-lease heartbeat is refused without mutation")
    void shouldRefuseEveryNonDispatchingAndDeadLeaseHeartbeatWithoutMutation() throws Exception {
        AuditJournalService journal = newJournal();
        startService(3);
        service.setAuditJournal(journal);

        assertThatThrownBy(() -> service.heartbeat("sub-unknown", 1))
                .isInstanceOf(ContactSubmissionNotFoundException.class);

        for (ContactStatus status : List.of(ContactStatus.QUEUED, ContactStatus.DELIVERED,
                ContactStatus.FAILED, ContactStatus.DEAD_LETTERED, ContactStatus.CANCELLED)) {
            String id = "sub-" + status;
            putSubmissionRow(id, status, 1, 2);
            ContactSubmissionResponse before = service.get(id);
            Map<String, String> rowBefore = submissionRowSnapshot();
            int pendingBefore = readField(service, "pendingAttempts");
            int journalBefore = journal.size();

            assertThatThrownBy(() -> service.heartbeat(id, 2))
                    .as("status %s", status)
                    .isInstanceOf(ContactTransitionConflictException.class)
                    .hasMessageContaining("may only be heartbeated while DISPATCHING");

            assertThat(service.get(id)).as("snapshot of %s", status).isEqualTo(before);
            assertThat(submissionRowSnapshot()).as("rows after %s", status).isEqualTo(rowBefore);
            assertThat((Object) readField(service, "pendingAttempts")).isEqualTo(pendingBefore);
            assertThat(journal.size()).as("journal after %s", status).isEqualTo(journalBefore);
        }

        // A live DISPATCHING attempt, heartbeated at the exact expiry instant: the shared strict
        // predicate means the heartbeat must lose to the reaper's mirrored `!isAfter(now)` check.
        dispatcher.holdGenerations.add(1);
        try {
            ContactSubmissionResponse live = service.submit(request("k-hb-expiry", "exact expiry"));
            pollUntil(live.id(), ContactStatus.DISPATCHING);
            clock.advance(LEASE_SECONDS); // now == executionLeaseExpiresAt
            ContactSubmissionResponse before = service.get(live.id());
            Map<String, String> rowBefore = submissionRowSnapshot();
            int journalBefore = journal.size();

            assertThatThrownBy(() -> service.heartbeat(live.id(), 1))
                    .isInstanceOf(ContactTransitionConflictException.class)
                    .hasMessageContaining("execution lease expired");

            assertThat(service.get(live.id())).isEqualTo(before);
            assertThat(submissionRowSnapshot()).isEqualTo(rowBefore);
            assertThat(journal.size()).isEqualTo(journalBefore);
            assertThat((Object) readField(service, "pendingAttempts")).isEqualTo(1);
            // The refused renewal really did not revive the lease: the reaper still reaps it.
            assertThat(service.reapStaleDispatching()).isEqualTo(1);
            assertThat(service.get(live.id()).currentAttempt().error())
                    .isEqualTo(ContactSubmissionService.CONTACT_DELIVERY_LEASE_EXPIRED);
        } finally {
            dispatcher.release().countDown();
        }
    }

    /**
     * DOD-05 / REQ-04: one bounded {@code CONTACT_HEARTBEAT} row per successful renewal, carrying
     * the caller request id and only the submission/attempt/expiry detail, while the attempt's own
     * {@code CONTACT_SUBMIT} row stays {@code PENDING} until the attempt terminalizes - it closes
     * exactly once, and no heartbeat touches it.
     */
    @Test
    @DisplayName("DOD-05: exactly one CONTACT_HEARTBEAT per renewal, with the attempt's CONTACT_SUBMIT row left PENDING")
    void shouldJournalExactlyOneContactHeartbeatPerSuccessAndLeaveContactSubmitPending() {
        AuditJournalService journal = newJournal();
        startService(3);
        service.setAuditJournal(journal);
        dispatcher.holdGenerations.add(1);
        try {
            RequestContext.set("req-submit-01");
            ContactSubmissionResponse submitted = service.submit(request("k-journal", "heartbeats"));
            pollUntil(submitted.id(), ContactStatus.DISPATCHING);

            assertThat(journal.list(10, JournalState.PENDING)).hasSize(1);
            String submitEntryId = journal.list(10, JournalState.PENDING).get(0).id();
            assertThat(journal.list(10, JournalState.PENDING).get(0).operation())
                    .isEqualTo(OperationType.CONTACT_SUBMIT);

            clock.advance(1);
            RequestContext.set("req-heartbeat-01");
            ContactSubmissionResponse first = service.heartbeat(submitted.id(), 1);
            RequestContext.clear();
            clock.advance(1);
            RequestContext.set("req-heartbeat-02");
            service.heartbeat(submitted.id(), 1);
            RequestContext.clear();

            List<AuditEntry> successes = journal.list(10, JournalState.SUCCEEDED);
            assertThat(successes).hasSize(2);
            // Newest first: pick the first renewal by its own request id, not by list position.
            AuditEntry heartbeatEntry = successes.stream()
                    .filter(entry -> "req-heartbeat-01".equals(entry.requestId()))
                    .findFirst()
                    .orElseThrow();
            assertThat(heartbeatEntry.operation()).isEqualTo(OperationType.CONTACT_HEARTBEAT);
            assertThat(heartbeatEntry.requestId()).isEqualTo("req-heartbeat-01");
            // Bounded detail only: submission id, generation and the new expiry - no payload.
            assertThat(heartbeatEntry.request().path("submissionId").asText())
                    .isEqualTo(submitted.id());
            assertThat(heartbeatEntry.request().path("attempt").asInt()).isEqualTo(1);
            assertThat(heartbeatEntry.request().path("leaseExpiresAt").asText())
                    .isEqualTo(first.currentAttempt().executionLeaseExpiresAt().toString());
            assertThat(heartbeatEntry.request().has("message")).isFalse();
            assertThat(heartbeatEntry.request().has("email")).isFalse();
            // Non-replayability is a property of the operation, not of the payload size:
            // AuditedOperations.replayInvoke refuses CONTACT_HEARTBEAT with a
            // ReplayConflictException, exactly like CONTACT_SUBMIT.

            // The attempt's own entry is untouched by renewals: same id, still PENDING.
            assertThat(journal.list(10, JournalState.PENDING)).hasSize(1);
            assertThat(journal.list(10, JournalState.PENDING).get(0).id()).isEqualTo(submitEntryId);

            dispatcher.release().countDown();
            ContactSubmissionResponse delivered = pollUntil(submitted.id(),
                    ContactStatus.DELIVERED);
            assertThat(delivered.status()).isEqualTo(ContactStatus.DELIVERED);

            AuditEntry closed = journal.find(submitEntryId).orElseThrow();
            assertThat(closed.state()).isEqualTo(JournalState.SUCCEEDED);
            assertThat(journal.list(10, JournalState.PENDING)).isEmpty();
            assertThat(journal.list(10, JournalState.SUCCEEDED)).hasSize(3);
        } finally {
            RequestContext.clear();
            dispatcher.release().countDown();
        }
    }

    /**
     * DOD-04 / REQ-03 / REQ-06: a generation fence, not a wall clock, is the authority on a late
     * heartbeat. Once the reaped attempt 1 is superseded by the retried attempt 2 (and, later, on
     * the redriven attempt after the ceiling), a heartbeat carrying the earlier generation is
     * refused with {@code 409} before any mutation: the current attempt's lease is not extended
     * and no {@code CONTACT_HEARTBEAT} audit row is written for the refused call.
     */
    @Test
    @DisplayName("DOD-04: a stale generation after retry and after redrive is fenced out without extending the live lease or writing an audit row")
    void shouldFenceStaleGenerationAfterRetryAndRedrive() {
        AuditJournalService journal = newJournal();
        startServiceWithRedrives(2, 1); // attempt ceiling 2, one redrive budget
        service.setAuditJournal(journal);
        try {
            // -- attempt 1 is admitted, then reaped, so the row is FAILED and retryable.
            dispatcher.holdGenerations.add(1);
            String id = service.submit(request("k-fence", "fencing")).id();
            pollUntil(id, ContactStatus.DISPATCHING);
            clock.advance(LEASE_SECONDS + 1L);
            assertThat(service.reapStaleDispatching()).isEqualTo(1);
            assertThat(service.get(id).status()).isEqualTo(ContactStatus.FAILED);

            // -- retry re-admits the row as attempt 2, whose lane is held so it stays DISPATCHING.
            dispatcher.holdGenerations.remove(1);
            dispatcher.rearmHold();
            dispatcher.holdGenerations.add(2);
            ContactSubmissionResponse retried = service.retry(id);
            assertThat(retried.attempt()).isEqualTo(2);
            pollUntil(id, ContactStatus.DISPATCHING);

            ContactSubmissionResponse liveAttempt = service.get(id);
            Instant leaseBefore = liveAttempt.currentAttempt().executionLeaseExpiresAt();
            Map<String, String> rowsBefore = submissionRowSnapshot();
            int journalBefore = journal.size();

            // REQ-06: the superseded generation 1 cannot renew attempt 2's lease.
            assertThatThrownBy(() -> service.heartbeat(id, 1))
                    .isInstanceOf(ContactTransitionConflictException.class)
                    .satisfies(ex -> {
                        ContactTransitionConflictException conflict =
                                (ContactTransitionConflictException) ex;
                        assertThat(conflict.status()).isEqualTo(ContactStatus.DISPATCHING);
                        assertThat(conflict.attempt()).isEqualTo(2);
                        assertThat(conflict.reason()).isEqualTo("stale attempt generation");
                    });
            assertThat(service.get(id)).isEqualTo(liveAttempt);
            assertThat(service.get(id).currentAttempt().executionLeaseExpiresAt())
                    .isEqualTo(leaseBefore);
            assertThat(submissionRowSnapshot()).isEqualTo(rowsBefore);
            assertThat(journal.size()).isEqualTo(journalBefore);
            assertThat(journal.list(10, JournalState.SUCCEEDED)).isEmpty();

            // -- the attempt ceiling turns the second lease expiry into DEAD_LETTERED, redriven
            //    once as attempt 3, whose lane is held so it stays DISPATCHING.
            dispatcher.holdGenerations.remove(2);
            clock.advance(LEASE_SECONDS + 1L);
            assertThat(service.reapStaleDispatching()).isEqualTo(1);
            pollUntil(id, ContactStatus.DEAD_LETTERED);

            dispatcher.rearmHold();
            dispatcher.holdGenerations.add(3);
            ContactSubmissionResponse redriven = service.redrive(id);
            assertThat(redriven.attempt()).isEqualTo(3);
            pollUntil(id, ContactStatus.DISPATCHING);

            ContactSubmissionResponse redrivenAttempt = service.get(id);
            Instant redrivenLease = redrivenAttempt.currentAttempt().executionLeaseExpiresAt();
            Map<String, String> redrivenRowsBefore = submissionRowSnapshot();
            int redrivenJournalBefore = journal.size();
            assertThat(journal.list(10, JournalState.SUCCEEDED)).isEmpty(); // heartbeats only

            // REQ-06: neither the reaped generation 2 nor the dead-lettered generation 1 renews it.
            for (int staleGeneration : new int[] {1, 2}) {
                int generation = staleGeneration;
                assertThatThrownBy(() -> service.heartbeat(id, generation))
                        .isInstanceOf(ContactTransitionConflictException.class)
                        .satisfies(ex -> assertThat(
                                ((ContactTransitionConflictException) ex).reason())
                                .isEqualTo("stale attempt generation"));
            }
            assertThat(service.get(id)).isEqualTo(redrivenAttempt);
            assertThat(service.get(id).currentAttempt().executionLeaseExpiresAt())
                    .isEqualTo(redrivenLease);
            assertThat(submissionRowSnapshot()).isEqualTo(redrivenRowsBefore);
            assertThat(journal.size()).isEqualTo(redrivenJournalBefore);
            assertThat(journal.list(10, JournalState.SUCCEEDED)).isEmpty();

            // The live generation still renews - the fence refuses only superseded ones.
            ContactSubmissionResponse renewed = service.heartbeat(id, 3);
            assertThat(renewed.status()).isEqualTo(ContactStatus.DISPATCHING);
            assertThat(renewed.currentAttempt().lastHeartbeatAt()).isEqualTo(clock.instant());
            assertThat(renewed.currentAttempt().executionLeaseExpiresAt())
                    .isEqualTo(clock.instant().plusSeconds(LEASE_SECONDS));
            assertThat(journal.list(10, JournalState.SUCCEEDED)).hasSize(1);
            assertThat(journal.list(10, JournalState.SUCCEEDED).get(0).operation())
                    .isEqualTo(OperationType.CONTACT_HEARTBEAT);
        } finally {
            dispatcher.release().countDown();
        }
    }

    /** Per-generation dispatcher behaviour: hold, fail, or complete; counts every call. */
    private static final class ControllableDispatcher implements ContactDispatcher {
        final ConcurrentLinkedQueue<Integer> calls = new ConcurrentLinkedQueue<>();
        /**
         * DOD-02 / REQ-03 evidence: the exact hand-off order (submission id + "@" + generation) in
         * which the dispatcher entered each attempt, so the round-robin lane order is assertable.
         */
        final ConcurrentLinkedQueue<String> dispatchOrder = new ConcurrentLinkedQueue<>();
        final Set<Integer> holdGenerations = ConcurrentHashMap.newKeySet();
        final Set<Integer> failGenerations = ConcurrentHashMap.newKeySet();
        /** Generations whose held call ended by propagating an {@link InterruptedException}. */
        final ConcurrentLinkedQueue<Integer> interruptedGenerations = new ConcurrentLinkedQueue<>();
        /** Generations whose call returned normally, i.e. the late completion really ran. */
        final ConcurrentLinkedQueue<Integer> completedGenerations = new ConcurrentLinkedQueue<>();
        /** Generations that swallowed an interrupt (only the interrupt-hostile mode). */
        final ConcurrentLinkedQueue<Integer> interruptsSeen = new ConcurrentLinkedQueue<>();
        /** {@code Thread.currentThread().isInterrupted()} sampled as the first dispatch statement. */
        final Map<Integer, Boolean> interruptedAtStart = new ConcurrentHashMap<>();
        private final ReleaseGate gate = new ReleaseGate();
        volatile boolean holdAll;
        /** {@code > 0} makes the held call swallow that many interrupts before staying blocked. */
        volatile int interruptsToIgnore;

        ControllableDispatcher() {
        }

        ReleaseGate release() {
            return gate;
        }

        /** Closes the gate again, so the next generation's holds block (a latch is one-shot). */
        void rearmHold() {
            gate.rearm();
        }

        java.util.List<Integer> calls() {
            return java.util.List.copyOf(calls);
        }

        /** The hand-off order the dispatcher actually entered, as {@code submissionId@generation}. */
        java.util.List<String> dispatchOrder() {
            return java.util.List.copyOf(dispatchOrder);
        }

        @Override
        public void dispatch(String submissionId, int generation) throws Exception {
            calls.add(generation);
            dispatchOrder.add(submissionId + "@" + generation);
            interruptedAtStart.put(generation, Thread.currentThread().isInterrupted());
            if (holdAll || holdGenerations.contains(generation)) {
                hold(generation);
            }
            if (failGenerations.contains(generation)) {
                throw new IllegalStateException("dispatcher failure for generation " + generation);
            }
            completedGenerations.add(generation);
        }

        /**
         * Holds the lane until {@link #release()} is counted down. Interrupt-responsive by
         * default (the {@link InterruptedException} is recorded and rethrown, like a dispatcher
         * that propagates it); interrupt-hostile when {@link #interruptsToIgnore} is positive —
         * that many interrupts are swallowed, then the call stays blocked until the test releases
         * it, bounded so the suite can never hang.
         */
        private void hold(int generation) throws InterruptedException {
            int ignored = 0;
            while (ignored < interruptsToIgnore) {
                try {
                    if (gate.awaitMillis(5000)) {
                        return;
                    }
                } catch (InterruptedException e) {
                    ignored++;
                    interruptsSeen.add(generation);
                }
            }
            if (interruptsToIgnore > 0) {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (gate.getCount() > 0 && System.nanoTime() < deadline) {
                    try {
                        gate.awaitMillis(50);
                    } catch (InterruptedException swallowed) {
                        interruptsSeen.add(generation); // hostile: the interrupt is discarded
                    }
                }
                return;
            }
            try {
                gate.awaitBounded();
            } catch (InterruptedException e) {
                interruptedGenerations.add(generation);
                throw e;
            }
        }
    }

    /**
     * Re-armable stand-in for a {@code CountDownLatch(1)}: a held generation blocks until the
     * gate is opened ({@link #countDown}), and a test can re-arm it ({@link #rearm}) so the next
     * section holds the following generations again - a real latch can only count down once.
     */
    private static final class ReleaseGate {
        private final Object monitor = new Object();
        private boolean open;

        /** Opens the gate: every parked hold returns. Idempotent, like a latch count-down. */
        ReleaseGate countDown() {
            synchronized (monitor) {
                open = true;
                monitor.notifyAll();
            }
            return this;
        }

        /** Closes the gate again, so the next hold blocks. */
        void rearm() {
            synchronized (monitor) {
                open = false;
            }
        }

        /** Latch-style count: 1 while the gate is closed, 0 while it is open. */
        long getCount() {
            synchronized (monitor) {
                return open ? 0 : 1;
            }
        }

        /**
         * Mimics {@code latch.await(60, SECONDS)}: one bounded wait that ends when the gate opens
         * or after 60 s; the interrupt is rethrown, so a reaper-reclaimed worker is recorded
         * exactly as before.
         */
        void awaitBounded() throws InterruptedException {
            synchronized (monitor) {
                if (!open) {
                    monitor.wait(60_000L); // one bounded wait, like latch.await(60, SECONDS)
                }
            }
        }

        /**
         * Short poll for the interrupt-hostile modes: blocks up to {@code millis} while the gate
         * is closed; returns whether the gate is open, like a timed latch await.
         */
        boolean awaitMillis(long millis) throws InterruptedException {
            synchronized (monitor) {
                if (!open) {
                    monitor.wait(millis);
                }
                return open;
            }
        }
    }

    /** Mutable clock: the service stamps every lease and heartbeat from it. */
    private static final class MutableClock extends Clock {
        private final AtomicLong epochNanos = new AtomicLong(
                Instant.parse("2026-01-01T00:00:00Z").toEpochMilli() * 1_000_000L);

        MutableClock advance(long seconds) {
            epochNanos.addAndGet(seconds * 1_000_000_000L);
            return this;
        }

        /** Millisecond precision, so a renewal "one millisecond before expiry" is expressible. */
        MutableClock advanceMillis(long millis) {
            epochNanos.addAndGet(millis * 1_000_000L);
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
