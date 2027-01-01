package com.example.utiltools.contact;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Client-scoping tests for the contact idempotency index (UTILTOOLS-244: REQ-01, REQ-02, REQ-03,
 * REQ-04, REQ-05).
 *
 * <p>The registry keys idempotency by the composite {@code (normalized client, raw key)} pair, so
 * the same raw key submitted by two different callers must never resolve to, conflict with, or
 * release the other caller's row, while every same-client rule (duplicate replay, 409 conflict,
 * single charge, single dispatch) is unchanged.</p>
 */
class ContactIdempotencyClientScopeTest {

    private static final int LEASE_SECONDS = 30;
    private static final int MAX_RETAINED = 1000;
    private static final int MAX_REDRIVES = 3;
    private static final int BACKOFF_BASE_MS = 1000;
    private static final int BACKOFF_MAX_MS = 60_000;
    private static final int RETRY_SCAN_MS = 1000;

    private final MutableClock clock = new MutableClock();
    private final List<ContactSubmissionService> services = new ArrayList<>();
    private final List<TestDispatcher> dispatchers = new ArrayList<>();

    @AfterEach
    void tearDown() {
        dispatchers.forEach(TestDispatcher::releaseAll);
        services.forEach(ContactSubmissionService::shutdown);
    }

    // ------------------------------------------------------------------
    //  DOD-02: cross-client isolation of key + payload
    // ------------------------------------------------------------------

    @Test
    @DisplayName("DOD-02: the same key and payload from two clients yield distinct submissions, "
            + "independent dispatch attempts and per-client quota charges")
    void crossClientSameKeyAndPayloadCreatesDistinctSubmissions() {
        TestDispatcher dispatcher = newDispatcher();
        dispatcher.hold = true;
        ContactSubmissionService service = startService(dispatcher, 2, 8, 0L, 3, 20);

        ContactSubmissionResponse fromA = service.submit(request("shared-key", "same payload"),
                "client-a");
        ContactSubmissionResponse fromB = service.submit(request("shared-key", "same payload"),
                "client-b");

        assertThat(fromB.id()).isNotEqualTo(fromA.id());

        // Both attempts reach the dispatcher: neither caller's submission shadowed the other.
        awaitCondition(() -> dispatcher.calls() == 2);
        assertThat(dispatcher.dispatchOrder()).containsExactlyInAnyOrder(
                fromA.id() + "@1", fromB.id() + "@1");

        // Each submission is charged to its own client's quota bucket.
        assertThat(activeSubmissionsOf(service, "client-a")).isEqualTo(1);
        assertThat(activeSubmissionsOf(service, "client-b")).isEqualTo(1);

        dispatcher.releaseAll();
        awaitStatus(service, fromA.id(), ContactStatus.DELIVERED);
        awaitStatus(service, fromB.id(), ContactStatus.DELIVERED);

        // One dispatch per submission, and the two charges are released independently.
        assertThat(dispatcher.calls()).isEqualTo(2);
        assertThat(activeSubmissions(service)).isEmpty();
        assertThat(idempotencyIndex(service))
                .containsOnlyKeys(scoped("client-a", "shared-key"), scoped("client-b", "shared-key"))
                .containsEntry(scoped("client-a", "shared-key"), fromA.id())
                .containsEntry(scoped("client-b", "shared-key"), fromB.id());
    }

    // ------------------------------------------------------------------
    //  DOD-04: conflict stays per-client, same-client replay unchanged
    // ------------------------------------------------------------------

