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
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Service-level tests for client-fair automatic retry admission (REQ-01..REQ-04): plain JUnit 5 +
 * AssertJ, no Spring context, a mutable clock and a controllable dispatcher.
 *
 * <p>They pin the invariant the scanner now holds — while two or more clients have due eligible
 * retries and capacity remains, no client receives a second automatic-retry admission in a scan
 * before every other eligible client has had one turn, the rotation persists across scans, and a
 * refused client is skipped without consuming another client's turn or deferring a row that was
 * never attempted.</p>
 */
class ContactRetryFairnessTest {

    private static final int LEASE_SECONDS = 30;

    private final MutableClock clock = new MutableClock();
    private FairDispatcher dispatcher;
    private ContactSubmissionService service;
    private int holderSeq;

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
     * DOD-01 / REQ-01, REQ-02: with room for exactly one admission per scan, two clients holding
     * due {@code FAILED} retries alternate A, B, A, B across successive scans instead of the
     * first-inserted client being served every time.
     */
    @Test
    @DisplayName("REQ-01/REQ-02/DOD-01: a one-slot scan alternates clients A, B, A, B instead of always serving the first-inserted client")
    void blockingDispatcherCapacityOneAlternatesClientsAcrossScans() {
        startFairService(1, 2, 6, 1, 20); // 3 pending slots, 1s constant backoff
        ContactSubmissionResponse a = failOnce("a-1", "client-a");
        ContactSubmissionResponse b = failOnce("b-1", "client-b");

        String[] expectedAdmittedClient = {"client-a", "client-b", "client-a", "client-b"};
        for (int scan = 0; scan < expectedAdmittedClient.length; scan++) {
            // Two held attempts leave room for exactly one admission in this scan, and the clock
            // move makes both clients' retries due again so insertion order alone would always
            // pick client-a first.
            parkHolders(2);
            clock.advance(2);
            int beforeA = service.get(a.id()).attempt();
            int beforeB = service.get(b.id()).attempt();

            assertThat(service.retryDueSubmissions(clock.instant())).isEqualTo(1);

            boolean aAdmitted = service.get(a.id()).attempt() > beforeA;
            boolean bAdmitted = service.get(b.id()).attempt() > beforeB;
            assertThat(aAdmitted ^ bAdmitted)
                    .as("scan %d admitted exactly one of the two due clients", scan)
                    .isTrue();
            assertThat(aAdmitted ? "client-a" : "client-b")
                    .as("scan %d admitted client", scan)
                    .isEqualTo(expectedAdmittedClient[scan]);
            // The other client's row was never attempted or deferred in this scan.
            assertThat(aAdmitted ? service.get(b.id()).attempt() : service.get(a.id()).attempt())
                    .isEqualTo(aAdmitted ? beforeB : beforeA);
            assertThat((Object) readField(service, "retryRotationCursor"))
                    .isEqualTo(expectedAdmittedClient[scan]);

            // Let the admitted attempt run (it fails again) so every slot returns for the next scan.
            dispatcher.release();
            awaitCondition(() -> pendingAttempts() == 0);
        }
    }

    /**
     * DOD-02 / REQ-01, REQ-03: with room for two admissions, client A's three due retries and
     * client B's single due retry get one admission each — A's first and B's first — and A's
     * second due row is never admitted ahead of B's first.
     */
    @Test
    @DisplayName("REQ-01/REQ-03/DOD-02: a two-slot scan admits A's first and B's first due rows, not A's first and second")
    void capacityTwoAdmitsBothClientsFirstRetryBeforeAnySecond() {
        startFairService(1, 2, 6, 1, 20); // 3 pending slots, 1s constant backoff
        ContactSubmissionResponse a1 = failOnce("a-1", "client-a");
        ContactSubmissionResponse a2 = failOnce("a-2", "client-a");
        ContactSubmissionResponse a3 = failOnce("a-3", "client-a");
        ContactSubmissionResponse b1 = failOnce("b-1", "client-b");

        parkHolders(1); // one held attempt leaves exactly two free slots
        clock.advance(2);
        Instant scanNow = clock.instant();
        Instant a3Due = (Instant) rowField(a3.id(), "nextRetryAt");

        assertThat(service.retryDueSubmissions(scanNow)).isEqualTo(2);

        // client-a's first due row and client-b's only due row were admitted.
        assertThat(service.get(a1.id()).attempt()).isEqualTo(2);
        assertThat(service.get(a1.id()).status()).isEqualTo(ContactStatus.DISPATCHING);
        assertThat(service.get(b1.id()).attempt()).isEqualTo(2);
        assertThat(service.get(b1.id()).status()).isEqualTo(ContactStatus.DISPATCHING);

        // client-a's second due row was only reached in round 2, after every client had a turn:
        // it ran into the full registry, was deferred on the existing backoff and never admitted.
        assertThat(service.get(a2.id()).attempt()).isEqualTo(1);
        assertThat(service.get(a2.id()).status()).isEqualTo(ContactStatus.FAILED);
        assertThat((Instant) rowField(a2.id(), "nextRetryAt")).isEqualTo(scanNow.plusSeconds(1));
        // client-a's third due row was never even attempted.
        assertThat(service.get(a3.id()).attempt()).isEqualTo(1);
        assertThat((Instant) rowField(a3.id(), "nextRetryAt")).isEqualTo(a3Due);
    }

