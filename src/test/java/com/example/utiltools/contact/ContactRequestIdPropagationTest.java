package com.example.utiltools.contact;

import com.example.utiltools.audit.model.AuditEntry;
import com.example.utiltools.audit.model.JournalState;
import com.example.utiltools.audit.service.AuditJournalService;
import com.example.utiltools.common.RequestContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * UTILTOOLS-170: request-id propagation into the {@code CONTACT_SUBMIT} journal rows.
 *
 * <p>Every attempt's audit row must carry the request id captured on the caller thread when the
 * attempt was admitted, or the fixed {@link ContactSubmissionService#AUTO_RETRY_REQUEST_ID}
 * marker for an attempt the retry scanner admitted (or refused). Pooled worker threads must never
 * bring a previous attempt's id into the next one.</p>
 */
class ContactRequestIdPropagationTest {

    private static final int LEASE_SECONDS = 30;
    private static final String CALLER_AA = "req-contactAA";
    private static final String CALLER_BB = "req-contactBB";
    private static final String CALLER_X = "req-contactXX";
    private static final String CALLER_C1 = "req-contactC1";
    private static final String CALLER_D1 = "req-contactD1";
    private static final String AMBIENT = "req-contactAMBIENT";

    private final MutableClock clock = new MutableClock();
    private RecordingDispatcher dispatcher;
    private ContactSubmissionService service;

    @AfterEach
    void tearDown() {
        RequestContext.clear();
        if (service != null) {
            service.shutdown();
        }
    }

    /**
     * DOD-01 / REQ-01 / REQ-02: a submission made under {@code req-contactAA} is journaled under
     * that id, and a later manual retry made under {@code req-contactBB} is journaled under the
     * retrying caller's id — never under the id its admission captured, and never under the
     * synthetic {@code submissionId:attempt-N} fallback.
     */
    @Test
    @DisplayName("DOD-01: a submit and a later retry are journaled under their own caller request ids")
    void submitAndRetryCarryTheirOwnRequestIds() {
        AuditJournalService journal = newJournal();
        startService(2);
        dispatcher.failGenerations.add(1);
        service.setAuditJournal(journal);

        String id = submitAs(CALLER_AA, "k-id-a", "audit me");
        pollUntil(id, ContactStatus.FAILED);
        assertThat(entriesWith(journal, CALLER_AA)).hasSize(1);
        assertThat(entriesWith(journal, CALLER_AA).get(0).state()).isEqualTo(JournalState.FAILED);

        retryAs(CALLER_BB, id);
        pollUntil(id, ContactStatus.DELIVERED);

        // Attempt 2 carries the retrying caller's id, exactly once, and succeeded under it.
        assertThat(entriesWith(journal, CALLER_BB)).hasSize(1);
        assertThat(entriesWith(journal, CALLER_BB).get(0).state())
                .isEqualTo(JournalState.SUCCEEDED);
        // Attempt 1 keeps the id it was opened with; attempt 2 never reuses it.
        assertThat(entriesWith(journal, CALLER_AA)).hasSize(1);
        // The synthetic fallback is gone for every caller-initiated attempt.
        assertThat(requestIds(journal))
                .noneMatch(requestId -> requestId.startsWith(id + ":attempt-"));
        assertThat(journal.list(100, null)).hasSize(2);
    }

    /**
     * DOD-02 / REQ-02: two submissions with different ids run through the same single-thread
     * pool. Each journal row carries its own id, and the reused worker thread is clean
     * ({@code RequestContext.get() == null}) once each attempt returns.
     */
    @Test
    @DisplayName("DOD-02: a reused pool thread never leaks a previous attempt's request id")
    void reusedPoolThreadNeverLeaksRequestContext() throws Exception {
        AuditJournalService journal = newJournal();
        startService(2);
        service.setAuditJournal(journal);

        String first = submitAs(CALLER_AA, "k-reuse-a", "first payload");
        pollUntil(first, ContactStatus.DELIVERED);
        String second = submitAs(CALLER_BB, "k-reuse-b", "second payload");
        pollUntil(second, ContactStatus.DELIVERED);

        // Each attempt saw its own id on the executing thread...
        assertThat(dispatcher.requestIdOf(first, 1)).isEqualTo(CALLER_AA);
        assertThat(dispatcher.requestIdOf(second, 1)).isEqualTo(CALLER_BB);
        // ...and both attempts ran on the very same pooled thread (the leak-prone shape).
        Thread firstThread = dispatcher.threadOf(first, 1);
        Thread secondThread = dispatcher.threadOf(second, 1);
        assertThat(firstThread).isNotNull().isSameAs(secondThread);
        // ...and each journal row carries its own caller id.
        assertThat(entriesWith(journal, CALLER_AA)).hasSize(1);
        assertThat(entriesWith(journal, CALLER_BB)).hasSize(1);
        assertThat(journal.list(100, JournalState.SUCCEEDED)).hasSize(2);

        // A probe on that same, now-idle worker observes no leftover id (no ThreadLocal leak).
        ThreadPoolExecutor pool = (ThreadPoolExecutor) readField(service, "executor");
        Thread probeThread = pool.submit(() -> {
            assertThat(RequestContext.get()).isNull();
            return Thread.currentThread();
        }).get(5, TimeUnit.SECONDS);
        assertThat(probeThread).isSameAs(firstThread);
        assertThat(RequestContext.get()).isNull(); // the test thread is clean too
    }

    /**
     * DOD-03 / REQ-03 / REQ-04: the retry scanner runs with an ambient {@code RequestContext}
     * set. Its refused admission is journaled under the fixed auto-retry marker, and the
     * automatic attempt it admits later is journaled under that same marker — never under the
     * ambient value the scheduling thread happened to hold.
     */
    @Test
    @DisplayName("DOD-03: scanner admission and scanner rejection journal the fixed auto-retry marker")
    void automaticRetryAndScannerRejectionUseAutoRetryMarker() {
        AuditJournalService journal = newJournal();
        service = startServiceWithBackoff(3, 2, 8);
        service.setAuditJournal(journal);

        dispatcher.failGenerations.add(1);
        String id = submitAs(CALLER_X, "k-scan", "auto retry me");
        pollUntil(id, ContactStatus.FAILED); // attempt 1 journaled under the submitter's id
        // Only x's first attempt fails: later generations (its automatic retry, the gate fillers)
        // must complete so their journal rows reach a terminal state.
        dispatcher.failGenerations.clear();

        // Saturate the dispatch gate: one held worker plus one queued attempt fill
        // workerCount + queueCapacity = 2, so the scan's admission cannot reserve.
        dispatcher.holdGenerations.add(1);
        String held = service.submit(request("k-scanner-held", "held")).id();
        awaitCondition(() -> dispatcher.threadOf(held, 1) != null);
        String waiting = service.submit(request("k-scanner-waiting", "waiting")).id();
        awaitCondition(() -> dispatcher.calls() >= 2);

        // The scan runs on a thread that carries an ambient id: the refused attempt must be
        // journaled under the marker, not the ambient value.
        RequestContext.set(AMBIENT);
        clock.advance(2L); // x is due
        assertThat(service.retryDueSubmissions(clock.instant())).isZero();
        // INV-CR5: the scan leaves the scheduling thread's ambient value untouched.
        assertThat(RequestContext.get()).isEqualTo(AMBIENT);
        RequestContext.clear();

        List<AuditEntry> rejected = entriesWith(journal, ContactSubmissionService.AUTO_RETRY_REQUEST_ID)
                .stream().filter(entry -> entry.state() == JournalState.FAILED).toList();
        assertThat(rejected).hasSize(1);
        assertThat(rejected.get(0).errorCode()).isEqualTo(ContactSubmissionService.CONTACT_QUEUE_FULL);
        assertThat(requestIds(journal)).doesNotContain(AMBIENT);

        // Free the gate; the pushed schedule is due at t0 + 4s.
        dispatcher.release();
        pollUntil(held, ContactStatus.DELIVERED);
        pollUntil(waiting, ContactStatus.DELIVERED);
        clock.advance(2L);

        RequestContext.set(AMBIENT);
        assertThat(service.retryDueSubmissions(clock.instant())).isEqualTo(1);
        assertThat(RequestContext.get()).isEqualTo(AMBIENT);
        RequestContext.clear();

        // The automatic attempt is journaled under the marker and keeps it to closure.
        ContactSubmissionResponse delivered = pollUntil(id, ContactStatus.DELIVERED);
        assertThat(delivered.attempt()).isEqualTo(2);
        List<AuditEntry> succeeded = entriesWith(journal,
                ContactSubmissionService.AUTO_RETRY_REQUEST_ID).stream()
                .filter(entry -> entry.state() == JournalState.SUCCEEDED).toList();
        assertThat(succeeded).hasSize(1);
        // The ambient value never reached the journal; attempt 1 kept its own caller id.
        assertThat(requestIds(journal)).doesNotContain(AMBIENT);
        assertThat(entriesWith(journal, CALLER_X)).hasSize(1);
        assertThat(entriesWith(journal, CALLER_X).get(0).state()).isEqualTo(JournalState.FAILED);
    }

    /**
     * DOD-04 / REQ-04: a caller-initiated retry refused by the client's quota journals the
     * caller's own request id, exactly once, with the quota code — and leaves the refused row
     * byte-identical.
     */
    @Test
    @DisplayName("DOD-04: a caller-initiated quota rejection journals that caller's id exactly once")
    void callerInitiatedQuotaRejectionJournalsCallerId() {
        AuditJournalService journal = newJournal();
        service = startServiceForQuota(1, 1, 1);
        service.setAuditJournal(journal);

        dispatcher.failGenerations.add(1);
        String failed = submitAs(CALLER_C1, "k-quota-failed", "fails once");
        pollUntil(failed, ContactStatus.FAILED);
        dispatcher.failGenerations.clear();

        // Client-a now holds its single quota slot again with a held attempt.
        dispatcher.holdGenerations.add(1);
        String held = service.submit(request("k-quota-held", "held")).id();
        awaitCondition(() -> dispatcher.threadOf(held, 1) != null);

        ContactSubmissionResponse before = service.get(failed);
        RequestContext.set(CALLER_D1);
        assertThatThrownBy(() -> service.retry(failed))
                .isInstanceOf(ContactQuotaExceededException.class);
        RequestContext.clear();

        List<AuditEntry> rejected = entriesWith(journal, CALLER_D1);
        assertThat(rejected).hasSize(1);
        assertThat(rejected.get(0).state()).isEqualTo(JournalState.FAILED);
        assertThat(rejected.get(0).errorCode())
                .isEqualTo(ContactSubmissionService.CONTACT_QUOTA_EXCEEDED);
        // The refused re-admission mutated nothing (INV-CQ1).
        assertThat(service.get(failed).status()).isEqualTo(before.status());
        assertThat(service.get(failed).attempt()).isEqualTo(before.attempt());

        dispatcher.release();
        pollUntil(held, ContactStatus.DELIVERED);
    }

    /**
     * DOD-04 / REQ-04: a caller-initiated retry refused by the saturated dispatch gate journals
     * the caller's own request id, exactly once, and the refused generation never enters the row's
     * id map (INV-CR6) while the row stays byte-identical.
     */
    @Test
    @DisplayName("DOD-04: a caller-initiated queue-full rejection journals that caller's id once")
    void callerInitiatedRejectedAdmissionJournalsCallerId() {
        AuditJournalService journal = newJournal();
        startService(3); // workerCount = 1, queueCapacity = 1
        service.setAuditJournal(journal);

        dispatcher.failGenerations.add(1);
        String id = submitAs(CALLER_C1, "k-gate-failed", "fails once");
        pollUntil(id, ContactStatus.FAILED);
        dispatcher.failGenerations.clear();
        ContactSubmissionResponse before = service.get(id);

        // Saturate the gate: one held attempt executing plus one queued attempt.
        dispatcher.holdGenerations.add(1);
        String held = service.submit(request("k-gate-held", "held")).id();
        awaitCondition(() -> dispatcher.threadOf(held, 1) != null);
        String waiting = service.submit(request("k-gate-waiting", "waiting")).id();
        int journalRowsBefore = journal.list(100, null).size();

        RequestContext.set(CALLER_D1);
        assertThatThrownBy(() -> service.retry(id))
                .isInstanceOf(ContactQueueFullException.class);
        RequestContext.clear();

        List<AuditEntry> rejected = entriesWith(journal, CALLER_D1);
        assertThat(rejected).hasSize(1);
        assertThat(rejected.get(0).state()).isEqualTo(JournalState.FAILED);
        assertThat(rejected.get(0).errorCode())
                .isEqualTo(ContactSubmissionService.CONTACT_QUEUE_FULL);
        // Exactly one row was opened and closed for the refused attempt.
        assertThat(journal.list(100, null)).hasSize(journalRowsBefore + 1);
        // The refused generation left no id-map entry behind (INV-CR6), and the row is unchanged.
        assertThat(attemptRequestIds(id)).doesNotContainKey(before.attempt() + 1);
        assertThat(service.get(id).status()).isEqualTo(before.status());
        assertThat(service.get(id).attempt()).isEqualTo(before.attempt());

        dispatcher.release();
        pollUntil(held, ContactStatus.DELIVERED);
        pollUntil(waiting, ContactStatus.DELIVERED);
    }

    // ---------------------------------------------------------------------
    //  Fixtures
    // ---------------------------------------------------------------------

    private static AuditJournalService newJournal() {
        return new AuditJournalService(new ObjectMapper(), 5_000, 10_000_000, 60L);
    }

    private ContactSubmissionService startService(int maxAttempts) {
        dispatcher = new RecordingDispatcher();
        service = new ContactSubmissionService(dispatcher, 1, 1, 0L, maxAttempts, LEASE_SECONDS,
                clock);
        return service;
    }

    private ContactSubmissionService startServiceWithBackoff(int maxAttempts, int baseSeconds,
            int capSeconds) {
        dispatcher = new RecordingDispatcher();
        service = new ContactSubmissionService(dispatcher, 1, 1, 0L, maxAttempts, LEASE_SECONDS,
                1000, 0, clock, baseSeconds * 1000, capSeconds * 1000, 1000);
        return service;
    }

    private ContactSubmissionService startServiceForQuota(int workerCount, int queueCapacity,
            int maxActive) {
        dispatcher = new RecordingDispatcher();
        service = new ContactSubmissionService(dispatcher, workerCount, queueCapacity, 0L, 3,
                LEASE_SECONDS, 1000, 0, clock, 1000, 60_000, 1000, 0, maxActive);
        return service;
    }

    private String submitAs(String requestId, String key, String message) {
        RequestContext.set(requestId);
        try {
            return service.submit(request(key, message)).id();
        } finally {
            RequestContext.clear();
        }
    }

    private void retryAs(String requestId, String submissionId) {
        RequestContext.set(requestId);
        try {
            service.retry(submissionId);
        } finally {
            RequestContext.clear();
        }
    }

    private static ContactSubmissionRequest request(String key, String message) {
        return new ContactSubmissionRequest("Ada", "ada@example.com", message, key);
    }

    /** Every journal row currently carrying {@code requestId}, oldest-first. */
    private static List<AuditEntry> entriesWith(AuditJournalService journal, String requestId) {
        return journal.list(100, null).stream()
                .filter(entry -> requestId.equals(entry.requestId()))
                .toList();
    }

    private static List<String> requestIds(AuditJournalService journal) {
        return journal.list(100, null).stream().map(AuditEntry::requestId).toList();
    }

    private static void awaitCondition(java.util.function.Supplier<Boolean> condition) {
        long deadline = System.currentTimeMillis() + 5_000;
        while (!condition.get()) {
            if (System.currentTimeMillis() >= deadline) {
                throw new AssertionError("condition never matched");
            }
            sleep(20);
        }
    }

    private ContactSubmissionResponse pollUntil(String id, ContactStatus status) {
        long deadline = System.currentTimeMillis() + 5_000;
        ContactSubmissionResponse candidate = service.get(id);
        while (candidate.status() != status) {
            if (System.currentTimeMillis() >= deadline) {
                throw new AssertionError("status never became " + status + ": " + candidate.status());
            }
            sleep(20);
            candidate = service.get(id);
        }
        return candidate;
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    /**
     * A snapshot of the row's per-attempt request-id map, read under the registry map's own
     * monitor so the assertion never observes a torn write.
     */
    @SuppressWarnings("unchecked")
    private Map<Integer, String> attemptRequestIds(String submissionId) {
        Map<String, Object> rows = (Map<String, Object>) readField(service, "submissions");
        synchronized (rows) {
            Object row = rows.get(submissionId);
            assertThat(row).isNotNull();
            return new HashMap<>((Map<Integer, String>) readField(row, "attemptRequestIds"));
        }
    }

    private static Object readField(Object target, String name) {
        Class<?> type = target.getClass();
        while (type != null) {
            try {
                Field field = type.getDeclaredField(name);
                field.setAccessible(true);
                return field.get(target);
            } catch (NoSuchFieldException e) {
                type = type.getSuperclass();
            } catch (IllegalAccessException e) {
                throw new IllegalStateException(e);
            }
        }
        throw new IllegalStateException("no field " + name + " on " + target.getClass());
    }

    /**
     * Records, per dispatch, the executing thread and the request id that thread carried at
     * entry, and can fail or hold chosen generations (same generation numbers the service uses:
     * per-submission attempt numbers).
     */
    private static final class RecordingDispatcher implements ContactDispatcher {
        final Set<Integer> failGenerations = ConcurrentHashMap.newKeySet();
        final Set<Integer> holdGenerations = ConcurrentHashMap.newKeySet();
        private final List<Dispatch> dispatches = new CopyOnWriteArrayList<>();
        private final Object monitor = new Object();
        private boolean open;

        @Override
        public void dispatch(String submissionId, int generation) throws Exception {
            dispatches.add(new Dispatch(submissionId, generation, Thread.currentThread(),
                    RequestContext.get()));
            if (holdGenerations.contains(generation)) {
                synchronized (monitor) {
                    while (!open) {
                        monitor.wait(1_000L);
                    }
                }
            }
            if (failGenerations.contains(generation)) {
                throw new IllegalStateException("dispatcher failure for generation " + generation);
            }
        }

        void release() {
            synchronized (monitor) {
                open = true;
                monitor.notifyAll();
            }
        }

        int calls() {
            return dispatches.size();
        }

        String requestIdOf(String submissionId, int generation) {
            return find(submissionId, generation) == null ? null
                    : find(submissionId, generation).requestId();
        }

        Thread threadOf(String submissionId, int generation) {
            Dispatch found = find(submissionId, generation);
            return found == null ? null : found.thread();
        }

        private Dispatch find(String submissionId, int generation) {
            for (Dispatch dispatch : dispatches) {
                if (dispatch.submissionId().equals(submissionId)
                        && dispatch.generation() == generation) {
                    return dispatch;
                }
            }
            return null;
        }

        private record Dispatch(String submissionId, int generation, Thread thread,
                String requestId) {
        }
    }

    /** Mutable clock: the service stamps every lease and retry slot from it. */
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