    @Test
    @DisplayName("DOD-04: same-client key reuse with a different payload still answers "
            + "CONTACT_IDEMPOTENCY_CONFLICT, a different client using the key does not")
    void sameClientReusedKeyWithDifferentPayloadStillConflicts() {
        TestDispatcher dispatcher = newDispatcher();
        ContactSubmissionService service = startService(dispatcher, 1, 8, 0L, 3, 20);

        ContactSubmissionResponse fromA = service.submit(request("conflict-key", "payload one"),
                "client-a");
        awaitStatus(service, fromA.id(), ContactStatus.DELIVERED);
        int callsAfterA = dispatcher.calls();

        // Same client, same payload: idempotent replay, no dispatch, no charge.
        ContactSubmissionResponse replay = service.submit(request("conflict-key", "payload one"),
                "client-a");
        assertThat(replay.id()).isEqualTo(fromA.id());
        assertThat(dispatcher.calls()).isEqualTo(callsAfterA);
        assertThat(activeSubmissions(service)).isEmpty();

        // Same client, different payload: the existing 409 conflict, naming its own row.
        assertThatThrownBy(() -> service.submit(request("conflict-key", "payload two"), "client-a"))
                .isInstanceOf(ContactIdempotencyConflictException.class)
                .satisfies(error -> {
                    ContactIdempotencyConflictException conflict =
                            (ContactIdempotencyConflictException) error;
                    assertThat(conflict.idempotencyKey()).isEqualTo("conflict-key");
                    assertThat(conflict.existingSubmissionId()).isEqualTo(fromA.id());
                });

        // A different client reusing the raw key with a different payload is not conflicted.
        ContactSubmissionResponse fromB = service.submit(request("conflict-key", "payload two"),
                "client-b");
        assertThat(fromB.id()).isNotEqualTo(fromA.id());
        awaitStatus(service, fromB.id(), ContactStatus.DELIVERED);
        assertThat(dispatcher.calls()).isEqualTo(callsAfterA + 1);
        // A's row is untouched by B's submission.
        assertThat(service.get(fromA.id()).status()).isEqualTo(ContactStatus.DELIVERED);
        assertThat(idempotencyIndex(service))
                .containsEntry(scoped("client-a", "conflict-key"), fromA.id())
                .containsEntry(scoped("client-b", "conflict-key"), fromB.id());
    }

    // ------------------------------------------------------------------
    //  DOD-06: same-client duplicate regression
    // ------------------------------------------------------------------

    @Test
    @DisplayName("DOD-06: a same-client duplicate returns the original submission with no second "
            + "dispatch attempt and no extra charge")
    void sameClientDuplicateReturnsOriginalSubmissionWithoutSecondDispatch() {
        TestDispatcher dispatcher = newDispatcher();
        dispatcher.hold = true;
        ContactSubmissionService service = startService(dispatcher, 1, 8, 0L, 3, 20);

        ContactSubmissionResponse first = service.submit(request("dup-key", "one payload"),
                "client-a");
        awaitCondition(() -> dispatcher.calls() == 1);

        ContactSubmissionResponse duplicate = service.submit(request("dup-key", "one payload"),
                "client-a");

        assertThat(duplicate.id()).isEqualTo(first.id());
        assertThat(dispatcher.calls()).isEqualTo(1);
        assertThat(activeSubmissionsOf(service, "client-a")).isEqualTo(1);
        assertThat(idempotencyIndex(service)).containsOnlyKeys(scoped("client-a", "dup-key"));

        dispatcher.releaseAll();
        awaitStatus(service, first.id(), ContactStatus.DELIVERED);
        assertThat(dispatcher.calls()).isEqualTo(1);
        assertThat(activeSubmissions(service)).isEmpty();
    }

    // ------------------------------------------------------------------
    //  DOD-08: rollback, eviction and purge ownership
    // ------------------------------------------------------------------