    /**
     * DOD-03 / REQ-03: a client blocked by its closed per-client dispatch gate is skipped for the
     * rest of the scan, its row is deferred on the existing backoff, the other client is admitted
     * in the same scan, and the skipped candidate opens no {@code CONTACT_SUBMIT} journal entry.
     */
    @Test
    @DisplayName("REQ-03/DOD-03: a closed per-client gate defers only that client; the other client is admitted in the same scan")
    void gateBlockedClientIsSkippedAndOtherClientAdmittedInSameScan() {
        startFairService(1, 2, 6, 2, 20); // 2s constant backoff
        AuditJournalService journal = newJournal();
        service.setAuditJournal(journal);
        ContactSubmissionResponse a = failOnce("a-1", "client-a");
        ContactSubmissionResponse b = failOnce("b-1", "client-b");

        // client-a's own due row is the selector its gate opens through.
        assertThat(service.suspendClientDispatch(a.id(), "blocked client a").suspended()).isTrue();
        // client-b's admitted retry delivers once released.
        dispatcher.succeedIds.add(b.id());
        int journalBefore = journal.size();
        int failedRowsBefore = journal.list(20, JournalState.FAILED).size();
        dispatcher.holdDispatches();
        clock.advance(2);
        Instant scanNow = clock.instant();

        assertThat(service.retryDueSubmissions(scanNow)).isEqualTo(1);

        // client-a: deferred on the existing backoff, no attempt spent, no backoff on anyone else.
        assertThat(service.get(a.id()).status()).isEqualTo(ContactStatus.FAILED);
        assertThat(service.get(a.id()).attempt()).isEqualTo(1);
        assertThat((Instant) rowField(a.id(), "nextRetryAt")).isEqualTo(scanNow.plusSeconds(2));
        // client-b: admitted in the same scan and the only charge the scan made.
        assertThat(service.get(b.id()).attempt()).isEqualTo(2);
        assertThat(service.get(b.id()).status()).isNotEqualTo(ContactStatus.FAILED);
        assertThat(pendingAttempts()).isEqualTo(1);
        // The skipped candidate opened (and closed) no journal entry at all.
        assertThat(journal.size()).isEqualTo(journalBefore + 1);
        assertThat(journal.list(20, JournalState.FAILED)).hasSize(failedRowsBefore);
        assertThat(journal.list(20, JournalState.PENDING)).hasSize(1);
        // The rotation moved past the admitted client.
        assertThat((Object) readField(service, "retryRotationCursor")).isEqualTo("client-b");

        dispatcher.release();
        pollUntil(b.id(), ContactStatus.DELIVERED);
    }

