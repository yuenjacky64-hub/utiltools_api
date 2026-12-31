package com.example.utiltools.contact;

import com.example.utiltools.audit.model.AuditEntry;
import com.example.utiltools.audit.model.JournalState;
import com.example.utiltools.audit.model.OperationType;
import com.example.utiltools.audit.service.AuditJournalService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Service-level invariants of the operator-fenced abort (REQ-02 … REQ-05): the winning abort
 * terminalizes through the single funnel, releases the accounting exactly once, interrupts the
 * captured worker once without blocking under {@code registryLock}, appends exactly one
 * payload-free record to the bounded abort log, and every refusal is byte-identical to a no-op.
 *
 * <p>Plain JUnit 5 + AssertJ, no Spring context: a controllable dispatcher holds one generation and
 * can either propagate or swallow the abort's interrupt, and the service runs on a mutable clock so
 * every lease stamp is assertable.</p>
 */
class ContactAbortServiceTest {

    private static final int LEASE_SECONDS = 30;
    private static final String REASON = "worker wedged";

    private final MutableClock clock = new MutableClock();
    private HoldDispatcher dispatcher;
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

    private ContactSubmissionService startService(int workerCount, int queueCapacity,
            int maxAttempts, int maxActivePerClient) {
        dispatcher = new HoldDispatcher();
        service = new ContactSubmissionService(dispatcher, workerCount, queueCapacity, 0L,
                maxAttempts, LEASE_SECONDS, 1000, 0, clock, 1000, 60_000, 1000, 3,
                maxActivePerClient);
        return service;
    }

    // ── DOD-03 / DOD-04 ────────────────────────────────────────────────────────