    @Test
    @DisplayName("DOD-08: rollback, retention eviction and purge remove only the owning client's "
            + "composite mapping; the other client's key still resolves to its untouched row")
    void purgeAndEvictionRemoveOnlyTheOwningClientMapping() {
        // --- refused admission leaves no composite mapping ---------------------------------------
        TestDispatcher held = newDispatcher();
        held.hold = true;
        ContactSubmissionService quotaService = startService(held, 1, 8, 0L, 3, 1);
        ContactSubmissionResponse admitted = quotaService.submit(request(null, "held"), "client-a");
        awaitCondition(() -> held.calls() == 1);
        assertThat(activeSubmissionsOf(quotaService, "client-a")).isEqualTo(1);

        assertThatThrownBy(() -> quotaService.submit(request("refused-key", "refused"), "client-a"))
                .isInstanceOf(ContactQuotaExceededException.class);
        assertThat(idempotencyIndex(quotaService)).isEmpty();
        assertThat(submissionRegistry(quotaService)).containsOnlyKeys(admitted.id());
        assertThat(activeSubmissionsOf(quotaService, "client-a")).isEqualTo(1);

        held.releaseAll();
        awaitStatus(quotaService, admitted.id(), ContactStatus.DELIVERED);
        assertThat(activeSubmissions(quotaService)).isEmpty();

        // --- retention eviction of A's row --------------------------------------------------------
        TestDispatcher fast = newDispatcher();
        ContactSubmissionService retentionService = startService(fast, 2, 8, 300L, 3, 20);

        ContactSubmissionResponse retainedA = retentionService.submit(
                request("evict-key", "payload"), "client-a");
        awaitStatus(retentionService, retainedA.id(), ContactStatus.DELIVERED);
        clock.advance(400);
        ContactSubmissionResponse retainedB = retentionService.submit(
                request("evict-key", "payload"), "client-b");
        assertThat(retainedB.id()).isNotEqualTo(retainedA.id());
        awaitStatus(retentionService, retainedB.id(), ContactStatus.DELIVERED);
        retentionService.evictExpiredSubmissions(clock.instant());

        // A's row is past retention and gone; B's is still inside the window.
        assertThat(submissionRegistry(retentionService)).doesNotContainKey(retainedA.id());
        assertThatThrownBy(() -> retentionService.get(retainedA.id()))
                .isInstanceOf(ContactSubmissionNotFoundException.class);
        assertThat(idempotencyIndex(retentionService))
                .containsOnlyKeys(scoped("client-b", "evict-key"))
                .containsEntry(scoped("client-b", "evict-key"), retainedB.id());

        // B's raw key still replays B's untouched row with no extra dispatch.
        int callsBeforeReplay = fast.calls();
        assertThat(retentionService.submit(request("evict-key", "payload"), "client-b").id())
                .isEqualTo(retainedB.id());
        assertThat(fast.calls()).isEqualTo(callsBeforeReplay);
        assertThat(retentionService.get(retainedB.id()).attempt()).isEqualTo(1);

        // A's raw key is reusable and lands under A's own namespace again.
        ContactSubmissionResponse reusedA = retentionService.submit(
                request("evict-key", "payload"), "client-a");
        assertThat(reusedA.id()).isNotEqualTo(retainedA.id()).isNotEqualTo(retainedB.id());
        awaitStatus(retentionService, reusedA.id(), ContactStatus.DELIVERED);

        // --- purge of A's dead-lettered row --------------------------------------------------------
        TestDispatcher failing = newDispatcher();
        failing.fail = true;
        ContactSubmissionService purgeService = startService(failing, 1, 8, 0L, 1, 20);

        ContactSubmissionResponse deadA = purgeService.submit(request("purge-key", "payload"),
                "client-a");
        awaitStatus(purgeService, deadA.id(), ContactStatus.DEAD_LETTERED);

        failing.fail = false;
        int callsBeforeB = failing.calls();
        ContactSubmissionResponse liveB = purgeService.submit(request("purge-key", "payload"),
                "client-b");
        assertThat(liveB.id()).isNotEqualTo(deadA.id());
        awaitStatus(purgeService, liveB.id(), ContactStatus.DELIVERED);
        assertThat(failing.calls()).isEqualTo(callsBeforeB + 1);

        purgeService.purge(deadA.id(), 1);

        assertThat(submissionRegistry(purgeService)).doesNotContainKey(deadA.id());
        assertThatThrownBy(() -> purgeService.get(deadA.id()))
                .isInstanceOf(ContactSubmissionNotFoundException.class);
        assertThat(idempotencyIndex(purgeService))
                .containsOnlyKeys(scoped("client-b", "purge-key"))
                .containsEntry(scoped("client-b", "purge-key"), liveB.id());
        // B's row is untouched by A's purge.
        assertThat(purgeService.get(liveB.id()).status()).isEqualTo(ContactStatus.DELIVERED);
        assertThat(purgeService.get(liveB.id()).attempt()).isEqualTo(1);

        // B's mapping still resolves; A's raw key is reusable.
        int callsAfterPurge = failing.calls();
        assertThat(purgeService.submit(request("purge-key", "payload"), "client-b").id())
                .isEqualTo(liveB.id());
        assertThat(failing.calls()).isEqualTo(callsAfterPurge);

        ContactSubmissionResponse reusedAfterPurge = purgeService.submit(
                request("purge-key", "payload"), "client-a");
        assertThat(reusedAfterPurge.id()).isNotEqualTo(deadA.id()).isNotEqualTo(liveB.id());
        awaitStatus(purgeService, reusedAfterPurge.id(), ContactStatus.DELIVERED);
    }

    // ------------------------------------------------------------------
    //  DOD-09: concurrency, cross-client and same-client
    // ------------------------------------------------------------------