    /**
     * DOD-04 / REQ-03: the quota variant of DOD-03 — a client at {@code
     * maxActiveSubmissionsPerClient} is refused with {@code CONTACT_QUOTA_EXCEEDED}, skipped for
     * the rest of that scan (its remaining due rows are left completely untouched), while the other
     * client is admitted in the same scan and no attempt is consumed on the refused client.
     */
    @Test
    @DisplayName("REQ-03/DOD-04: a client at its quota is skipped for the rest of the scan while the other client is admitted")
    void quotaExhaustedClientIsSkippedAndOtherClientAdmittedInSameScan() {
        startFairService(1, 2, 6, 2, 2); // 3 pending slots, quota 2 live rows per client
        AuditJournalService journal = newJournal();
        service.setAuditJournal(journal);
        ContactSubmissionResponse a1 = failOnce("a-1", "client-a");
        ContactSubmissionResponse a2 = failOnce("a-2", "client-a");
        ContactSubmissionResponse b1 = failOnce("b-1", "client-b");

        // client-a holds two live admissions: its whole quota (maxActiveSubmissionsPerClient = 2).
        dispatcher.holdDispatches();
        service.submit(request("a-occ-1", "quota holder one"), "client-a");
        service.submit(request("a-occ-2", "quota holder two"), "client-a");
        awaitCondition(() -> pendingAttempts() == 2);
        assertThat(activeSubmissionsOf("client-a")).isEqualTo(2);

        int pendingEntriesBefore = journal.list(20, JournalState.PENDING).size();
        int failedEntriesBefore = journal.list(20, JournalState.FAILED).size();
        Instant a2Due = (Instant) rowField(a2.id(), "nextRetryAt");
        clock.advance(2);
        Instant scanNow = clock.instant();

        assertThat(service.retryDueSubmissions(scanNow)).isEqualTo(1);

        // client-a's attempted row is deferred on the existing backoff with no attempt consumed.
        assertThat(service.get(a1.id()).status()).isEqualTo(ContactStatus.FAILED);
        assertThat(service.get(a1.id()).attempt()).isEqualTo(1);
        assertThat((Instant) rowField(a1.id(), "nextRetryAt")).isEqualTo(scanNow.plusSeconds(2));
        // client-a's second due row was never attempted: the blocked client lost the rest of the
        // scan, so its schedule, status and attempt are byte-identical to the pre-scan row.
        assertThat(service.get(a2.id()).status()).isEqualTo(ContactStatus.FAILED);
        assertThat(service.get(a2.id()).attempt()).isEqualTo(1);
        assertThat((Instant) rowField(a2.id(), "nextRetryAt")).isEqualTo(a2Due);
        // client-b was admitted in the same scan and is the only new charge.
        assertThat(service.get(b1.id()).attempt()).isEqualTo(2);
        assertThat(service.get(b1.id()).status()).isNotEqualTo(ContactStatus.FAILED);
        assertThat(pendingAttempts()).isEqualTo(3);
        // No attempt journal entry was opened for the refused candidate: client-b's admission is
        // the only pending entry, and the only new failed row is the pre-existing single refusal
        // record {@code journalRejectedAdmission} has always written for a refused admission.
        assertThat(journal.list(20, JournalState.PENDING)).hasSize(pendingEntriesBefore + 1);
        assertThat(journal.list(20, JournalState.FAILED)).hasSize(failedEntriesBefore + 1);
    }

    /**
     * DOD-05 / REQ-04: a {@code CONTACT_QUEUE_FULL} refusal on one attempted candidate restores
     * that row exactly as before except for the pushed schedule, consumes no attempt, advances the
     * rotation past the refused client, and places no backoff delay on the unattempted due row of
     * the other client.
     */
    @Test
    @DisplayName("REQ-04/DOD-05: a queue-full refusal restores the attempted row, advances the rotation and leaves the other client untouched")
    void queueFullRefusalRestoresAttemptedRowAdvancesRotationAndLeavesOtherClientUntouched() {
        startFairService(1, 1, 6, 1, 20); // 1 worker + 1 queue slot = 2 pending slots
        AuditJournalService journal = newJournal();
        service.setAuditJournal(journal);
        ContactSubmissionResponse a = failOnce("a-1", "client-a");
        ContactSubmissionResponse b = failOnce("b-1", "client-b");

        parkHolders(2); // the registry is full: the scan has no slot at all
        clock.advance(2);
        Instant scanNow = clock.instant();
        String aBefore = rowSignature(a.id(), false);
        String bBefore = rowSignature(b.id(), true);
        int pendingEntriesBefore = journal.list(20, JournalState.PENDING).size();

        assertThat(service.retryDueSubmissions(scanNow)).isZero();

        // The attempted row is restored exactly as it was, with only its schedule pushed on.
        assertThat(rowSignature(a.id(), false)).isEqualTo(aBefore);
        assertThat((Instant) rowField(a.id(), "nextRetryAt")).isEqualTo(scanNow.plusSeconds(1));
        assertThat(service.get(a.id()).attempt()).isEqualTo(1);
        // The other client's due row was never attempted: no backoff delay, no state change.
        assertThat(rowSignature(b.id(), true)).isEqualTo(bBefore);
        // Nothing was admitted, no attempt entry was opened, and the refused client lost the head
        // of the rotation.
        assertThat(journal.list(20, JournalState.PENDING)).hasSize(pendingEntriesBefore);
        assertThat((Object) readField(service, "retryRotationCursor")).isEqualTo("client-a");

        // With one slot free again the next scan starts with the other client, not the refused one.
        dispatcher.release();
        awaitCondition(() -> pendingAttempts() == 0);
        parkHolders(1);
        clock.advance(2);
        assertThat(service.retryDueSubmissions(clock.instant())).isEqualTo(1);
        assertThat(service.get(b.id()).attempt()).isEqualTo(2);
        assertThat(service.get(a.id()).attempt()).isEqualTo(1);
        dispatcher.release();
    }

