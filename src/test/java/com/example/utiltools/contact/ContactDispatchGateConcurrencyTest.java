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
import java.util.LinkedHashMap;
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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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

    /**
     * DOD-03 / REQ-03 / REQ-04 / REQ-06: one client's per-client suspend races {@code submit},
     * {@code retry} and {@code redrive} for that same client. Whatever the interleaving, once the
     * suspend returns nothing more is admitted for that client - 25 late submissions, a late
     * retry and a late redrive are all refused with 409 {@code CONTACT_DISPATCH_SUSPENDED} and
     * reserve no capacity, write no idempotency mapping, no row and no journal entry - while a
     * different client keeps being admitted both during and after the race.
     */
    @Test
    @DisplayName("REQ-06/DOD-03: a per-client suspend racing submit/retry/redrive admits nothing for that client afterwards while another client keeps being admitted")
    void perClientSuspendRacingAdmissionsReservesNoCapacity()
            throws Exception {
        startGateService(2, 256, 3, 64);
        AuditJournalService journal = newJournal();
        service.setAuditJournal(journal);

        // The selector row, plus one candidate per racing admission path: a retry-due FAILED row
        // and a DEAD_LETTERED row, so submit, retry and redrive all meet the same fence.
        ContactSubmissionResponse selector = deliveredRow("k-alpha-selector", "client-alpha");
        List<String> retryCandidates = new ArrayList<>();
        List<String> redriveCandidates = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            retryCandidates.add(failedRow("k-alpha-retry-" + i, "client-alpha").id());
            redriveCandidates.add(deadLetteredRow("k-alpha-redrive-" + i, "client-alpha").id());
        }
        String spareRetry = failedRow("k-alpha-spare-retry", "client-alpha").id();
        String spareRedrive = deadLetteredRow("k-alpha-spare-redrive", "client-alpha").id();
        int preRaceRows = submissionRegistry().size();
        assertThat(preRaceRows).isEqualTo(11);

        dispatcher.holdAll = true;
        int threads = 4;
        ExecutorService callers = Executors.newFixedThreadPool(threads * 2);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Race>> alphaRaces = new ArrayList<>();
        List<Future<Race>> betaRaces = new ArrayList<>();
        try {
            for (int t = 0; t < threads; t++) {
                final int id = t;
                final String retryId = retryCandidates.get(t);
                final String redriveId = redriveCandidates.get(t);
                alphaRaces.add(callers.submit(() -> {
                    Race race = new Race();
                    start.await();
                    for (int n = 0; n < 2; n++) {
                        final int attemptIndex = n;
                        race.submitAttempt(() -> service.submit(
                                request("k-alpha-race-" + id + "-" + attemptIndex, "racing suspend"),
                                "client-alpha"));
                    }
                    race.attempt(() -> service.retry(retryId));
                    race.attempt(() -> service.redrive(redriveId));
                    return race;
                }));
                betaRaces.add(callers.submit(() -> {
                    Race race = new Race();
                    start.await();
                    for (int n = 0; n < 4; n++) {
                        final int attemptIndex = n;
                        race.attempt(() -> service.submit(
                                request("k-beta-race-" + id + "-" + attemptIndex, "unaffected client"),
                                "client-beta"));
                    }
                    return race;
                }));
            }
            start.countDown();
            ContactClientDispatchGateResponse gate =
                    service.suspendClientDispatch(selector.id(), "racing noisy sender");
            Instant gateAt = gate.suspendedAt();

            int alphaAdmitted = 0;
            int alphaSubmitted = 0;
            int alphaRefused = 0;
            for (Future<Race> outcome : alphaRaces) {
                Race race = outcome.get(30, TimeUnit.SECONDS);
                for (ContactSubmissionResponse admitted : race.admitted) {
                    assertThat(service.get(admitted.id()).status())
                            .isEqualTo(ContactStatus.DISPATCHING);
                    alphaAdmitted++;
                }
                // Only an admitted submit adds a registry row: an admitted retry or redrive
                // re-admits the candidate row that was already registered before the race.
                alphaSubmitted += race.admittedSubmits.size();
                for (Throwable thrown : race.refused) {
                    assertThat(thrown).isInstanceOf(ContactDispatchSuspendedException.class);
                    assertThat(((ContactDispatchSuspendedException) thrown).suspendedAt())
                            .isEqualTo(gateAt);
                    alphaRefused++;
                }
            }
            // 2 submits + 1 retry + 1 redrive per racing thread: each one was either admitted
            // before the suspend returned or refused by it, never parked half-way.
            assertThat(alphaAdmitted + alphaRefused).isEqualTo(threads * 4);

            int betaAdmitted = 0;
            for (Future<Race> outcome : betaRaces) {
                Race race = outcome.get(30, TimeUnit.SECONDS);
                assertThat(race.refused).isEmpty();
                for (ContactSubmissionResponse admitted : race.admitted) {
                    assertThat(service.get(admitted.id()).status())
                            .isEqualTo(ContactStatus.DISPATCHING);
                    betaAdmitted++;
                }
            }
            assertThat(betaAdmitted).isEqualTo(threads * 4);
            assertThat(submissionRegistry())
                    .hasSize(preRaceRows + alphaSubmitted + betaAdmitted);

            // ---- After the suspend returned: nothing more is admitted for that client.
            int rowsAtGate = submissionRegistry().size();
            int journalAtGate = journal.size();
            int idempotencyAtGate = idempotencyIndex().size();
            Object pendingAtGate = readField(service, "pendingAttempts");
            int alphaQuotaAtGate = activeSubmissionsOf("client-alpha");
            Map<String, String> rowsSnapshotAtGate = rowSnapshot();

            for (int n = 0; n < 25; n++) {
                final int late = n;
                assertThatThrownBy(() -> service.submit(
                        request("k-alpha-late-" + late, "late admission"), "client-alpha"))
                        .isInstanceOf(ContactDispatchSuspendedException.class)
                        .satisfies(thrown -> assertThat(
                                ((ContactDispatchSuspendedException) thrown).suspendedAt())
                                .isEqualTo(gateAt));
            }
            assertThatThrownBy(() -> service.retry(spareRetry))
                    .isInstanceOf(ContactDispatchSuspendedException.class)
                    .satisfies(thrown -> assertThat(
                            ((ContactDispatchSuspendedException) thrown).suspendedAt())
                            .isEqualTo(gateAt));
            assertThatThrownBy(() -> service.redrive(spareRedrive))
                    .isInstanceOf(ContactDispatchSuspendedException.class)
                    .satisfies(thrown -> assertThat(
                            ((ContactDispatchSuspendedException) thrown).suspendedAt())
                            .isEqualTo(gateAt));

            assertThat(submissionRegistry()).hasSize(rowsAtGate);
            assertThat(rowSnapshot()).isEqualTo(rowsSnapshotAtGate);
            assertThat(journal.size()).isEqualTo(journalAtGate);
            assertThat(idempotencyIndex()).hasSize(idempotencyAtGate);
            for (int n = 0; n < 25; n++) {
                assertThat(idempotencyIndex()).doesNotContainKey("k-alpha-late-" + n);
            }
            assertThat((Object) readField(service, "pendingAttempts")).isEqualTo(pendingAtGate);
            assertThat(activeSubmissionsOf("client-alpha")).isEqualTo(alphaQuotaAtGate);
            Map<String, Object> gates = readField(service, "clientDispatchSuspensions");
            assertThat(gates).as("only the raced client is gated").containsOnlyKeys("client-alpha");

            // ---- A different client is still admitted while the gate is live.
            ContactSubmissionResponse gamma = service.submit(
                    request("k-gamma-late", "unaffected client"), "client-gamma");
            assertThat(service.get(gamma.id()).status()).isEqualTo(ContactStatus.DISPATCHING);
            assertThat(submissionRegistry()).hasSize(rowsAtGate + 1);

            // ---- Resume: the gate map is empty again and every already-admitted attempt drains.
            assertThat(service.resumeClientDispatch(gate.suspensionId()).suspended()).isFalse();
            assertThat(service.clientDispatchGates()).isEmpty();
            dispatcher.holdAll = false;
            dispatcher.release();
            awaitCondition(() -> Integer.valueOf(0).equals(readField(service, "pendingAttempts")));
            for (String id : submissionRegistry().keySet()) {
                assertThat(service.get(id).status()).isIn(ContactStatus.DELIVERED,
                        ContactStatus.FAILED, ContactStatus.DEAD_LETTERED);
            }
            // The refused rows were never admitted, so they keep the shape the gate found them in.
            assertThat(service.get(spareRetry).status()).isEqualTo(ContactStatus.FAILED);
            assertThat(service.get(spareRedrive).status()).isEqualTo(ContactStatus.DEAD_LETTERED);
            assertThat(service.get(spareRetry).attempt()).isEqualTo(1);
            assertThat(service.get(spareRedrive).attempt()).isEqualTo(3);
            assertThat((Object) readField(submissionRegistry().get(spareRedrive), "redrives"))
                    .isEqualTo(0);
        } finally {
            callers.shutdownNow();
        }
    }

    // ---------------------------------------------------------------------
    //  Harness
    // ---------------------------------------------------------------------

    /** One racing thread's outcome: what it admitted and what was refused. */
    private static final class Race {
        final List<ContactSubmissionResponse> admitted = new ArrayList<>();
        /** The admitted attempts that created a registry row (submit only, not retry/redrive). */
        final List<ContactSubmissionResponse> admittedSubmits = new ArrayList<>();
        final List<Throwable> refused = new ArrayList<>();

        void attempt(java.util.function.Supplier<ContactSubmissionResponse> call) {
            try {
                admitted.add(call.get());
            } catch (Throwable thrown) {
                refused.add(thrown);
            }
        }

        void submitAttempt(java.util.function.Supplier<ContactSubmissionResponse> call) {
            try {
                ContactSubmissionResponse response = call.get();
                admitted.add(response);
                admittedSubmits.add(response);
            } catch (Throwable thrown) {
                refused.add(thrown);
            }
        }
    }

    /** A delivered row owned by {@code client}. */
    private ContactSubmissionResponse deliveredRow(String key, String client) {
        ContactSubmissionResponse submitted = service.submit(request(key, "candidate " + key), client);
        return pollUntil(submitted.id(), ContactStatus.DELIVERED);
    }

    /** White-box: a delivered row reshaped into the retry-due FAILED shape (the road for retry). */
    private ContactSubmissionResponse failedRow(String key, String client) {
        ContactSubmissionResponse delivered = deliveredRow(key, client);
        Object row = submissionRegistry().get(delivered.id());
        setField(row, "status", ContactStatus.FAILED);
        setField(row, "attempt", 1);
        setField(row, "nextRetryAt", clock.instant());
        setField(row, "error", "attempt 1 failed");
        return service.get(delivered.id());
    }

    /** White-box: a delivered row reshaped into DEAD_LETTERED (the road for redrive). */
    private ContactSubmissionResponse deadLetteredRow(String key, String client) {
        ContactSubmissionResponse delivered = deliveredRow(key, client);
        Object row = submissionRegistry().get(delivered.id());
        setField(row, "status", ContactStatus.DEAD_LETTERED);
        setField(row, "attempt", 3);
        setField(row, "maxAttempts", 3);
        setField(row, "error", "attempt 3 failed");
        return service.get(delivered.id());
    }

    /** Every row's observable state, so a purity assertion is a single map comparison. */
    private Map<String, String> rowSnapshot() {
        Map<String, String> rows = new java.util.LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : submissionRegistry().entrySet()) {
            Object row = entry.getValue();
            rows.put(entry.getKey(), readField(row, "status") + "|" + readField(row, "attempt")
                    + "|" + readField(row, "redrives") + "|" + readField(row, "maxAttempts")
                    + "|" + readField(row, "error") + "|" + readField(row, "executionLeaseExpiresAt")
                    + "|" + readField(row, "lastHeartbeatAt") + "|" + readField(row, "nextRetryAt"));
        }
        return rows;
    }

    private static void setField(Object target, String name, Object value) {
        try {
            Field field = target.getClass().getDeclaredField(name);
            field.setAccessible(true);
            field.set(target, value);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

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

    /**
     * The live {@code idempotencyIndex}, projected to (caller-supplied key -> submission id). Every
     * caller is single-client, so dropping the composite client component is lossless.
     */
    private Map<String, String> idempotencyIndex() {
        Map<ContactSubmissionService.ClientScopedKey, String> index =
                readField(service, "idempotencyIndex");
        Map<String, String> byKey = new LinkedHashMap<>();
        index.forEach((scoped, submissionId) -> byKey.put(scoped.idempotencyKey(), submissionId));
        return byKey;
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