    @Test
    @DisplayName("DOD-09: concurrent submissions with one raw key are single-winner per client — "
            + "two clients get two rows, one client gets exactly one row, charge and dispatch")
    void concurrentSameKeyIsSingleWinnerPerClientOnly() throws Exception {
        TestDispatcher dispatcher = newDispatcher();
        dispatcher.hold = true;
        // Four worker lanes, so the held dispatches never mask a would-be duplicate attempt.
        ContactSubmissionService service = startService(dispatcher, 4, 16, 0L, 3, 20);

        // --- cross-client race: two distinct rows, two dispatch attempts --------------------------
        CyclicBarrier crossBarrier = new CyclicBarrier(2);
        ExecutorService crossPool = Executors.newFixedThreadPool(2);
        try {
            Future<ContactSubmissionResponse> a = crossPool.submit(() -> {
                crossBarrier.await(5, TimeUnit.SECONDS);
                return service.submit(request("race-key", "same payload"), "client-a");
            });
            Future<ContactSubmissionResponse> b = crossPool.submit(() -> {
                crossBarrier.await(5, TimeUnit.SECONDS);
                return service.submit(request("race-key", "same payload"), "client-b");
            });

            String idA = a.get(10, TimeUnit.SECONDS).id();
            String idB = b.get(10, TimeUnit.SECONDS).id();

            assertThat(idA).isNotEqualTo(idB);
            assertThat(submissionRegistry(service)).containsOnlyKeys(idA, idB);
            assertThat(idempotencyIndex(service))
                    .containsEntry(scoped("client-a", "race-key"), idA)
                    .containsEntry(scoped("client-b", "race-key"), idB);
            awaitCondition(() -> dispatcher.calls() == 2);
            assertThat(dispatcher.dispatchOrder()).containsExactlyInAnyOrder(idA + "@1", idB + "@1");
        } finally {
            crossPool.shutdownNow();
        }

        // --- same-client race: exactly one row, one charge, one dispatch --------------------------
        int threads = 8;
        CyclicBarrier sameBarrier = new CyclicBarrier(threads);
        ExecutorService samePool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<ContactSubmissionResponse>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(samePool.submit(() -> {
                    sameBarrier.await(5, TimeUnit.SECONDS);
                    return service.submit(request("single-winner-key", "same payload"), "client-a");
                }));
            }
            List<String> ids = new ArrayList<>();
            for (Future<ContactSubmissionResponse> future : futures) {
                ids.add(future.get(10, TimeUnit.SECONDS).id());
            }

            assertThat(ids).containsOnly(ids.get(0));
            assertThat(activeSubmissionsOf(service, "client-a")).isEqualTo(2); // its race-key row + this one
            assertThat(idempotencyIndex(service))
                    .containsEntry(scoped("client-a", "single-winner-key"), ids.get(0));

            awaitCondition(() -> dispatcher.calls() == 3); // two race rows + the single winner
            int callsBeforeRelease = dispatcher.calls();
            assertThat(callsBeforeRelease).isEqualTo(3);
            dispatcher.releaseAll();