    /**
     * DOD-06 / REQ-02: the rotation state is one bounded cursor — a single {@code String} field,
     * no per-client map — that tolerates a client disappearing between scans, and a scan with no
     * due retryable row (and shutdown) drops it.
     */
    @Test
    @DisplayName("REQ-02/DOD-06: the rotation cursor is one bounded String, survives client churn and clears when nothing is due")
    void rotationIsBoundedAndSurvivesClientDisappearance() throws Exception {
        startFairService(1, 2, 6, 1, 20);

        // INV-RR1: one bounded field, and no per-client retry state on the service.
        assertThat(ContactSubmissionService.class.getDeclaredField("retryRotationCursor").getType())
                .isEqualTo(String.class);
        assertThat(Arrays.stream(ContactSubmissionService.class.getDeclaredFields())
                .filter(field -> field.getName().toLowerCase(Locale.ROOT).contains("retry"))
                .filter(field -> Map.class.isAssignableFrom(field.getType()))
                .count()).isZero();

        ContactSubmissionResponse a = failOnce("a-1", "client-a");
        ContactSubmissionResponse b = failOnce("b-1", "client-b");
        clock.advance(2);
        assertThat(service.retryDueSubmissions(clock.instant())).isEqualTo(2);
        awaitCondition(() -> pendingAttempts() == 0);
        assertThat((Object) readField(service, "retryRotationCursor")).isEqualTo("client-b");

        // The client the cursor names disappears between scans: the stale key is simply not in the
        // next snapshot, and the rotation falls back to snapshot order instead of failing or
        // retaining anything about that client.
        setField(service, "retryRotationCursor", "client-gone");
        clock.advance(2);
        assertThat(service.retryDueSubmissions(clock.instant())).isEqualTo(2);
        awaitCondition(() -> pendingAttempts() == 0);
        assertThat((Object) readField(service, "retryRotationCursor")).isEqualTo("client-b");

        // Both rows deliver, so a scan with no due retryable row clears the cursor.
        dispatcher.succeedIds.add(a.id());
        dispatcher.succeedIds.add(b.id());
        clock.advance(2);
        assertThat(service.retryDueSubmissions(clock.instant())).isEqualTo(2);
        pollUntil(a.id(), ContactStatus.DELIVERED);
        pollUntil(b.id(), ContactStatus.DELIVERED);
        assertThat(service.retryDueSubmissions(clock.instant())).isZero();
        assertThat((Object) readField(service, "retryRotationCursor")).isNull();

        // Shutdown drops the cursor too: no rotation state outlives the drained registry.
        setField(service, "retryRotationCursor", "client-a");
        service.shutdown();
        assertThat((Object) readField(service, "retryRotationCursor")).isNull();
    }

    // ---------------------------------------------------------------------
    //  Harness
    // ---------------------------------------------------------------------

