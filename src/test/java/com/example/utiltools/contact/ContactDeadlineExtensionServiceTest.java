package com.example.utiltools.contact;

import com.example.utiltools.audit.model.AuditEntry;
import com.example.utiltools.audit.model.JournalState;
import com.example.utiltools.audit.service.AuditJournalService;
import com.example.utiltools.audit.model.OperationType;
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
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Service-level contract of the operator deadline extension (REQ-01..REQ-05, INV-EX1..INV-EX4,
 * DOD-01 / DOD-02 / DOD-03 / DOD-07): a winning call revives a deadline-failed row as
 * {@code attempt + 1} through the existing admission machinery, every refusal leaves the registry
 * byte-identical, a saturated admission restores the exact prior {@code FAILED} snapshot, and the
 * per-submission budget defaults to one extension, is disabled by {@code 0} and fails startup when
 * negative.
 */
class ContactDeadlineExtensionServiceTest {

    private static final int LEASE_SECONDS = 30;
    private static final String REASON = "venue re-opened";
    private static final String NAME = "Ada Lovelace";
    private static final String EMAIL = "ada@example.com";
    private static final String MESSAGE = "please call me back";

    private final MutableClock clock = new MutableClock();
    private final ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());
    private ParkDispatcher dispatcher;
    private ContactSubmissionService service;

    @AfterEach
    void tearDown() {
        stopService();
    }

    private void stopService() {
        if (dispatcher != null) {
            dispatcher.releaseAll();
        }
        if (service != null) {
            service.shutdown();
            service = null;
        }
    }

    /**
     * The full test-visible constructor with the per-submission extension budget explicit; every
     * other knob is pinned so the counters and the gate order are deterministic.
     */
    private ContactSubmissionService startService(int workerCount, int queueCapacity,
            int maxActivePerClient, int maxDeadlineExtensions) {
        dispatcher = new ParkDispatcher();
        service = new ContactSubmissionService(dispatcher, workerCount, queueCapacity, 0L, 3,
                LEASE_SECONDS, 1000, 0, clock, 1000, 60_000, 1000, 3, maxActivePerClient, 100, 0,
                5, 0, maxDeadlineExtensions);
        return service;
    }

    /** The same constructor one argument shorter, so the default budget applies. */
    private ContactSubmissionService startServiceWithDefaultBudget(int workerCount,
            int queueCapacity, int maxActivePerClient) {
        dispatcher = new ParkDispatcher();
        service = new ContactSubmissionService(dispatcher, workerCount, queueCapacity, 0L, 3,
                LEASE_SECONDS, 1000, 0, clock, 1000, 60_000, 1000, 3, maxActivePerClient, 100, 0,
                5, 0);
        return service;
    }

    // ── DOD-01 / REQ-03 / REQ-05 ────────────────────────────────────────────────

    @Test
    @DisplayName("DOD-01: a deadline-failed submission is requeued as attempt+1 with a fresh "
            + "deadline, a new journal entry and exactly one payload-free log record")
    void extendDeadlineRequeuesDeadlineFailedSubmissionAsNextAttempt() {
        AuditJournalService journal = newJournal();
        startService(1, 1, 5, 1);
        service.setAuditJournal(journal);
        dispatcher.swallowInterrupts = true;
        dispatcher.hold(1);
        dispatcher.hold(2);

        String id = service.submit(request("k-extend", 20), "client-a").id();
        pollUntil(id, ContactStatus.DISPATCHING);
        awaitCondition(() -> dispatcher.startedGenerations.contains(1));
        Instant admittedAt = clock.instant();
        String gen1Entry = generationEntry(id, 1);

        // The total-life bound lapses while the attempt is still DISPATCHING: the reaper is the
        // only path into the stranded population the extension exists for.
        clock.advance(20);
        assertThat(service.reapExpiredDeadlines()).isEqualTo(1);

        ContactSubmissionResponse failed = service.get(id);
        assertThat(failed.status()).isEqualTo(ContactStatus.FAILED);
        assertThat(failed.currentAttempt().error())
                .isEqualTo(ContactSubmissionService.CONTACT_DEADLINE_EXCEEDED);
        assertThat(failed.attempt()).isEqualTo(1);
        assertThat(failed.deadlineAt()).isEqualTo(admittedAt.plusSeconds(20));
        Instant failedStartedAt = failed.currentAttempt().startedAt();
        assertThat(failedStartedAt).isEqualTo(admittedAt);
        assertThat(failed.currentAttempt().auditEntryId()).isNull();
        assertThat(journal.find(gen1Entry).orElseThrow().state()).isEqualTo(JournalState.FAILED);
        Map<String, String> journalBefore = journalSnapshot(journal);

        clock.advance(1);
        Instant extendNow = clock.instant();

        ContactSubmissionResponse extended = service.extendDeadline(id, 1, 120, REASON);

        // attempt+1 / maxAttempts == attempt, QUEUED -> DISPATCHING through the normal admission.
        assertThat(extended.status()).isEqualTo(ContactStatus.DISPATCHING);
        assertThat(extended.attempt()).isEqualTo(2);
        assertThat(extended.maxAttempts()).isEqualTo(2);
        assertThat(extended.currentAttempt().attempt()).isEqualTo(2);
        // The deadline moved strictly forward to now + extensionSeconds.
        assertThat(extended.deadlineAt()).isEqualTo(extendNow.plusSeconds(120));
        assertThat(extended.deadlineAt()).isAfter(failed.deadlineAt());
        assertThat(extended.deadlineAt()).isAfter(extendNow);
        // No stale error, completion, retry schedule, lease or heartbeat from the reaped attempt.
        assertThat(extended.currentAttempt().error()).isNull();
        assertThat(extended.currentAttempt().completedAt()).isNull();
        assertThat(extended.currentAttempt().nextRetryAt()).isNull();
        assertThat(extended.currentAttempt().startedAt()).isEqualTo(extendNow);
        assertThat(extended.currentAttempt().startedAt()).isNotEqualTo(failedStartedAt);
        assertThat(extended.currentAttempt().lastHeartbeatAt()).isEqualTo(extendNow);
        assertThat(extended.currentAttempt().executionLeaseExpiresAt())
                .isEqualTo(extendNow.plusSeconds(LEASE_SECONDS));
        assertThat(extended.currentAttempt().auditEntryId()).isNotNull();
        assertThat(extended.currentAttempt().auditEntryId()).isNotEqualTo(gen1Entry);
        // The row's own bookkeeping: one extension spent, one charge held.
        assertThat((int) readField(row(id), "deadlineExtensions")).isEqualTo(1);
        assertThat((boolean) readField(row(id), "charged")).isTrue();

        // Exactly one new CONTACT_SUBMIT entry, opened for the new generation and left PENDING.
        String gen2Entry = generationEntry(id, 2);
        assertThat(gen2Entry).isEqualTo(extended.currentAttempt().auditEntryId());
        Map<String, String> journalAfter = journalSnapshot(journal);
        assertThat(journalChanges(journalBefore, journalAfter)).containsExactly(gen2Entry);
        AuditEntry gen2 = journal.find(gen2Entry).orElseThrow();
        assertThat(gen2.operation()).isEqualTo(OperationType.CONTACT_SUBMIT);
        assertThat(gen2.state()).isEqualTo(JournalState.PENDING);
        assertThat(journal.list(10, JournalState.PENDING)).hasSize(1);
        assertThat(journal.list(10, JournalState.FAILED)).hasSize(1);
        assertThat(journal.find(gen1Entry).orElseThrow().errorCode())
                .isEqualTo(ContactSubmissionService.CONTACT_DEADLINE_EXCEEDED);

        // Exactly one payload-free extension record, newest first, with the fixed capacity.
        ContactDeadlineExtensionLogResponse log = service.deadlineExtensionLog(null);
        assertThat(log.capacity())
                .isEqualTo(ContactSubmissionService.DEADLINE_EXTENSION_LOG_CAPACITY);
        assertThat(log.limit()).isEqualTo(ContactSubmissionService.DEFAULT_LIST_LIMIT);
        assertThat(log.extensions()).hasSize(1);
        ContactDeadlineExtensionRecord record = log.extensions().get(0);
        assertThat(record.submissionId()).isEqualTo(id);
        assertThat(record.previousAttempt()).isEqualTo(1);
        assertThat(record.attempt()).isEqualTo(2);
        assertThat(record.previousDeadlineAt()).isEqualTo(failed.deadlineAt());
        assertThat(record.newDeadlineAt()).isEqualTo(extendNow.plusSeconds(120));
        assertThat(record.deadlineExtensions()).isEqualTo(1);
        assertThat(record.reason()).isEqualTo(REASON);
        assertThat(record.extendedAt()).isEqualTo(extendNow);
        // INV-EX4: no payload, idempotency key or client key reaches the operator log.
        String json = logJson();
        assertThat(json).doesNotContain(NAME).doesNotContain(EMAIL).doesNotContain(MESSAGE)
                .doesNotContain("k-extend").doesNotContain("client-a");

        // The new generation is really dispatched once the parked pre-extension worker retires,
        // and the idempotency mapping still points home.
        dispatcher.releaseAll();
        awaitCondition(() -> dispatcher.startedGenerations.contains(2));
        assertThat(idempotencyIndex()).containsEntry("k-extend", id);
        awaitCondition(() -> service.get(id).status() == ContactStatus.DELIVERED
                && pendingAttempts() == 0);
        // The extension really delivered attempt 2 and released its admission charge exactly once.
        assertThat(service.get(id).attempt()).isEqualTo(2);
        assertThat(activeSubmissions()).doesNotContainKey("client-a");
        assertThat(extensionLog()).hasSize(1);
    }

    // ── DOD-02 / REQ-02 / REQ-04 ────────────────────────────────────────────────

    @Test
    @DisplayName("DOD-02: stale attempt, wrong status, a different FAILED error, spent budget and "
            + "a closed gate each answer 409 and leave the state byte-identical")
    void refusesIneligibleExtensionAndLeavesStateByteIdentical() {
        AuditJournalService journal = newJournal();
        startService(1, 1, 5, 1);
        service.setAuditJournal(journal);
        dispatcher.swallowInterrupts = true;
        dispatcher.hold(1);
        dispatcher.hold(2);

        // A real deadline-failed row that wins its single extension: its new generation is the
        // "wrong status" population and its budget is spent.
        String extendedId = service.submit(request("k-refuse-live", 20), "client-a").id();
        pollUntil(extendedId, ContactStatus.DISPATCHING);
        awaitCondition(() -> dispatcher.startedGenerations.contains(1));
        clock.advance(20);
        assertThat(service.reapExpiredDeadlines()).isEqualTo(1);
        clock.advance(1);
        ContactSubmissionResponse extended = service.extendDeadline(extendedId, 1, 120, REASON);
        assertThat(extended.attempt()).isEqualTo(2);

        // Rows built directly so each refusal is exercised against a known row state: a
        // dispatch-failed row (a real failure, not a lapsed bound), and two deadline-failed rows
        // used for the closed-gate legs.
        putRow("sub-deadline", "client-d", ContactStatus.FAILED,
                ContactSubmissionService.CONTACT_DEADLINE_EXCEEDED, 1, clock.instant(), 0);
        putRow("sub-spent-budget", "client-i", ContactStatus.FAILED,
                ContactSubmissionService.CONTACT_DEADLINE_EXCEEDED, 1, clock.instant(), 1);
        putRow("sub-dispatch", "client-e", ContactStatus.FAILED,
                ContactSubmissionService.CONTACT_DISPATCH_FAILED, 1, clock.instant(), 0);
        putRow("sub-global-gate", "client-f", ContactStatus.FAILED,
                ContactSubmissionService.CONTACT_DEADLINE_EXCEEDED, 1, clock.instant(), 0);
        putRow("sub-client-gate", "client-g", ContactStatus.FAILED,
                ContactSubmissionService.CONTACT_DEADLINE_EXCEEDED, 1, clock.instant(), 0);

        // 1. spent budget: the row already consumed the default single extension.
        assertRefusedWithoutChange("sub-spent-budget", 1,
                "has exhausted its 1 deadline extensions");
        // 2. stale attempt generation on the same row (the fence).
        assertRefusedWithoutChange("sub-deadline", 7, "stale attempt generation");
        // 3. wrong status: the live, extended row is DISPATCHING, not FAILED.
        assertRefusedWithoutChange(extendedId, 3, "may only be extended while FAILED");
        // 4. a different FAILED error is a real dispatch failure, not a lapsed bound.
        assertRefusedWithoutChange("sub-dispatch", 1,
                "has not failed with CONTACT_DEADLINE_EXCEEDED");
        // 5. the deadline is still live (a future bound cannot be extended).
        putRow("sub-live-bound", "client-h", ContactStatus.FAILED,
                ContactSubmissionService.CONTACT_DEADLINE_EXCEEDED, 1,
                clock.instant().plusSeconds(600), 0);
        assertRefusedWithoutChange("sub-live-bound", 1,
                "has not passed its total-life deadline");
        // 6. unknown id answers 404, not a conflict.
        assertThatThrownBy(() -> service.extendDeadline("sub-missing", 1, 60, REASON))
                .isInstanceOf(ContactSubmissionNotFoundException.class);

        // 7. a closed process-wide gate refuses with 409 CONTACT_DISPATCH_SUSPENDED.
        int recordsBeforeGates = extensionLog().size();
        ContactDispatchGateResponse gate = service.suspendDispatch("maintenance window");
        assertThat(gate.suspended()).isTrue();
        assertThatThrownBy(() -> service.extendDeadline("sub-global-gate", 1, 60, REASON))
                .isInstanceOf(ContactDispatchSuspendedException.class);
        assertThat(extensionLog()).hasSize(recordsBeforeGates);
        String afterGlobal = stateFingerprint();
        assertThatThrownBy(() -> service.extendDeadline("sub-global-gate", 1, 60, REASON))
                .isInstanceOf(ContactDispatchSuspendedException.class);
        assertThat(stateFingerprint()).isEqualTo(afterGlobal);
        service.resumeDispatch(gate.suspensionId());

        // 8. a closed per-client gate refuses the same way, for that client only.
        ContactClientDispatchGateResponse clientGate =
                service.suspendClientDispatch("sub-client-gate", "client paused");
        assertThat(clientGate.suspended()).isTrue();
        assertThatThrownBy(() -> service.extendDeadline("sub-client-gate", 1, 60, REASON))
                .isInstanceOf(ContactDispatchSuspendedException.class);
        String afterClient = stateFingerprint();
        assertThatThrownBy(() -> service.extendDeadline("sub-client-gate", 1, 60, REASON))
                .isInstanceOf(ContactDispatchSuspendedException.class);
        assertThat(stateFingerprint()).isEqualTo(afterClient);
        service.resumeClientDispatch(clientGate.suspensionId());

        // No refusal spent budget, appended a record or opened a journal entry.
        assertThat(extensionLog()).hasSize(1);
        assertThat(extensionLog().get(0).submissionId()).isEqualTo(extendedId);
        assertThat(journal.list(10, JournalState.PENDING)).hasSize(1);
    }

    // ── DOD-03 / REQ-04 ────────────────────────────────────────────────────────

    @Test
    @DisplayName("DOD-03: a saturated admission answers 429, restores the exact FAILED snapshot "
            + "and releases the reserved slot exactly once")
    void saturationRestoresFailedSnapshotAndReleasesReservedSlotOnce() {
        AuditJournalService journal = newJournal();
        startService(1, 1, 5, 1);
        service.setAuditJournal(journal);
        dispatcher.swallowInterrupts = true;
        dispatcher.hold(1);

        // pendingAttempts cap = workerCount + queueCapacity = 2, so two charges saturate it.
        String id = service.submit(request("k-sat-extend", 20), "client-a").id();
        pollUntil(id, ContactStatus.DISPATCHING);
        awaitCondition(() -> dispatcher.startedGenerations.contains(1));
        String gen1Entry = generationEntry(id, 1);
        clock.advance(20);
        assertThat(service.reapExpiredDeadlines()).isEqualTo(1);
        ContactSubmissionResponse failed = service.get(id);
        assertThat(failed.status()).isEqualTo(ContactStatus.FAILED);

        // Two live charges (one parked worker, one queued) fill the admission backlog again.
        service.submit(request("k-sat-b", null), "client-b");
        service.submit(request("k-sat-c", null), "client-c");
        assertThat(pendingAttempts()).isEqualTo(2);
        clock.advance(1);

        String before = stateFingerprint();
        Map<String, String> journalBefore = journalSnapshot(journal);

        assertThatThrownBy(() -> service.extendDeadline(id, 1, 120, REASON))
                .isInstanceOf(ContactQueueFullException.class);

        // The exact prior FAILED snapshot is restored: original deadlineAt, attempt, error,
        // completion and extension count.
        ContactSubmissionResponse afterRefusal = service.get(id);
        assertThat(afterRefusal.status()).isEqualTo(ContactStatus.FAILED);
        assertThat(afterRefusal.attempt()).isEqualTo(1);
        assertThat(afterRefusal.maxAttempts()).isEqualTo(failed.maxAttempts());
        assertThat(afterRefusal.deadlineAt()).isEqualTo(failed.deadlineAt());
        assertThat(afterRefusal.currentAttempt().error())
                .isEqualTo(ContactSubmissionService.CONTACT_DEADLINE_EXCEEDED);
        assertThat(afterRefusal.currentAttempt().completedAt())
                .isEqualTo(failed.currentAttempt().completedAt());
        assertThat(afterRefusal.currentAttempt().startedAt())
                .isEqualTo(failed.currentAttempt().startedAt());
        assertThat(afterRefusal.currentAttempt().executionLeaseExpiresAt()).isNull();
        assertThat(afterRefusal.currentAttempt().nextRetryAt()).isNull();
        assertThat((int) readField(row(id), "deadlineExtensions")).isZero();
        assertThat((boolean) readField(row(id), "charged")).isFalse();
        // No lane entry for the new generation, no quota residue, no extension record.
        assertThat(laneEntriesFor(id)).isEmpty();
        assertThat(pendingAttempts()).isEqualTo(2);
        assertThat(activeSubmissions()).containsEntry("client-b", 1).containsEntry("client-c", 1)
                .doesNotContainKey("client-a");
        assertThat(extensionLog()).isEmpty();
        // The refused admission is journaled and closed once under its gate code, so no orphan
        // PENDING entry and no new open attempt is left behind for generation 2.
        assertThat(journal.list(10, JournalState.PENDING)).hasSize(2);
        assertThat(journal.list(10, JournalState.PENDING))
                .noneMatch(entry -> entry.operation() != OperationType.CONTACT_SUBMIT);
        assertThat(journal.find(gen1Entry).orElseThrow().errorCode())
                .isEqualTo(ContactSubmissionService.CONTACT_DEADLINE_EXCEEDED);
        assertThat((Object) readField(row(id), "auditEntryIds")).isEqualTo(Map.of());
        // Everything else - the other rows, the counters, the lane ring, the journal, the log - is
        // byte-identical to the pre-call state: the reserved slot was released exactly once.
        assertThat(stateFingerprint()).isEqualTo(before);

        // Draining the backlog proves the refused call leaked nothing: the very next extension
        // wins on the same row (budget still unspent) and holds exactly one slot.
        dispatcher.releaseAll();
        awaitCondition(() -> service.get(id).status() == ContactStatus.FAILED
                && pendingAttempts() == 0);
        dispatcher.hold(2);
        ContactSubmissionResponse recovered = service.extendDeadline(id, 1, 120, REASON);
        assertThat(recovered.status()).isEqualTo(ContactStatus.DISPATCHING);
        assertThat(recovered.attempt()).isEqualTo(2);
        assertThat(pendingAttempts()).isEqualTo(1);
        assertThat(activeSubmissions()).containsEntry("client-a", 1);
        assertThat(extensionLog()).hasSize(1);
        assertThat(extensionLog().get(0).submissionId()).isEqualTo(id);
        assertThat(journalChanges(journalBefore, journalSnapshot(journal))).isNotEmpty();
    }

    // ── DOD-07 / REQ-02 ────────────────────────────────────────────────────────

    @Test
    @DisplayName("DOD-07: the default budget is one extension, zero disables the route and a "
            + "negative value fails construction")
    void deadlineExtensionBudgetDefaultsToOneAndZeroDisablesAndNegativeFailsStartup() {
        // default: one extension wins, the second call is 409 and appends no record.
        AuditJournalService journal = newJournal();
        startServiceWithDefaultBudget(1, 1, 5);
        service.setAuditJournal(journal);
        dispatcher.swallowInterrupts = true;
        dispatcher.hold(1);
        dispatcher.hold(2);
        assertThat((int) readField(service, "maxDeadlineExtensions")).isEqualTo(1);

        String id = service.submit(request("k-budget", 20), "client-a").id();
        pollUntil(id, ContactStatus.DISPATCHING);
        awaitCondition(() -> dispatcher.startedGenerations.contains(1));
        clock.advance(20);
        assertThat(service.reapExpiredDeadlines()).isEqualTo(1);
        clock.advance(1);

        ContactSubmissionResponse first = service.extendDeadline(id, 1, 60, REASON);
        assertThat(first.attempt()).isEqualTo(2);
        assertThat(extensionLog()).hasSize(1);
        assertThat((int) readField(row(id), "deadlineExtensions")).isEqualTo(1);

        // The single extension is spent: even a fresh deadline lapse cannot be extended again.
        clock.advance(60);
        assertThat(service.reapExpiredDeadlines()).isEqualTo(1);
        clock.advance(1);
        String beforeSecond = stateFingerprint();
        assertThatThrownBy(() -> service.extendDeadline(id, 2, 60, REASON))
                .isInstanceOf(ContactTransitionConflictException.class)
                .hasMessageContaining("has exhausted its 1 deadline extensions");
        assertThat(stateFingerprint()).isEqualTo(beforeSecond);
        assertThat(extensionLog()).hasSize(1);
        assertThat((int) readField(row(id), "deadlineExtensions")).isEqualTo(1);
        stopService();

        // zero: the route is disabled rather than unlimited.
        AuditJournalService zeroJournal = newJournal();
        startService(1, 1, 5, 0);
        service.setAuditJournal(zeroJournal);
        dispatcher.swallowInterrupts = true;
        dispatcher.hold(1);
        String zeroId = service.submit(request("k-zero", 20), "client-a").id();
        pollUntil(zeroId, ContactStatus.DISPATCHING);
        awaitCondition(() -> dispatcher.startedGenerations.contains(1));
        clock.advance(20);
        assertThat(service.reapExpiredDeadlines()).isEqualTo(1);
        clock.advance(1);
        String beforeZero = stateFingerprint();
        assertThatThrownBy(() -> service.extendDeadline(zeroId, 1, 60, REASON))
                .isInstanceOf(ContactTransitionConflictException.class)
                .hasMessageContaining("has exhausted its 0 deadline extensions");
        assertThat(stateFingerprint()).isEqualTo(beforeZero);
        assertThat(extensionLog()).isEmpty();
        assertThat(service.deadlineExtensionLog(10).extensions()).isEmpty();
        assertThat(zeroJournal.list(10, JournalState.PENDING)).isEmpty();
        assertThat(zeroJournal.list(10, JournalState.FAILED)).hasSize(1);
        stopService();

        // negative: a configuration error at construction, never a silently disabled route.
        assertThatThrownBy(() -> new ContactSubmissionService(new ParkDispatcher(), 1, 1, 0L, 3,
                LEASE_SECONDS, 1000, 0, clock, 1000, 60_000, 1000, 3, 5, 100, 0, 5, 0, -1))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("max-deadline-extensions=-1");
    }

    // ── harness ────────────────────────────────────────────────────────────────

    private static ContactSubmissionRequest request(String key, Integer deadlineSeconds) {
        return new ContactSubmissionRequest(NAME, EMAIL, MESSAGE, key, deadlineSeconds);
    }

    /** One refusal leg: 409 with the pinned reason and no observable state change at all. */
    private void assertRefusedWithoutChange(String id, int attempt, String expectedReason) {
        String before = stateFingerprint();
        int records = extensionLog().size();
        assertThatThrownBy(() -> service.extendDeadline(id, attempt, 60, REASON))
                .isInstanceOf(ContactTransitionConflictException.class)
                .hasMessageContaining(expectedReason);
        assertThat(stateFingerprint()).isEqualTo(before);
        assertThat(extensionLog()).hasSize(records);
    }

    /**
     * Every observable byte of the registry, the counters, the lane ring, the journal and the
     * extension log, so a refusal assertion is a single comparison (INV-EX1).
     */
    private String stateFingerprint() {
        return rowFingerprint() + "\nidem=" + new TreeMap<>(idempotencyIndex()) + "\nactive="
                + new TreeMap<>(activeSubmissions()) + "\npending=" + pendingAttempts()
                + "\nlanes=" + laneFingerprint() + "\nlog=" + logJson();
    }

    private String rowFingerprint() {
        Map<String, String> rows = new LinkedHashMap<>();
        Map<String, Object> registry = readField(service, "submissions");
        for (Map.Entry<String, Object> entry : new TreeMap<>(registry).entrySet()) {
            Object row = entry.getValue();
            rows.put(entry.getKey(), readField(row, "status") + "|" + readField(row, "attempt")
                    + "|" + readField(row, "maxAttempts") + "|" + readField(row, "deadlineAt")
                    + "|" + readField(row, "error") + "|" + readField(row, "completedAt")
                    + "|" + readField(row, "startedAt") + "|" + readField(row, "lastHeartbeatAt")
                    + "|" + readField(row, "executionLeaseExpiresAt") + "|"
                    + readField(row, "nextRetryAt") + "|" + readField(row, "deadlineExtensions")
                    + "|" + readField(row, "redrives") + "|" + readField(row, "charged")
                    + "|" + readField(row, "clientKey") + "|" + readField(row, "auditEntryIds"));
        }
        return rows.toString();
    }

    private String laneFingerprint() {
        Map<String, Object> lanes = readField(service, "lanes");
        Map<String, String> flat = new TreeMap<>();
        for (Map.Entry<String, Object> entry : lanes.entrySet()) {
            Deque<?> lane = (Deque<?>) entry.getValue();
            List<String> entries = new ArrayList<>();
            for (Object laneEntry : lane) {
                entries.add(readField(laneEntry, "submissionId") + "@"
                        + readField(laneEntry, "generation"));
            }
            flat.put(entry.getKey(), entries.toString());
        }
        return flat.toString();
    }

    private List<String> laneEntriesFor(String id) {
        Map<String, Object> lanes = readField(service, "lanes");
        List<String> found = new ArrayList<>();
        for (Object lane : lanes.values()) {
            for (Object laneEntry : (Deque<?>) lane) {
                if (id.equals(readField(laneEntry, "submissionId"))) {
                    found.add(id + "@" + readField(laneEntry, "generation"));
                }
            }
        }
        return found;
    }

    private String logJson() {
        try {
            return objectMapper.writeValueAsString(service.deadlineExtensionLog(null));
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private List<ContactDeadlineExtensionRecord> extensionLog() {
        return service.deadlineExtensionLog(null).extensions();
    }

    private int pendingAttempts() {
        return readField(service, "pendingAttempts");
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

    private Map<String, Integer> activeSubmissions() {
        return readField(service, "activeSubmissions");
    }

    private Object row(String id) {
        Map<String, Object> registry = readField(service, "submissions");
        Object row = registry.get(id);
        assertThat(row).as("row %s", id).isNotNull();
        return row;
    }

    /** The open journal entry id of one generation, read off the row. */
    private String generationEntry(String id, int generation) {
        Map<Integer, String> entries = readField(row(id), "auditEntryIds");
        String entry = entries.get(generation);
        assertThat(entry).as("journal entry of %s@%d", id, generation).isNotNull();
        return entry;
    }

    /**
     * Publishes a known row state directly, so a refusal leg does not depend on the dispatch
     * machinery: the row is registered without a lane entry, a charge or a journal entry.
     */
    private void putRow(String id, String clientKey, ContactStatus status, String error,
            int attempt, Instant deadlineAt, int deadlineExtensions) {
        try {
            Class<?> rowType =
                    Class.forName(ContactSubmissionService.class.getName() + "$MutableSubmission");
            Constructor<?> constructor = rowType.getDeclaredConstructor(String.class, String.class,
                    String.class, String.class, String.class, String.class, Instant.class,
                    long.class, int.class, Instant.class);
            constructor.setAccessible(true);
            Object row = constructor.newInstance(id, NAME, EMAIL, MESSAGE, null, "fp-" + id,
                    clock.instant(), 0L, attempt, deadlineAt);
            setField(row, "status", status);
            setField(row, "error", error);
            setField(row, "attempt", attempt);
            setField(row, "maxAttempts", attempt);
            setField(row, "completedAt", deadlineAt);
            setField(row, "startedAt", deadlineAt);
            setField(row, "deadlineExtensions", deadlineExtensions);
            setField(row, "clientKey", clientKey);
            Map<String, Object> registry = readField(service, "submissions");
            registry.put(id, row);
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

    private static Map<String, String> journalSnapshot(AuditJournalService journal) {
        Map<String, String> snapshot = new LinkedHashMap<>();
        for (JournalState state : JournalState.values()) {
            for (AuditEntry entry : journal.list(1000, state)) {
                snapshot.put(entry.id(), state + ":" + entry.errorCode());
            }
        }
        return snapshot;
    }

    private static List<String> journalChanges(Map<String, String> before,
            Map<String, String> after) {
        List<String> changed = new ArrayList<>();
        for (Map.Entry<String, String> entry : after.entrySet()) {
            if (!entry.getValue().equals(before.get(entry.getKey()))) {
                changed.add(entry.getKey());
            }
        }
        return changed;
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

    private static AuditJournalService newJournal() {
        return new AuditJournalService(new ObjectMapper(), 5_000, 10_000_000, 60L);
    }

    /**
     * Dispatcher that parks named generations until released and records what it started. With
     * {@link #swallowInterrupts} set it ignores the reaper's interrupt, so a parked worker stays
     * put instead of unwinding the attempt it no longer owns.
     */
    private static final class ParkDispatcher implements ContactDispatcher {

        final Set<Integer> holdGenerations = ConcurrentHashMap.newKeySet();
        final ConcurrentLinkedQueue<Integer> startedGenerations = new ConcurrentLinkedQueue<>();
        private final Object monitor = new Object();
        volatile boolean swallowInterrupts;

        void hold(int generation) {
            holdGenerations.add(generation);
        }

        void releaseAll() {
            synchronized (monitor) {
                holdGenerations.clear();
                monitor.notifyAll();
            }
        }

        @Override
        public void dispatch(String submissionId, int generation) throws Exception {
            startedGenerations.add(generation);
            synchronized (monitor) {
                while (holdGenerations.contains(generation)) {
                    try {
                        monitor.wait(200L);
                    } catch (InterruptedException e) {
                        if (!swallowInterrupts) {
                            throw e;
                        }
                        // Hostile mode: the interrupt is swallowed and the call stays parked.
                    }
                }
            }
        }
    }

    /** Mutable clock: the service stamps the deadline, lease, heartbeat and log from it. */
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