    @Test
    @DisplayName("DOD-03: a winning abort clears the lease, the worker handle and dispatchStarted, "
            + "withdraws the lane, releases quota and pendingAttempts once and closes CONTACT_SUBMIT once")
    void winningAbortTerminalizesAndReleasesAccountingExactlyOnce() {
        AuditJournalService journal = newJournal();
        startService(1, 1, 3, 1); // one worker, one queue slot, one quota slot per client
        service.setAuditJournal(journal);
        dispatcher.hold.add(1);

        ContactSubmissionResponse submitted =
                service.submit(request("k-abort", "abort me"), "client-a");
        String id = submitted.id();
        awaitDispatchStarted(id);

        Object row = submissionRegistry().get(id);
        assertThat((Object) readField(row, "dispatchStarted")).isEqualTo(true);
        assertThat((Object) readField(row, "dispatchWorker")).isNotNull();

        // A live, heartbeated lease: exactly the state DELETE refuses and the reaper ignores.
        clock.advance(5);
        assertThat(service.heartbeat(id, 1).currentAttempt().executionLeaseExpiresAt())
                .isEqualTo(clock.instant().plusSeconds(LEASE_SECONDS));
        String entryId = service.get(id).currentAttempt().auditEntryId();
        assertThat(entryId).isNotBlank();
        assertThat(activeSubmissionsOf("client-a")).isEqualTo(1);
        assertThat(pendingAttempts()).isEqualTo(1);

        clock.advance(1);
        ContactSubmissionResponse aborted = service.abort(id, 1, REASON);
        Instant abortedAt = clock.instant();

        // The snapshot: quarantined with the bounded operator error and no execution stamp left.
        assertThat(aborted.status()).isEqualTo(ContactStatus.DEAD_LETTERED);
        assertThat(aborted.attempt()).isEqualTo(1);
        assertThat(aborted.currentAttempt().error())
                .isEqualTo(ContactSubmissionService.CONTACT_OPERATOR_ABORTED);
        assertThat(aborted.currentAttempt().completedAt()).isEqualTo(abortedAt);
        assertThat(aborted.currentAttempt().startedAt()).isNull();
        assertThat(aborted.currentAttempt().lastHeartbeatAt()).isNull();
        assertThat(aborted.currentAttempt().executionLeaseExpiresAt()).isNull();
        assertThat(aborted.currentAttempt().nextRetryAt()).isNull();
        assertThat(aborted.currentAttempt().auditEntryId()).isNull();

        // The row: lease, worker ownership and the execution-start fence are all cleared.
        row = submissionRegistry().get(id);
        assertThat((Object) readField(row, "lastHeartbeatAt")).isNull();
        assertThat((Object) readField(row, "executionLeaseExpiresAt")).isNull();
        assertThat((Object) readField(row, "dispatchWorker")).isNull();
        assertThat((Object) readField(row, "dispatchStarted")).isEqualTo(false);
        assertThat((Object) readField(row, "nextRetryAt")).isNull();
        assertThat((Object) readField(row, "charged")).isEqualTo(false);

        // Lane withdrawn, quota charge and pendingAttempts slot released exactly once.
        assertThat(laneEntriesFor(id)).isEmpty();
        assertThat(activeSubmissionsOf("client-a")).isZero();
        assertThat(pendingAttempts()).isZero();
        // The worker's in-flight slot comes back as the interrupted thread unwinds.
        awaitCondition(() -> service.dispatchingInFlightForClient("client-a") == 0);

        // CONTACT_SUBMIT closed exactly once with the CONTACT_DEAD_LETTERED detail; the abort
        // opened no journal entry of its own (REQ-03 / DOD-13).
        // (the lease renewal above owns its own closed CONTACT_HEARTBEAT entry, so the fence is
        // asserted per operation type)
        assertThat(journal.list(10, null, OperationType.CONTACT_SUBMIT)).hasSize(1);
        assertThat(journal.list(10, JournalState.FAILED, OperationType.CONTACT_SUBMIT)).hasSize(1);
        assertThat(journal.list(10, JournalState.FAILED, OperationType.CONTACT_SUBMIT).get(0)
                .errorCode()).isEqualTo(ContactSubmissionService.CONTACT_DEAD_LETTERED);
        assertThat(journal.list(10, JournalState.SUCCEEDED, OperationType.CONTACT_SUBMIT)).isEmpty();
        assertThat(journal.list(10, JournalState.PENDING, OperationType.CONTACT_SUBMIT)).isEmpty();
        assertThat(journal.list(10, null, OperationType.CONTACT_HEARTBEAT)).hasSize(1);
        assertThat(journal.size()).isEqualTo(2);
        AuditEntry closed = journal.find(entryId).orElseThrow();
        assertThat(closed.state()).isEqualTo(JournalState.FAILED);

        // Exactly one abort record for the winning abort.
        assertThat(service.abortLog(null).aborts()).hasSize(1);

        // The capacity really came back: the same client is admitted again, and the interrupted
        // worker never re-dispatches the aborted row.
        dispatcher.hold.clear();
        ContactSubmissionResponse second =
                service.submit(request("k-abort-2", "second"), "client-a");
        assertThat(second.id()).isNotEqualTo(id);
        pollUntil(second.id(), ContactStatus.DELIVERED);
        assertThat(service.get(id).status()).isEqualTo(ContactStatus.DEAD_LETTERED);
        assertThat(dispatcher.generationsFor(id)).containsExactly(1);
    }

    @Test
    @DisplayName("DOD-04: the captured worker thread is interrupted exactly once and the abort never "
            + "blocks on it while holding registryLock")
    void abortInterruptsCapturedWorkerExactlyOnceWithoutBlocking() {
        startService(1, 1, 3, 10);
        // An interrupt-hostile dispatcher: it records the interrupt and stays parked, so the abort
        // can only return promptly if it neither joins nor sleeps on the worker.
        dispatcher.swallowInterrupts = true;
        dispatcher.hold.add(1);

        String id = service.submit(request("k-int", "interrupt me"), "client-a").id();
        awaitDispatchStarted(id);
        Object workerHandle = readField(submissionRegistry().get(id), "dispatchWorker");
        Thread worker = readField(workerHandle, "thread");

        long startedNanos = System.nanoTime();
        ContactSubmissionResponse aborted = service.abort(id, 1, REASON);
        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos);