    /**
     * DOD-08 / REQ-03: a pause-expired {@code FAILED} row carries {@code nextRetryAt = null}, so no
     * automatic scan ever requeues it, while manual {@code /retry} below {@code maxAttempts} stays
     * governed by the existing retry rules and still accepts it.
     */
    @Test
    @DisplayName("DOD-08: the automatic retry scanner never requeues a CONTACT_PAUSE_EXPIRED row, "
            + "while manual /retry below maxAttempts still accepts it")
    void pauseExpiredRowIsNeverRequeuedByTheAutomaticScanner() {
        startPauseBoundedService(1, 2, 6, 1, 20, 5);

        // A held worker parks the target as a pre-dispatch row, so it can be paused and expired.
        dispatcher.holdDispatches();
        ContactSubmissionResponse holder =
                service.submit(request("holder-pause", "held attempt"), "client-holder");
        dispatcher.succeedIds.add(holder.id());
        awaitCondition(() -> pendingAttempts() == 1);
        ContactSubmissionResponse target =
                service.submit(request("p-expired", "abandoned pause"), "client-a");
        awaitCondition(() -> pendingAttempts() == 2);

        service.pause(target.id(), 1, "operator paused the row");
        clock.advance(5);
        assertThat(service.reapExpiredPauses()).isEqualTo(1);

        ContactSubmissionResponse expired = service.get(target.id());
        assertThat(expired.status()).isEqualTo(ContactStatus.FAILED);
        assertThat(expired.currentAttempt().error())
                .isEqualTo(ContactSubmissionService.CONTACT_PAUSE_EXPIRED);
        assertThat(expired.attempt()).isEqualTo(1);
        assertThat((Object) rowField(target.id(), "nextRetryAt")).isNull();

        dispatcher.release();
        awaitCondition(() -> pendingAttempts() == 0);
        String beforeScans = rowSignature(target.id(), true);
        int callsBeforeScans = dispatcher.calls().size();

        // Three scans well past the 1 s backoff: the row is never due and is never requeued.
        for (int scan = 0; scan < 3; scan++) {
            clock.advance(60);
            assertThat(service.retryDueSubmissions(clock.instant()))
                    .as("scan %d admitted nothing", scan).isZero();
        }
        assertThat(rowSignature(target.id(), true)).isEqualTo(beforeScans);
        assertThat(service.get(target.id()).attempt()).isEqualTo(1);
        assertThat(dispatcher.calls()).hasSize(callsBeforeScans);

        // Manual /retry is untouched by the pause-expiry suppression: attempt 2 is admitted.
        AuditJournalService journal = newJournal();
        service.setAuditJournal(journal);
        dispatcher.succeedIds.add(target.id());
        ContactSubmissionResponse retried = service.retry(target.id());
        assertThat(retried.attempt()).isEqualTo(2);
        assertThat(retried.status()).isIn(ContactStatus.QUEUED, ContactStatus.DISPATCHING);
        pollUntil(target.id(), ContactStatus.DELIVERED);
        awaitCondition(() -> pendingAttempts() == 0);
        assertThat(service.get(target.id()).attempt()).isEqualTo(2);
        assertThat((Object) rowField(target.id(), "error")).isNull();
        assertThat(activeSubmissionsOf("client-a")).isZero();
        assertThat(dispatcher.calls()).hasSize(callsBeforeScans + 1);
    }

    private ContactSubmissionService startFairService(int workerCount, int queueCapacity,
            int maxAttempts, int backoffSeconds, int maxActive) {
        dispatcher = new FairDispatcher();
        service = new ContactSubmissionService(dispatcher, workerCount, queueCapacity, 0L,
                maxAttempts, LEASE_SECONDS, 1000, 0, clock, backoffSeconds * 1000,
                backoffSeconds * 1000, 1000, 3, maxActive);
        return service;
    }

    /** The same baseline with the {@code utiltools.contact.max-pause-seconds} bound pinned. */
    private ContactSubmissionService startPauseBoundedService(int workerCount, int queueCapacity,
            int maxAttempts, int backoffSeconds, int maxActive, int maxPauseSeconds) {
        dispatcher = new FairDispatcher();
        service = new ContactSubmissionService(dispatcher, workerCount, queueCapacity, 0L,
                maxAttempts, LEASE_SECONDS, 1000, 0, clock, backoffSeconds * 1000,
                backoffSeconds * 1000, 1000, 3, maxActive, 100, 0, 5, 0, 1, 0, 0, 30_000, 1024,
                maxPauseSeconds);
        return service;
    }