            awaitStatus(service, ids.get(0), ContactStatus.DELIVERED);
            assertThat(dispatcher.calls()).isEqualTo(3);
            assertThat(activeSubmissions(service)).isEmpty();
        } finally {
            samePool.shutdownNow();
        }
    }

    // ------------------------------------------------------------------
    //  DOD-10: the composite's client component is the quota/gate bucket key
    // ------------------------------------------------------------------

    @Test
    @DisplayName("DOD-10: the composite client component equals the quota and gate bucket for "
            + "named, blank and null callers (null -> unknown, blank verbatim)")
    void compositeClientComponentMatchesQuotaBucket() {
        TestDispatcher dispatcher = newDispatcher();
        dispatcher.hold = true;
        ContactSubmissionService service = startService(dispatcher, 1, 16, 0L, 3, 20);

        ContactSubmissionResponse fromNull = service.submit(request("null-key", "null client"),
                null);
        ContactSubmissionResponse fromBlank = service.submit(request("blank-key", "blank client"),
                "");
        ContactSubmissionResponse fromNamed = service.submit(request("named-key", "named client"),
                "client-a");

        Map<String, Integer> buckets = activeSubmissions(service);
        assertThat(buckets).containsOnlyKeys("unknown", "", "client-a");
        assertThat(buckets.get("unknown")).isEqualTo(1);
        assertThat(buckets.get("")).isEqualTo(1);
        assertThat(buckets.get("client-a")).isEqualTo(1);

        Map<ContactSubmissionService.ClientScopedKey, String> index = idempotencyIndex(service);
        assertThat(index)
                .containsEntry(scoped("unknown", "null-key"), fromNull.id())
                .containsEntry(scoped("", "blank-key"), fromBlank.id())
                .containsEntry(scoped("client-a", "named-key"), fromNamed.id());
        assertThat(clientComponents(index))
                .containsExactlyInAnyOrderElementsOf(buckets.keySet())
                .containsExactlyInAnyOrder("unknown", "", "client-a");

        dispatcher.releaseAll();
        awaitStatus(service, fromNull.id(), ContactStatus.DELIVERED);
        awaitStatus(service, fromBlank.id(), ContactStatus.DELIVERED);
        awaitStatus(service, fromNamed.id(), ContactStatus.DELIVERED);
        assertThat(activeSubmissions(service)).isEmpty();
    }

    // ------------------------------------------------------------------
    //  Helpers
    // ------------------------------------------------------------------

    private TestDispatcher newDispatcher() {
        TestDispatcher dispatcher = new TestDispatcher();
        dispatchers.add(dispatcher);
        return dispatcher;
    }

    private ContactSubmissionService startService(TestDispatcher dispatcher, int workerCount,
            int queueCapacity, long retentionSeconds, int maxAttempts, int maxActivePerClient) {
        ContactSubmissionService service = new ContactSubmissionService(dispatcher, workerCount,
                queueCapacity, retentionSeconds, maxAttempts, LEASE_SECONDS, MAX_RETAINED, 0, clock,
                BACKOFF_BASE_MS, BACKOFF_MAX_MS, RETRY_SCAN_MS, MAX_REDRIVES, maxActivePerClient);
        services.add(service);
        return service;
    }

    private static ContactSubmissionRequest request(String key, String message) {
        return new ContactSubmissionRequest("Ada", "ada@example.com", message, key);
    }

    private static ContactSubmissionService.ClientScopedKey scoped(String clientKey,
            String idempotencyKey) {
        return new ContactSubmissionService.ClientScopedKey(clientKey, idempotencyKey);
    }

    private static List<String> clientComponents(
            Map<ContactSubmissionService.ClientScopedKey, String> index) {
        List<String> clients = new ArrayList<>();
        index.keySet().forEach(key -> clients.add(key.clientKey()));
        return clients;
    }

    /** The live private idempotency index, keyed by the composite (client, key) pair. */
    private static Map<ContactSubmissionService.ClientScopedKey, String> idempotencyIndex(
            ContactSubmissionService service) {
        return new LinkedHashMap<>(readField(service, "idempotencyIndex"));
    }

    /** The live private submission registry, as raw rows. */
    private static Map<String, Object> submissionRegistry(ContactSubmissionService service) {
        return new LinkedHashMap<>(readField(service, "submissions"));
    }

    /** The per-client quota buckets the admission gate counts against. */
    private static Map<String, Integer> activeSubmissions(ContactSubmissionService service) {
        return new LinkedHashMap<>(readField(service, "activeSubmissions"));
    }

    private static int activeSubmissionsOf(ContactSubmissionService service, String client) {
        Integer count = activeSubmissions(service).get(client);
        return count == null ? 0 : count;
    }

    @SuppressWarnings("unchecked")
    private static <T> T readField(Object target, String name) {
        try {
            Field field = target.getClass().getDeclaredField(name);
            field.setAccessible(true);
            return (T) field.get(target);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("cannot read field " + name, e);
        }
    }

    private static void awaitStatus(ContactSubmissionService service, String submissionId,
            ContactStatus expected) {
        awaitCondition(() -> {
            try {
                return service.get(submissionId).status() == expected;
            } catch (ContactSubmissionNotFoundException e) {
                return false;
            }
        });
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

    /** Controllable dispatcher: records every attempt and can hold or fail it. */
    private static final class TestDispatcher implements ContactDispatcher {

        final ConcurrentLinkedQueue<String> order = new ConcurrentLinkedQueue<>();
        private final AtomicInteger callCount = new AtomicInteger();
        private final Semaphore releases = new Semaphore(0);
        volatile boolean hold;
        volatile boolean fail;

        @Override
        public void dispatch(String submissionId, int generation) throws Exception {
            callCount.incrementAndGet();
            order.add(submissionId + "@" + generation);
            if (hold) {
                if (!releases.tryAcquire(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("held dispatch never released");
                }
            }
            if (fail) {
                throw new IllegalStateException("dispatcher failure for generation " + generation);
            }
        }

        int calls() {
            return callCount.get();
        }

        List<String> dispatchOrder() {
            return List.copyOf(order);
        }

        void releaseAll() {
            releases.release(1024);
        }
    }

    /** Mutable clock, so the retention window is deterministic. */
    private static final class MutableClock extends Clock {

        private final AtomicLong epochNanos = new AtomicLong(
                Instant.parse("2026-01-01T00:00:00Z").toEpochMilli() * 1_000_000L);

        void advance(long seconds) {
            epochNanos.addAndGet(seconds * 1_000_000_000L);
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