        assertThat(aborted.status()).isEqualTo(ContactStatus.DEAD_LETTERED);
        // The worker is still parked inside dispatch: the abort did not wait for it.
        assertThat(worker.isAlive()).isTrue();
        assertThat(elapsedMillis).isLessThan(2_000L);

        // registryLock is free while the worker is still parked: a registry read answers at once.
        assertThat(service.get(id).currentAttempt().error())
                .isEqualTo(ContactSubmissionService.CONTACT_OPERATOR_ABORTED);

        // Exactly one interrupt reached the worker, and nothing else changed afterwards.
        awaitCondition(() -> dispatcher.interruptsOf(1) >= 1);
        sleepQuietly(200);
        assertThat(dispatcher.interruptsOf(1)).isEqualTo(1);
        assertThat(service.abortLog(null).aborts()).hasSize(1);
        assertThat(service.get(id).status()).isEqualTo(ContactStatus.DEAD_LETTERED);
        assertThat(service.get(id).currentAttempt().error())
                .isEqualTo(ContactSubmissionService.CONTACT_OPERATOR_ABORTED);
        // The aborted row was never re-dispatched while the worker was still parked.
        assertThat(dispatcher.generationsFor(id)).containsExactly(1);
    }

    // ── DOD-05 / DOD-06 ────────────────────────────────────────────────────────

    @Test
    @DisplayName("DOD-05: exactly one payload-free ContactAbortRecord is appended per winning abort")
    void abortAppendsExactlyOnePayloadFreeRecord() throws Exception {
        startService(1, 1, 3, 10);
        dispatcher.hold.add(1);

        String id = service.submit(request("k-payload", "secret-payload-marker"), "client-a").id();
        pollUntil(id, ContactStatus.DISPATCHING);
        clock.advance(2);

        ContactSubmissionResponse aborted = service.abort(id, 1, REASON);

        ContactAbortLogResponse log = service.abortLog(null);
        assertThat(log.aborts()).hasSize(1);
        assertThat(log.limit()).isEqualTo(ContactSubmissionService.DEFAULT_LIST_LIMIT);
        assertThat(log.capacity()).isEqualTo(ContactSubmissionService.ABORT_LOG_CAPACITY);

        ContactAbortRecord record = log.aborts().get(0);
        assertThat(record.submissionId()).isEqualTo(id);
        assertThat(record.attempt()).isEqualTo(1);
        assertThat(record.previousStatus()).isEqualTo(ContactStatus.DISPATCHING);
        assertThat(record.status()).isEqualTo(ContactStatus.DEAD_LETTERED);
        assertThat(record.redrives()).isZero();
        assertThat(record.reason()).isEqualTo(REASON);
        assertThat(record.abortedAt()).isEqualTo(aborted.currentAttempt().completedAt());

        // The serialized record carries exactly the seven documented components and no payload.
        ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
        String json = mapper.writeValueAsString(record);
        JsonNode node = mapper.readTree(json);
        List<String> names = new ArrayList<>();
        node.fieldNames().forEachRemaining(names::add);
        assertThat(names).containsExactlyInAnyOrder("submissionId", "attempt", "previousStatus",
                "status", "redrives", "reason", "abortedAt");
        assertThat(json).doesNotContain("secret-payload-marker");
        assertThat(json).doesNotContain("Ada");
        assertThat(json).doesNotContain("ada@example.com");
        assertThat(json).doesNotContain("client-a");
        assertThat(json).doesNotContain("k-payload");
    }

    @Test
    @DisplayName("DOD-06: the abort log holds at most 100 records with oldest-first eviction, "
            + "records only wins and repeated reads mutate nothing")
    void abortLogIsCappedAtOneHundredAndRecordsOnlyWins() {
        startService(1, 1, 3, 200);

        // 101 winning aborts on hand-built DISPATCHING rows: no worker, so the wins are the only
        // thing the abort log can see.
        for (int i = 1; i <= 101; i++) {
            putSubmissionRow("sub-" + i, ContactStatus.DISPATCHING, 0, 1);
            assertThat(service.abort("sub-" + i, 1, REASON + " " + i).status())
                    .isEqualTo(ContactStatus.DEAD_LETTERED);
        }

        // Bounded at 100 with the oldest evicted and the newest first.
        ContactAbortLogResponse log = service.abortLog(ContactSubmissionService.ABORT_LOG_CAPACITY);
        assertThat(log.aborts()).hasSize(ContactSubmissionService.ABORT_LOG_CAPACITY);
        assertThat(log.capacity()).isEqualTo(ContactSubmissionService.ABORT_LOG_CAPACITY);
        assertThat(log.aborts().get(0).submissionId()).isEqualTo("sub-101");
        assertThat(log.aborts().get(99).submissionId()).isEqualTo("sub-2");
        assertThat(log.aborts()).extracting(ContactAbortRecord::submissionId)
                .doesNotContain("sub-1");

        // A refused abort appends nothing: a stale generation, a non-DISPATCHING row, an
        // auto-quarantined DEAD_LETTERED row and an unknown id all leave the log at 100.
        putSubmissionRow("sub-failed", ContactStatus.FAILED, 0, 1);
        putSubmissionRow("sub-auto", ContactStatus.DEAD_LETTERED, 0, 1);
        putSubmissionRow("sub-stale", ContactStatus.DISPATCHING, 0, 2);
        assertThatThrownBy(() -> service.abort("sub-failed", 1, REASON))
                .isInstanceOf(ContactTransitionConflictException.class);
        assertThatThrownBy(() -> service.abort("sub-auto", 1, REASON))
                .isInstanceOf(ContactTransitionConflictException.class);
        assertThatThrownBy(() -> service.abort("sub-stale", 1, REASON))
                .isInstanceOf(ContactTransitionConflictException.class);
        assertThatThrownBy(() -> service.abort("sub-unknown", 1, REASON))
                .isInstanceOf(ContactSubmissionNotFoundException.class);
        assertThat(service.abortLog(100).aborts()).hasSize(100);

        // An idempotent repeat of a winning abort at the same attempt appends nothing either.
        assertThat(service.abort("sub-101", 1, REASON + " 101").status())
                .isEqualTo(ContactStatus.DEAD_LETTERED);
        assertThat(service.abortLog(100).aborts()).hasSize(100);

        // Repeated reads are pure: the registry rows, the counters and the log are unchanged.
        Map<String, String> rowsBefore = submissionRowSnapshot();
        int pendingBefore = pendingAttempts();
        ContactAbortLogResponse first = service.abortLog(50);
        ContactAbortLogResponse second = service.abortLog(50);
        assertThat(second.aborts()).isEqualTo(first.aborts());
        assertThat(first.aborts()).hasSize(50);
        assertThat(submissionRowSnapshot()).isEqualTo(rowsBefore);
        assertThat(pendingAttempts()).isEqualTo(pendingBefore);
        assertThat(service.abortLog(100).aborts()).hasSize(100);

        // The clamped limit windows are honoured newest-first.
        assertThat(service.abortLog(1).aborts()).extracting(ContactAbortRecord::submissionId)
                .containsExactly("sub-101");
        assertThat(service.abortLog(500).limit()).isEqualTo(100);
        assertThat(service.abortLog(0).limit()).isEqualTo(1);
        assertThat(service.abortLog(0).aborts()).hasSize(1);
    }

    // ── DOD-07 / DOD-08 ────────────────────────────────────────────────────────

    @Test
    @DisplayName("DOD-07: stale-attempt, QUEUED, FAILED, DELIVERED, CANCELLED, non-operator "
            + "DEAD_LETTERED and unknown-id refusals leave snapshot, counters, journal and log unchanged")
    void refusalsLeaveSnapshotCountersJournalAndAbortLogUnchanged() {
        AuditJournalService journal = newJournal();
        startService(4, 4, 3, 20);
        service.setAuditJournal(journal);

        // A real held DISPATCHING row, so the fences are also probed against a live lease.
        dispatcher.hold.add(1);
        String live = service.submit(request("k-live", "live one"), "client-a").id();
        awaitDispatchStarted(live);
        clock.advance(5);
        service.heartbeat(live, 1);

        // Hand-built rows for every other terminal / pre-dispatch status.
        putSubmissionRow("sub-queued", ContactStatus.QUEUED, 0, 1);
        putSubmissionRow("sub-failed", ContactStatus.FAILED, 0, 1);
        putSubmissionRow("sub-delivered", ContactStatus.DELIVERED, 0, 1);
        putSubmissionRow("sub-cancelled", ContactStatus.CANCELLED, 0, 1);
        putSubmissionRow("sub-auto", ContactStatus.DEAD_LETTERED, 0, 1);

        Map<String, String> rowsBefore = submissionRowSnapshot();
        Map<String, String> journalBefore = journalSnapshot(journal);
        List<Object> laneBefore = laneEntriesFor(live);
        int pendingBefore = pendingAttempts();
        int activeBefore = activeSubmissionsOf("client-a");
        int abortsBefore = service.abortLog(null).aborts().size();

        // Stale generation on the live row, every non-DISPATCHING status, and an unknown id.
        assertThatThrownBy(() -> service.abort(live, 2, REASON))
                .isInstanceOf(ContactTransitionConflictException.class);
        assertThatThrownBy(() -> service.abort(live, 0, REASON))
                .isInstanceOf(ContactTransitionConflictException.class);
        for (String id : new String[] {"sub-queued", "sub-failed", "sub-delivered",
                "sub-cancelled", "sub-auto"}) {
            assertThatThrownBy(() -> service.abort(id, 1, REASON))
                    .as("abort of %s", id)
                    .isInstanceOf(ContactTransitionConflictException.class);
        }
        assertThatThrownBy(() -> service.abort("sub-unknown", 1, REASON))
                .isInstanceOf(ContactSubmissionNotFoundException.class);

        // Nothing moved: the live lease, the rows, the counters, the journal and the log.
        assertThat(service.get(live).status()).isEqualTo(ContactStatus.DISPATCHING);
        assertThat(service.get(live).currentAttempt().executionLeaseExpiresAt()).isNotNull();
        assertThat(service.get(live).currentAttempt().lastHeartbeatAt()).isNotNull();
        assertThat(submissionRowSnapshot()).isEqualTo(rowsBefore);
        assertThat(pendingAttempts()).isEqualTo(pendingBefore);
        assertThat(activeSubmissionsOf("client-a")).isEqualTo(activeBefore);
        assertThat(journalSnapshot(journal)).isEqualTo(journalBefore);
        assertThat(service.abortLog(null).aborts()).hasSize(abortsBefore);
        assertThat(laneEntriesFor(live)).isEqualTo(laneBefore);
        assertThat(dispatcher.interruptsOf(1)).isZero();
    }

    @Test
    @DisplayName("DOD-08: a repeat abort of an operator-aborted row at the same attempt is "
            + "idempotent and appends no second record")
    void repeatAbortAtSameAttemptIsIdempotentWithNoSecondRecord() {
        AuditJournalService journal = newJournal();
        startService(1, 1, 3, 10);
        service.setAuditJournal(journal);
        dispatcher.hold.add(1);

        String id = service.submit(request("k-repeat", "repeat me"), "client-a").id();
        pollUntil(id, ContactStatus.DISPATCHING);

        ContactSubmissionResponse first = service.abort(id, 1, REASON);
        Map<String, String> rowsAfterFirst = submissionRowSnapshot();
        int journalAfterFirst = journal.size();
        int pendingAfterFirst = pendingAttempts();

        ContactSubmissionResponse second = service.abort(id, 1, "a different reason entirely");
        ContactSubmissionResponse third = service.abort(id, 1, REASON);

        assertThat(second).isEqualTo(first);
        assertThat(third).isEqualTo(first);
        assertThat(second.status()).isEqualTo(ContactStatus.DEAD_LETTERED);
        assertThat(second.currentAttempt().error())
                .isEqualTo(ContactSubmissionService.CONTACT_OPERATOR_ABORTED);

        // Nothing was written twice: the row, the counters, the journal and the log are steady,
        // and the first reason is the one that is recorded.
        assertThat(submissionRowSnapshot()).isEqualTo(rowsAfterFirst);
        assertThat(pendingAttempts()).isEqualTo(pendingAfterFirst);
        assertThat(journal.size()).isEqualTo(journalAfterFirst);
        assertThat(journal.list(10, JournalState.FAILED)).hasSize(1);
        assertThat(service.abortLog(null).aborts()).hasSize(1);
        assertThat(service.abortLog(null).aborts().get(0).reason()).isEqualTo(REASON);

        // A different generation is not an idempotent repeat: the row is terminal, so 409.
        assertThatThrownBy(() -> service.abort(id, 2, REASON))
                .isInstanceOf(ContactTransitionConflictException.class);
        assertThat(service.abortLog(null).aborts()).hasSize(1);
    }

    // ── harness ────────────────────────────────────────────────────────────────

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
                throw new AssertionError("never reached " + status + " for " + id + ", saw "
                        + snapshot.status());
            }
            sleepQuietly(20);
        }
    }

    private static void awaitCondition(java.util.function.Supplier<Boolean> condition) {
        long deadline = System.currentTimeMillis() + 5_000;
        while (!condition.get()) {
            if (System.currentTimeMillis() >= deadline) {
                throw new AssertionError("condition never matched");
            }
            sleepQuietly(20);
        }
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    /** Waits until the attempt's worker is really inside dispatch (the fence under test needs it). */
    private void awaitDispatchStarted(String id) {
        pollUntil(id, ContactStatus.DISPATCHING);
        long deadline = System.currentTimeMillis() + 5_000;
        while (!Boolean.TRUE.equals(readField(submissionRegistry().get(id), "dispatchStarted"))) {
            if (System.currentTimeMillis() >= deadline) {
                throw new AssertionError("dispatch never started for " + id);
            }
            sleepQuietly(10);
        }
    }

    private int pendingAttempts() {
        return readField(service, "pendingAttempts");
    }

    private int activeSubmissionsOf(String client) {
        Map<String, Integer> active = readField(service, "activeSubmissions");
        Integer count = active.get(client);
        return count == null ? 0 : count;
    }

    /** Every lane entry in the ring that still names this submission. */
    private List<Object> laneEntriesFor(String id) {
        Map<String, java.util.Deque<Object>> lanes = readField(service, "lanes");
        List<Object> found = new ArrayList<>();
        for (java.util.Deque<Object> lane : lanes.values()) {
            for (Object entry : lane) {
                if (id.equals(readField(entry, "submissionId"))) {
                    found.add(entry);
                }
            }
        }
        return found;
    }

    private Map<String, Object> submissionRegistry() {
        return readField(service, "submissions");
    }

    /** Every row's observable state, so a purity assertion is a single map comparison. */
    private Map<String, String> submissionRowSnapshot() {
        Map<String, String> rows = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : submissionRegistry().entrySet()) {
            Object row = entry.getValue();
            rows.put(entry.getKey(), readField(row, "status") + "|" + readField(row, "redrives")
                    + "|" + readField(row, "attempt") + "|" + readField(row, "error")
                    + "|" + readField(row, "completedAt") + "|" + readField(row, "lastHeartbeatAt")
                    + "|" + readField(row, "executionLeaseExpiresAt") + "|"
                    + readField(row, "nextRetryAt") + "|" + readField(row, "dispatchStarted")
                    + "|" + readField(row, "charged"));
        }
        return rows;
    }

    /** Every journal entry's id mapped to its state and error code, so a close is visible. */
    private static Map<String, String> journalSnapshot(AuditJournalService journal) {
        Map<String, String> snapshot = new LinkedHashMap<>();
        for (JournalState state : JournalState.values()) {
            for (AuditEntry entry : journal.list(1000, state)) {
                snapshot.put(entry.id(), state + ":" + entry.errorCode());
            }
        }
        return snapshot;
    }

    /** Hand-builds one registry row: no lane task, no journal entry, no quota charge. */
    private void putSubmissionRow(String id, ContactStatus status, int redrives, int attempt)
            {
        try {
            Class<?> rowType =
                    Class.forName(ContactSubmissionService.class.getName() + "$MutableSubmission");
            Constructor<?> constructor = rowType.getDeclaredConstructor(String.class,
                    String.class, String.class, String.class, String.class, String.class,
                    Instant.class, long.class, int.class, Instant.class);
            constructor.setAccessible(true);
            Object row = constructor.newInstance(id, "Ada Lovelace", "ada@example.com",
                    "hello there", null, "fp-" + id, clock.instant(), 0L, 3, null);
            setField(row, "status", status);
            setField(row, "redrives", redrives);
            setField(row, "attempt", attempt);
            if (status == ContactStatus.DEAD_LETTERED) {
                setField(row, "error", ContactSubmissionService.CONTACT_DISPATCH_FAILED);
            }
            submissionRegistry().put(id, row);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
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

    /**
     * Dispatcher that parks the generations a test names and records the abort's interrupt. In
     * interrupt-hostile mode the interrupt is swallowed and the call stays parked, which is how the
     * "the abort never blocks on the worker" assertion is proven.
     */
    private static final class HoldDispatcher implements ContactDispatcher {

        final java.util.Set<Integer> hold = ConcurrentHashMap.newKeySet();
        final ConcurrentLinkedQueue<String> dispatchOrder = new ConcurrentLinkedQueue<>();
        private final Map<Integer, AtomicInteger> interrupts = new ConcurrentHashMap<>();
        private final Object monitor = new Object();
        private boolean open;
        volatile boolean swallowInterrupts;

        int interruptsOf(int generation) {
            AtomicInteger count = interrupts.get(generation);
            return count == null ? 0 : count.get();
        }

        /** Every generation this dispatcher was asked to run for the named submission. */
        List<Integer> generationsFor(String submissionId) {
            List<Integer> generations = new ArrayList<>();
            for (String entry : dispatchOrder) {
                int at = entry.lastIndexOf('@');
                if (entry.substring(0, at).equals(submissionId)) {
                    generations.add(Integer.parseInt(entry.substring(at + 1)));
                }
            }
            return generations;
        }

        void releaseAll() {
            synchronized (monitor) {
                open = true;
                monitor.notifyAll();
            }
        }

        @Override
        public void dispatch(String submissionId, int generation) throws Exception {
            dispatchOrder.add(submissionId + "@" + generation);
            if (!hold.contains(generation)) {
                return;
            }
            if (swallowInterrupts) {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (System.nanoTime() < deadline) {
                    synchronized (monitor) {
                        if (open) {
                            return;
                        }
                        try {
                            monitor.wait(200L);
                        } catch (InterruptedException recorded) {
                            interrupts.computeIfAbsent(generation, key -> new AtomicInteger())
                                    .incrementAndGet();
                        }
                    }
                }
                return;
            }
            synchronized (monitor) {
                while (!open) {
                    try {
                        monitor.wait(60_000L);
                    } catch (InterruptedException propagated) {
                        interrupts.computeIfAbsent(generation, key -> new AtomicInteger())
                                .incrementAndGet();
                        throw propagated;
                    }
                }
            }
        }
    }

    /** Mutable clock: the service stamps every lease, heartbeat and completion from it. */
    private static final class MutableClock extends Clock {
        private final AtomicLong epochNanos = new AtomicLong(
                Instant.parse("2026-01-01T00:00:00Z").toEpochMilli() * 1_000_000L);

        void advance(long seconds) {
            epochNanos.addAndGet(Duration.ofSeconds(seconds).toNanos());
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
            return Instant.ofEpochSecond(0, epochNanos.get());
        }
    }
}