    /** Submits one row for {@code clientKey} and waits until its first attempt has failed. */
    private ContactSubmissionResponse failOnce(String key, String clientKey) {
        ContactSubmissionResponse submitted =
                service.submit(request(key, "due automatic retry " + key), clientKey);
        pollUntil(submitted.id(), ContactStatus.FAILED);
        awaitCondition(() -> pendingAttempts() == 0);
        return service.get(submitted.id());
    }

    /**
     * Parks {@code count} admitted attempts on the dispatcher so the scanner sees exactly
     * {@code workerCount + queueCapacity - count} free slots. The held rows deliver on release, so
     * they never become due retry candidates of their own.
     */
    private void parkHolders(int count) {
        dispatcher.holdDispatches();
        int before = pendingAttempts();
        for (int i = 0; i < count; i++) {
            ContactSubmissionResponse holder =
                    service.submit(request("holder-" + (holderSeq++), "held attempt"), "client-holder");
            dispatcher.succeedIds.add(holder.id());
        }
        awaitCondition(() -> pendingAttempts() == before + count);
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
            sleep();
        }
    }

    private static void awaitCondition(Supplier<Boolean> condition) {
        long deadline = System.currentTimeMillis() + 5_000;
        while (!condition.get()) {
            if (System.currentTimeMillis() >= deadline) {
                throw new AssertionError("condition never matched");
            }
            sleep();
        }
    }

    private static void sleep() {
        try {
            Thread.sleep(20);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    private int pendingAttempts() {
        return (Integer) readField(service, "pendingAttempts");
    }

    /** The named client's charged (non-terminal) submission count. */
    private int activeSubmissionsOf(String client) {
        Map<String, Integer> active = readField(service, "activeSubmissions");
        Integer count = active.get(client);
        return count == null ? 0 : count;
    }

    private Object rowOf(String id) {
        Map<String, Object> registry = readField(service, "submissions");
        return registry.get(id);
    }

    private Object rowField(String id, String name) {
        return readField(rowOf(id), name);
    }

    /**
     * One row's observable retry state, so "restored exactly as before" and "left untouched" are
     * single string comparisons. The schedule is only compared when {@code withSchedule} is set.
     */
    private String rowSignature(String id, boolean withSchedule) {
        Object row = rowOf(id);
        String signature = readField(row, "status") + "|" + readField(row, "attempt") + "|"
                + readField(row, "error") + "|" + readField(row, "completedAt") + "|"
                + readField(row, "lastHeartbeatAt") + "|" + readField(row, "executionLeaseExpiresAt");
        return withSchedule ? signature + "|" + readField(row, "nextRetryAt") : signature;
    }

    private static AuditJournalService newJournal() {
        return new AuditJournalService(new ObjectMapper(), 5_000, 10_000_000, 60L);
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

    /** White-box write, used only to hand the scanner a cursor naming a client that is gone. */
    private static void setField(Object target, String name, Object value) {
        try {
            Field field = target.getClass().getDeclaredField(name);
            field.setAccessible(true);
            field.set(target, value);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    /**
     * Dispatcher that can hold every attempt behind a re-armable latch and fail every submission
     * that is not in {@link #succeedIds}, so a test controls both the free admission slots and
     * which retries keep coming back.
     */
    private static final class FairDispatcher implements ContactDispatcher {
        final ConcurrentLinkedQueue<Integer> calls = new ConcurrentLinkedQueue<>();
        final Set<String> succeedIds = ConcurrentHashMap.newKeySet();
        private final Object monitor = new Object();
        private boolean hold;

        void holdDispatches() {
            synchronized (monitor) {
                hold = true;
            }
        }

        /** Opens the hold: every parked dispatch returns, and later dispatches run immediately. */
        void release() {
            synchronized (monitor) {
                hold = false;
                monitor.notifyAll();
            }
        }

        List<Integer> calls() {
            return List.copyOf(calls);
        }

        @Override
        public void dispatch(String submissionId, int generation) throws Exception {
            calls.add(generation);
            synchronized (monitor) {
                long deadline = System.currentTimeMillis() + 60_000L;
                while (hold && System.currentTimeMillis() < deadline) {
                    monitor.wait(50L); // bounded, interrupt-responsive and re-armable
                }
            }
            if (!succeedIds.contains(submissionId)) {
                throw new IllegalStateException("dispatcher failure for " + submissionId
                        + "@" + generation);
            }
        }
    }

    /** Mutable clock: the service stamps every lease, schedule and gate instant from it. */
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
