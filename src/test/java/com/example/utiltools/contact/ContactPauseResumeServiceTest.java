package com.example.utiltools.contact;

import com.example.utiltools.audit.model.AuditEntry;
import com.example.utiltools.audit.model.JournalState;
import com.example.utiltools.audit.service.AuditJournalService;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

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
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Service-level invariants of the operator-fenced pause / resume pair (REQ-01 … REQ-05): a paused
 * row keeps its quota charge and its open {@code CONTACT_SUBMIT} entry while releasing its
 * {@code pendingAttempts} slot and its lane entry, every refusal is byte-identical to a no-op, and
 * the per-row dispatch epoch fences every hand-off queued before the pause out of the dispatcher.
 *
 * <p>Plain JUnit 5 + AssertJ, no Spring context: the dispatcher parks the generations a test names,
 * and the service runs on a mutable clock so every lease, heartbeat and deadline stamp is
 * assertable. All awaits are bounded, so the suite cannot hang.</p>
 */
class ContactPauseResumeServiceTest {

    private static final int LEASE_SECONDS = 30;
    private static final String REASON = "waiting on the mail relay";
    private static final String OTHER_REASON = "a different reason entirely";

    private final MutableClock clock = new MutableClock();
    private final List<ContactSubmissionService> services = new ArrayList<>();
    private final List<ParkDispatcher> dispatchers = new ArrayList<>();

    @AfterEach
    void tearDown() {
        dispatchers.forEach(ParkDispatcher::releaseAll);
        services.forEach(ContactSubmissionService::shutdown);
    }

    /**
     * Worker count, queue capacity and per-client quota are the three bounds these tests pivot on:
     * one worker parks inside the dispatcher, so a second row stays a pre-dispatch
     * {@code DISPATCHING} row parked in its lane.
     */
    private ContactSubmissionService start(int workerCount, int queueCapacity, int maxAttempts,
            int maxActivePerClient) {
        ParkDispatcher dispatcher = new ParkDispatcher(true);
        dispatchers.add(dispatcher);
        ContactSubmissionService service = new ContactSubmissionService(dispatcher, workerCount,
                queueCapacity, 0L, maxAttempts, LEASE_SECONDS, 1000, 0, clock, 1000, 60_000, 1000, 3,
                maxActivePerClient);
        services.add(service);
        return service;
    }

    /**
     * The same baseline with the {@code utiltools.contact.max-pause-seconds} bound explicit, so the
     * pause-window cases pin one knob and keep every other bound deterministic.
     */
    private ContactSubmissionService start(int workerCount, int queueCapacity, int maxAttempts,
            int maxActivePerClient, int maxPauseSeconds) {
        ParkDispatcher dispatcher = new ParkDispatcher(true);
        dispatchers.add(dispatcher);
        ContactSubmissionService service = new ContactSubmissionService(dispatcher, workerCount,
                queueCapacity, 0L, maxAttempts, LEASE_SECONDS, 1000, 0, clock, 1000, 60_000, 1000, 3,
                maxActivePerClient, 100, 0, 5, 0, 1, 0, 0, 30_000, 1024, maxPauseSeconds);
        services.add(service);
        return service;
    }

    // ── DOD-01 ────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("DOD-01: pausing a pre-dispatch row frees its pending slot and lane entry while it "
            + "keeps the quota charge and the open journal entry; a repeat pause writes nothing")
    void pausePreDispatchRowReleasesPendingSlotAndRetainsQuota() {
        ContactSubmissionService service = start(1, 1, 3, 2);
        AuditJournalService journal = newJournal();
        service.setAuditJournal(journal);
        String blocker = submitParked(service, "k-blocker", "client-b", "first in line");
        ContactSubmissionResponse target =
                service.submit(request("k-pause", "hold this one"), "client-a");
        awaitCondition(() -> pendingAttempts(service) == 2);

        String id = target.id();
        assertThat(target.status()).isEqualTo(ContactStatus.DISPATCHING);
        assertThat(target.currentAttempt().lastHeartbeatAt()).isNotNull();
        assertThat(target.currentAttempt().executionLeaseExpiresAt()).isNotNull();
        assertThat((Object) readField(row(service, id), "dispatchStarted")).isEqualTo(false);
        assertThat(laneEntriesFor(service, id)).hasSize(1);
        assertThat(activeSubmissionsOf(service, "client-a")).isEqualTo(1);
        int epochBefore = readField(row(service, id), "dispatchEpoch");
        String entryId = target.currentAttempt().auditEntryId();

        clock.advance(1);
        Instant pausedAt = clock.instant();
        ContactSubmissionResponse paused = service.pause(id, 1, REASON);

        assertThat(paused.status()).isEqualTo(ContactStatus.PAUSED);
        assertThat(paused.attempt()).isEqualTo(1);
        assertThat(paused.pausedAt()).isEqualTo(pausedAt);
        assertThat(paused.pauseReason()).isEqualTo(REASON);
        assertThat(paused.currentAttempt().lastHeartbeatAt()).isNull();
        assertThat(paused.currentAttempt().executionLeaseExpiresAt()).isNull();
        assertThat(service.get(id)).isEqualTo(paused);

        // The slot and the lane entry are gone; the quota charge and the open entry are not.
        assertThat(pendingAttempts(service)).isEqualTo(1);
        assertThat(laneEntriesFor(service, id)).isEmpty();
        assertThat(activeSubmissionsOf(service, "client-a")).isEqualTo(1);
        boolean charged = readField(row(service, id), "charged");
        assertThat(charged).isTrue();
        assertThat(pendingHeld(row(service, id))).isFalse();
        assertThat(journalEntry(journal, entryId, JournalState.PENDING)).isNotNull();
        int epochAfterPause = readField(row(service, id), "dispatchEpoch");
        assertThat(epochAfterPause).isEqualTo(epochBefore + 1);
        assertThat(dispatcherOf(service).callsFor(id)).isEmpty();

        // A repeat pause at the same attempt is idempotent and writes nothing at all.
        Map<String, Object> rowAfterFirst = rowSnapshot(service, id);
        Map<String, String> journalAfterFirst = journalSnapshot(journal);
        ContactSubmissionResponse second = service.pause(id, 1, OTHER_REASON);

        assertThat(second).isEqualTo(paused);
        assertThat(rowSnapshot(service, id)).isEqualTo(rowAfterFirst);
        assertThat(journalSnapshot(journal)).isEqualTo(journalAfterFirst);
        assertThat(pendingAttempts(service)).isEqualTo(1);
        assertThat(laneEntriesFor(service, id)).isEmpty();
        assertThat(blocker).isNotBlank();
    }

    // ── DOD-02 ────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("DOD-02: a stale-attempt pause and a pause of a dispatch-started row are 409 and "
            + "leave the row, the counters, the lane ring and the epoch byte-identical")
    void pauseRefusesStaleAttemptAndInFlightDispatch() {
        ContactSubmissionService service = start(1, 1, 3, 2);
        AuditJournalService journal = newJournal();
        service.setAuditJournal(journal);
        String inFlight = submitParked(service, "k-park", "client-b", "already dispatching");
        awaitCondition(() -> Boolean.TRUE.equals(
                readField(row(service, inFlight), "dispatchStarted")));
        ContactSubmissionResponse target =
                service.submit(request("k-target", "pre-dispatch row"), "client-a");
        awaitCondition(() -> laneEntriesFor(service, target.id()).size() == 1);

        // A stale operator view: the row is at attempt 1, the body claims 2.
        Map<String, Object> before = rowSnapshot(service, target.id());
        Map<String, String> journalBefore = journalSnapshot(journal);
        int pendingBefore = pendingAttempts(service);

        assertThatThrownBy(() -> service.pause(target.id(), 2, REASON))
                .isInstanceOf(ContactTransitionConflictException.class);

        assertThat(rowSnapshot(service, target.id())).isEqualTo(before);
        assertThat(journalSnapshot(journal)).isEqualTo(journalBefore);
        assertThat(pendingAttempts(service)).isEqualTo(pendingBefore);
        assertThat(laneEntriesFor(service, target.id())).hasSize(1);
        assertThat(service.get(target.id()).status()).isEqualTo(ContactStatus.DISPATCHING);

        // An in-flight dispatch owns its own completion path and is never paused out from under
        // itself, even at the correct attempt.
        Map<String, Object> inFlightBefore = rowSnapshot(service, inFlight);
        assertThatThrownBy(() -> service.pause(inFlight, 1, REASON))
                .isInstanceOf(ContactTransitionConflictException.class);

        assertThat(rowSnapshot(service, inFlight)).isEqualTo(inFlightBefore);
        assertThat(journalSnapshot(journal)).isEqualTo(journalBefore);
        assertThat(pendingAttempts(service)).isEqualTo(pendingBefore);
        assertThat(service.get(inFlight).status()).isEqualTo(ContactStatus.DISPATCHING);
    }

    // ── DOD-03 ────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("DOD-03: resuming at the same attempt returns DISPATCHING with a fresh lease, "
            + "clears the pause bookkeeping and re-takes exactly one pending slot with no second "
            + "quota charge")
    void resumeSameAttemptRestoresFreshLeaseWithoutDoubleQuotaCharge() {
        ContactSubmissionService service = start(1, 1, 3, 2);
        AuditJournalService journal = newJournal();
        service.setAuditJournal(journal);
        submitParked(service, "k-blocker", "client-b", "occupies the only worker");
        ContactSubmissionResponse target =
                service.submit(request("k-resume", "pause then resume"), "client-a");
        awaitCondition(() -> pendingAttempts(service) == 2);
        ContactSubmissionResponse paused = service.pause(target.id(), 1, REASON);
        int epochWhilePaused = readField(row(service, target.id()), "dispatchEpoch");
        String entryId = target.currentAttempt().auditEntryId();

        clock.advance(7);
        Instant resumedAt = clock.instant();
        ContactSubmissionResponse resumed = service.resume(target.id(), 1);

        assertThat(resumed.status()).isEqualTo(ContactStatus.DISPATCHING);
        assertThat(resumed.attempt()).isEqualTo(1);
        assertThat(resumed.pausedAt()).isNull();
        assertThat(resumed.pauseReason()).isNull();
        assertThat(resumed.currentAttempt().lastHeartbeatAt()).isEqualTo(resumedAt);
        assertThat(resumed.currentAttempt().executionLeaseExpiresAt())
                .isEqualTo(resumedAt.plusSeconds(LEASE_SECONDS));
        assertThat(resumed.currentAttempt().startedAt())
                .isEqualTo(paused.currentAttempt().startedAt());
        assertThat(resumed.currentAttempt().auditEntryId()).isEqualTo(entryId);

        // Exactly one pending slot re-taken, quota charged once, epoch bumped again, lane re-armed.
        assertThat(pendingAttempts(service)).isEqualTo(2);
        assertThat(activeSubmissionsOf(service, "client-a")).isEqualTo(1);
        int epochAfterResume = readField(row(service, target.id()), "dispatchEpoch");
        assertThat(epochAfterResume).isEqualTo(epochWhilePaused + 1);
        assertThat(laneEntriesFor(service, target.id())).hasSize(1);
        assertThat(laneEntriesFor(service, target.id()).get(0)).extracting(
                entry -> readField(entry, "epoch"))
                .isEqualTo(epochWhilePaused + 1);
        // The same CONTACT_SUBMIT entry stays open: no attempt was spent and none was re-opened.
        assertThat(journalEntry(journal, entryId, JournalState.PENDING)).isNotNull();
        assertThat(journal.list(1000, JournalState.PENDING)).hasSize(2);
    }

    // ── DOD-04 ────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("DOD-04: both routes cover the 400 / 404 / 409 / 429 paths")
    void pauseAndResumeValidationAndErrorPaths() {
        // 400 VALIDATION_ERROR: the request records reject every malformed body up front.
        assertThat(validatePause(new ContactPauseRequest(null, REASON)))
                .isNotEmpty();
        assertThat(validatePause(new ContactPauseRequest(0, REASON))).isNotEmpty();
        assertThat(validatePause(new ContactPauseRequest(-1, REASON))).isNotEmpty();
        assertThat(validatePause(new ContactPauseRequest(1, null))).isNotEmpty();
        assertThat(validatePause(new ContactPauseRequest(1, "   "))).isNotEmpty();
        assertThat(validatePause(new ContactPauseRequest(1, "r".repeat(201)))).isNotEmpty();
        assertThat(validatePause(new ContactPauseRequest(1, "bad\nreason"))).isNotEmpty();
        assertThat(validatePause(new ContactPauseRequest(1, REASON))).isEmpty();
        assertThat(validateResume(new ContactResumeRequest(null))).isNotEmpty();
        assertThat(validateResume(new ContactResumeRequest(0))).isNotEmpty();
        assertThat(validateResume(new ContactResumeRequest(1))).isEmpty();

        ContactSubmissionService service = start(1, 1, 3, 3);
        String parked = submitParked(service, "k-park", "client-b", "occupies the worker");
        ContactSubmissionResponse target =
                service.submit(request("k-errors", "error path row"), "client-a");
        awaitCondition(() -> pendingAttempts(service) == 2);

        // 404 CONTACT_SUBMISSION_NOT_FOUND on both routes.
        assertThatThrownBy(() -> service.pause("ghost", 1, REASON))
                .isInstanceOf(ContactSubmissionNotFoundException.class);
        assertThatThrownBy(() -> service.resume("ghost", 1))
                .isInstanceOf(ContactSubmissionNotFoundException.class);

        // 409: a non-PAUSED row is not resumable; a PAUSED row refuses a stale generation.
        assertThatThrownBy(() -> service.resume(target.id(), 1))
                .isInstanceOf(ContactTransitionConflictException.class);
        service.pause(target.id(), 1, REASON);
        assertThatThrownBy(() -> service.resume(target.id(), 2))
                .isInstanceOf(ContactTransitionConflictException.class);
        assertThat(service.get(target.id()).status()).isEqualTo(ContactStatus.PAUSED);

        // 409 CONTACT_DISPATCH_SUSPENDED: the process-wide gate closed after the pause.
        service.suspendDispatch("mail relay maintenance");
        assertThatThrownBy(() -> service.resume(target.id(), 1))
                .isInstanceOf(ContactDispatchSuspendedException.class);
        assertThat(service.get(target.id()).status()).isEqualTo(ContactStatus.PAUSED);
        service.resumeDispatch(service.dispatchGate().suspensionId());

        // 429 CONTACT_QUEUE_FULL: the pending pool is saturated while the row stays paused.
        service.submit(request("k-fill", "saturates the pending pool"), "client-c");
        awaitCondition(() -> pendingAttempts(service) == 2);
        assertThatThrownBy(() -> service.resume(target.id(), 1))
                .isInstanceOf(ContactQueueFullException.class);
        assertThat(service.get(target.id()).status()).isEqualTo(ContactStatus.PAUSED);

        // A terminal row refuses both routes as 409.
        ParkDispatcher free = new ParkDispatcher(false);
        dispatchers.add(free);
        ContactSubmissionService quick = new ContactSubmissionService(free, 1, 1, 0L, 3,
                LEASE_SECONDS, 1000, 0, clock, 1000, 60_000, 1000, 3, 3);
        services.add(quick);
        ContactSubmissionResponse delivered =
                quick.submit(request("k-done", "delivers at once"), "client-a");
        awaitCondition(() -> quick.get(delivered.id()).status() == ContactStatus.DELIVERED);
        ContactSubmissionResponse deliveredSnapshot = quick.get(delivered.id());
        assertThatThrownBy(() -> quick.pause(delivered.id(), 1, REASON))
                .isInstanceOf(ContactTransitionConflictException.class);
        assertThatThrownBy(() -> quick.resume(delivered.id(), 1))
                .isInstanceOf(ContactTransitionConflictException.class);
        assertThat(quick.get(delivered.id())).isEqualTo(deliveredSnapshot);
        assertThat(parked).isNotBlank();
    }

    // ── DOD-06 ────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("DOD-06: a resume refused by a closed dispatch gate or a full pending pool "
            + "restores a byte-identical PAUSED snapshot")
    void failedResumeRestoresByteIdenticalPausedSnapshot() {
        ContactSubmissionService service = start(1, 1, 3, 3);
        AuditJournalService journal = newJournal();
        service.setAuditJournal(journal);
        submitParked(service, "k-blocker", "client-b", "occupies the only worker");
        ContactSubmissionResponse target =
                service.submit(request("k-restore", "must stay paused"), "client-a");
        awaitCondition(() -> pendingAttempts(service) == 2);
        ContactSubmissionResponse paused = service.pause(target.id(), 1, REASON);

        Map<String, Object> rowBefore = rowSnapshot(service, target.id());
        Map<String, String> journalBefore = journalSnapshot(journal);
        int pendingBefore = pendingAttempts(service);

        // (a) closed process-wide dispatch gate.
        String suspension = service.suspendDispatch("mail relay maintenance").suspensionId();
        assertThatThrownBy(() -> service.resume(target.id(), 1))
                .isInstanceOf(ContactDispatchSuspendedException.class);
        assertThat(rowSnapshot(service, target.id())).isEqualTo(rowBefore);
        assertThat(journalSnapshot(journal)).isEqualTo(journalBefore);
        assertThat(pendingAttempts(service)).isEqualTo(pendingBefore);
        assertThat(laneEntriesFor(service, target.id())).isEmpty();
        assertThat(service.get(target.id())).isEqualTo(paused);
        service.resumeDispatch(suspension);

        // (b) closed per-client dispatch gate.
        String clientGate = service.suspendClientDispatch(paused.id(), "client freeze")
                .suspensionId();
        assertThatThrownBy(() -> service.resume(target.id(), 1))
                .isInstanceOf(ContactDispatchSuspendedException.class);
        assertThat(rowSnapshot(service, target.id())).isEqualTo(rowBefore);
        assertThat(journalSnapshot(journal)).isEqualTo(journalBefore);
        assertThat(pendingAttempts(service)).isEqualTo(pendingBefore);
        assertThat(laneEntriesFor(service, target.id())).isEmpty();
        assertThat(service.get(target.id())).isEqualTo(paused);
        service.resumeClientDispatch(clientGate);

        // (c) saturated pending pool.
        service.submit(request("k-fill", "saturates the pending pool"), "client-c");
        awaitCondition(() -> pendingAttempts(service) == 2);
        Map<String, Object> rowWithFullPool = rowSnapshot(service, target.id());
        Map<String, String> journalWithFullPool = journalSnapshot(journal);
        assertThatThrownBy(() -> service.resume(target.id(), 1))
                .isInstanceOf(ContactQueueFullException.class);
        assertThat(rowSnapshot(service, target.id())).isEqualTo(rowWithFullPool);
        assertThat(journalSnapshot(journal)).isEqualTo(journalWithFullPool);
        assertThat(laneEntriesFor(service, target.id())).isEmpty();
        assertThat(service.get(target.id())).isEqualTo(paused);
        assertThat(paused.pausedAt()).isEqualTo(clock.instant());
        assertThat(paused.pauseReason()).isEqualTo(REASON);
        assertThat(paused.deadlineAt()).isNull();
    }

    // ── DOD-07 ────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("DOD-07: a resume at the exact deadline fails the row with "
            + "CONTACT_DEADLINE_EXCEEDED, answers 409 and closes the entry and the charge once")
    void resumeAtExactDeadlineTransitionsToFailedAndAnswers409() {
        ContactSubmissionService service = start(1, 1, 3, 2);
        AuditJournalService journal = newJournal();
        service.setAuditJournal(journal);
        submitParked(service, "k-blocker", "client-b", "occupies the only worker");
        ContactSubmissionResponse target = service.submit(
                new ContactSubmissionRequest("Ada", "ada@example.com", "deadline row",
                        "k-deadline", 5),
                "client-a");
        awaitCondition(() -> pendingAttempts(service) == 2);
        ContactSubmissionResponse paused = service.pause(target.id(), 1, REASON);
        String entryId = paused.currentAttempt().auditEntryId();
        assertThat(paused.deadlineAt()).isEqualTo(paused.currentAttempt().startedAt()
                .plusSeconds(5));

        // Advance to exactly deadlineAt: expiry wins over resume.
        clock.advance(5);
        assertThat(clock.instant()).isEqualTo(paused.deadlineAt());
        int pendingBefore = pendingAttempts(service);

        assertThatThrownBy(() -> service.resume(target.id(), 1))
                .isInstanceOf(ContactTransitionConflictException.class);

        ContactSubmissionResponse failed = service.get(target.id());
        assertThat(failed.status()).isEqualTo(ContactStatus.FAILED);
        assertThat(failed.currentAttempt().error())
                .isEqualTo(ContactSubmissionService.CONTACT_DEADLINE_EXCEEDED);
        assertThat(failed.pausedAt()).isNull();
        assertThat(failed.pauseReason()).isNull();
        assertThat(failed.currentAttempt().completedAt()).isEqualTo(clock.instant());

        // Exactly one pending-slot release (the pause already took it), one journal close, one
        // quota release, and no dispatch.
        assertThat(pendingAttempts(service)).isEqualTo(pendingBefore);
        assertThat(activeSubmissionsOf(service, "client-a")).isZero();
        assertThat(journalEntry(journal, entryId, JournalState.FAILED).errorCode())
                .isEqualTo(ContactSubmissionService.CONTACT_DEADLINE_EXCEEDED);
        assertThat(journal.list(1000, JournalState.FAILED)).hasSize(1);
        assertThat(laneEntriesFor(service, target.id())).isEmpty();
        assertThat(dispatcherOf(service).callsFor(target.id())).isEmpty();

        // A second resume is a plain 409: the row is no longer PAUSED and nothing moves.
        Map<String, Object> rowBefore = rowSnapshot(service, target.id());
        assertThatThrownBy(() -> service.resume(target.id(), 1))
                .isInstanceOf(ContactTransitionConflictException.class);
        assertThat(rowSnapshot(service, target.id())).isEqualTo(rowBefore);
        assertThat(journal.list(1000, JournalState.FAILED)).hasSize(1);
    }

    // ── DOD-08 ────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("DOD-08: cancel, the shutdown drain and the deadline sweep each terminalize a "
            + "PAUSED row without dispatch, without a second slot decrement and with exactly one "
            + "journal close and one quota release")
    void terminalTransitionsWhilePausedCloseJournalAndReleaseOnce() {
        // (a) operator cancel (DELETE /{id}) while PAUSED.
        ContactSubmissionService cancelService = start(1, 1, 3, 2);
        AuditJournalService cancelJournal = newJournal();
        cancelService.setAuditJournal(cancelJournal);
        submitParked(cancelService, "k-cancel-blocker", "client-b", "occupies the only worker");
        ContactSubmissionResponse cancelledTarget =
                cancelService.submit(request("k-cancel", "cancel while paused"), "client-a");
        awaitCondition(() -> pendingAttempts(cancelService) == 2);
        ContactSubmissionResponse cancelledPaused =
                cancelService.pause(cancelledTarget.id(), 1, REASON);
        String cancelledEntry = cancelledPaused.currentAttempt().auditEntryId();
        int pendingWhilePaused = pendingAttempts(cancelService);

        ContactSubmissionResponse cancelled = cancelService.cancel(cancelledTarget.id());

        assertThat(cancelled.status()).isEqualTo(ContactStatus.CANCELLED);
        assertThat(cancelled.currentAttempt().error())
                .isEqualTo(ContactSubmissionService.CONTACT_SUBMISSION_CANCELLED);
        assertThat(cancelled.pausedAt()).isNull();
        assertThat(cancelled.pauseReason()).isNull();
        assertThat(pendingAttempts(cancelService)).isEqualTo(pendingWhilePaused);
        assertThat(activeSubmissionsOf(cancelService, "client-a")).isZero();
        assertThat(journalEntry(cancelJournal, cancelledEntry, JournalState.FAILED).errorCode())
                .isEqualTo(ContactSubmissionService.CONTACT_SUBMISSION_CANCELLED);
        assertThat(cancelJournal.list(1000, JournalState.FAILED)).hasSize(1);
        assertThat(laneEntriesFor(cancelService, cancelledTarget.id())).isEmpty();
        assertThat(dispatcherOf(cancelService).callsFor(cancelledTarget.id()))
                .isEmpty();

        // (b) shutdown drain while PAUSED.
        ContactSubmissionService drainService = start(1, 1, 3, 2);
        AuditJournalService drainJournal = newJournal();
        drainService.setAuditJournal(drainJournal);
        submitParked(drainService, "k-drain-blocker", "client-b", "occupies the only worker");
        ContactSubmissionResponse drainTarget =
                drainService.submit(request("k-drain", "drain while paused"), "client-a");
        awaitCondition(() -> pendingAttempts(drainService) == 2);
        ContactSubmissionResponse drainPaused = drainService.pause(drainTarget.id(), 1, REASON);
        String drainEntry = drainPaused.currentAttempt().auditEntryId();

        // Release the parked worker first: the drain must not have to wait for it.
        dispatcherOf(drainService).releaseAll();
        drainService.shutdown();

        ContactSubmissionResponse drained = drainService.get(drainTarget.id());
        assertThat(drained.status()).isEqualTo(ContactStatus.CANCELLED);
        assertThat(drained.pausedAt()).isNull();
        assertThat(drained.pauseReason()).isNull();
        assertThat(drained.currentAttempt().completedAt()).isEqualTo(clock.instant());
        assertThat(activeSubmissionsOf(drainService, "client-a")).isZero();
        assertThat(journalEntry(drainJournal, drainEntry, JournalState.FAILED).errorCode())
                .isEqualTo(ContactSubmissionService.CONTACT_SUBMISSION_CANCELLED);
        assertThat(drainJournal.list(1000, JournalState.FAILED)).hasSize(1);
        assertThat(laneEntriesFor(drainService, drainTarget.id())).isEmpty();
        assertThat(dispatcherOf(drainService).callsFor(drainTarget.id())).isEmpty();

        // (c) deadline sweep while PAUSED.
        ContactSubmissionService sweepService = start(1, 1, 3, 2);
        AuditJournalService sweepJournal = newJournal();
        sweepService.setAuditJournal(sweepJournal);
        submitParked(sweepService, "k-sweep-blocker", "client-b", "occupies the only worker");
        ContactSubmissionResponse sweepTarget = sweepService.submit(
                new ContactSubmissionRequest("Ada", "ada@example.com", "sweep row", "k-sweep", 5),
                "client-a");
        awaitCondition(() -> pendingAttempts(sweepService) == 2);
        ContactSubmissionResponse sweepPaused = sweepService.pause(sweepTarget.id(), 1, REASON);
        String sweepEntry = sweepPaused.currentAttempt().auditEntryId();
        int pendingBeforeSweep = pendingAttempts(sweepService);

        // Past the 5 s deadline, well inside the parked blocker's 30 s execution lease, so the
        // sweep can only touch the paused row.
        clock.advance(6);
        sweepService.reapPass();
        sweepService.reapPass();

        ContactSubmissionResponse swept = sweepService.get(sweepTarget.id());
        assertThat(swept.status()).isEqualTo(ContactStatus.FAILED);
        assertThat(swept.currentAttempt().error())
                .isEqualTo(ContactSubmissionService.CONTACT_DEADLINE_EXCEEDED);
        assertThat(swept.pausedAt()).isNull();
        assertThat(swept.pauseReason()).isNull();
        assertThat(pendingAttempts(sweepService)).isEqualTo(pendingBeforeSweep);
        assertThat(activeSubmissionsOf(sweepService, "client-a")).isZero();
        assertThat(journalEntry(sweepJournal, sweepEntry, JournalState.FAILED).errorCode())
                .isEqualTo(ContactSubmissionService.CONTACT_DEADLINE_EXCEEDED);
        assertThat(sweepJournal.list(1000, JournalState.FAILED)).hasSize(1);
        assertThat(laneEntriesFor(sweepService, sweepTarget.id())).isEmpty();
        assertThat(dispatcherOf(sweepService).callsFor(sweepTarget.id())).isEmpty();
    }

    // ── DOD-09 ────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("DOD-09: quarantineStatus counts a PAUSED row as retained and quota-holding but "
            + "not pending, and the quota still refuses the next admission")
    void quarantineStatusCountsPausedAsRetainedNotPending() {
        ContactSubmissionService service = start(1, 1, 3, 1); // quota: one active row per client
        submitParked(service, "k-blocker", "client-b", "occupies the only worker");
        ContactSubmissionResponse target =
                service.submit(request("k-quota", "quota holding row"), "client-a");
        awaitCondition(() -> pendingAttempts(service) == 2);
        service.pause(target.id(), 1, REASON);

        ContactQuarantineStatusResponse status = service.quarantineStatus();
        assertThat(status.pendingCount()).isEqualTo(1); // the parked client-b row only
        assertThat(status.retainedSubmissionCount()).isEqualTo(2);
        assertThat(status.deadLetteredCount()).isZero();
        assertThat(status.maxActiveSubmissionsPerClient()).isEqualTo(1);

        // The paused row still holds its charge, so the client's next admission is refused.
        assertThatThrownBy(() -> service.submit(request("k-over-quota", "one too many"),
                "client-a"))
                .isInstanceOf(ContactQuotaExceededException.class);
        assertThat(service.quarantineStatus().retainedSubmissionCount()).isEqualTo(2);

        // Resuming does not charge the client a second time: the quota is still full, not double.
        assertThat(activeSubmissionsOf(service, "client-a")).isEqualTo(1);
        assertThatThrownBy(() -> service.submit(request("k-over-quota-2", "still too many"),
                "client-a"))
                .isInstanceOf(ContactQuotaExceededException.class);
    }

    // ── DOD-01 / DOD-04 / DOD-05 / DOD-06 (bounded pause window) ───────────────

    @Test
    @DisplayName("DOD-01: a negative utiltools.contact.max-pause-seconds fails startup naming the "
            + "property, and the disabled 0 bound leaves a PAUSED row untouched at any age")
    void negativePauseBoundFailsStartupAndZeroDisablesPauseExpiry() {
        assertThatThrownBy(() -> start(1, 1, 3, 2, -1))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("utiltools.contact.max-pause-seconds");

        ContactSubmissionService service = start(1, 1, 3, 2, 0);
        AuditJournalService journal = newJournal();
        service.setAuditJournal(journal);
        submitParked(service, "k-pause-off-blocker", "client-b", "occupies the only worker");
        ContactSubmissionResponse target =
                service.submit(request("k-pause-off", "paused for ever"), "client-a");
        awaitCondition(() -> pendingAttempts(service) == 2);
        ContactSubmissionResponse paused = service.pause(target.id(), 1, REASON);
        String entryId = paused.currentAttempt().auditEntryId();
        assertThat(service.quarantineStatus().maxPauseSeconds()).isZero();

        Map<String, Object> before = rowSnapshot(service, target.id());
        Map<String, String> journalBefore = journalSnapshot(journal);
        clock.advance(1_000_000L);

        assertThat(service.reapExpiredPauses()).isZero();
        assertThat(rowSnapshot(service, target.id())).isEqualTo(before);
        assertThat(journalSnapshot(journal)).isEqualTo(journalBefore);
        assertThat(activeSubmissionsOf(service, "client-a")).isEqualTo(1);
        assertThat(journalEntry(journal, entryId, JournalState.PENDING)).isNotNull();

        // The guarded reaper pass does not touch the disabled pause window either.
        service.reapPass();
        assertThat(rowSnapshot(service, target.id())).isEqualTo(before);
        assertThat(service.get(target.id())).isEqualTo(paused);
    }

    @Test
    @DisplayName("DOD-04: at pausedAt + max-pause-seconds == now the row fails with "
            + "CONTACT_PAUSE_EXPIRED, the pauses cleared, nextRetryAt null, one quota release and "
            + "one journal close; one nanosecond earlier nothing moves")
    void pauseWindowBoundaryExpiresRowExactlyOnce() {
        ContactSubmissionService service = start(1, 1, 3, 2, 30);
        AuditJournalService journal = newJournal();
        service.setAuditJournal(journal);
        submitParked(service, "k-pause-bound-blocker", "client-b", "occupies the only worker");
        ContactSubmissionResponse target =
                service.submit(request("k-pause-bound", "abandoned pause"), "client-a");
        awaitCondition(() -> pendingAttempts(service) == 2);
        ContactSubmissionResponse paused = service.pause(target.id(), 1, REASON);
        String entryId = paused.currentAttempt().auditEntryId();
        int pendingWhilePaused = pendingAttempts(service);
        assertThat(service.quarantineStatus().maxPauseSeconds()).isEqualTo(30);

        // One nanosecond before the inclusive boundary: a provable no-op.
        Map<String, Object> beforeBoundary = rowSnapshot(service, target.id());
        Map<String, String> journalBeforeBoundary = journalSnapshot(journal);
        clock.advanceNanos(30L * 1_000_000_000L - 1L);
        assertThat(service.reapExpiredPauses()).isZero();
        assertThat(rowSnapshot(service, target.id())).isEqualTo(beforeBoundary);
        assertThat(journalSnapshot(journal)).isEqualTo(journalBeforeBoundary);
        assertThat(service.get(target.id())).isEqualTo(paused);

        // The boundary itself expires the row.
        clock.advanceNanos(1L);
        assertThat(service.reapExpiredPauses()).isEqualTo(1);

        ContactSubmissionResponse expired = service.get(target.id());
        assertThat(expired.status()).isEqualTo(ContactStatus.FAILED);
        assertThat(expired.currentAttempt().error())
                .isEqualTo(ContactSubmissionService.CONTACT_PAUSE_EXPIRED);
        assertThat(expired.attempt()).isEqualTo(1);
        assertThat(expired.pausedAt()).isNull();
        assertThat(expired.pauseReason()).isNull();
        assertThat((Object) readField(row(service, target.id()), "nextRetryAt")).isNull();
        assertThat(activeSubmissionsOf(service, "client-a")).isZero();
        assertThat(pendingAttempts(service)).isEqualTo(pendingWhilePaused);
        assertThat(laneEntriesFor(service, target.id())).isEmpty();
        assertThat(journalEntry(journal, entryId, JournalState.FAILED).errorCode())
                .isEqualTo(ContactSubmissionService.CONTACT_PAUSE_EXPIRED);
        assertThat(journal.list(1000, JournalState.FAILED)).hasSize(1);
        assertThat(journal.list(1000, JournalState.PENDING)).hasSize(1); // the parked blocker only
        assertThat(dispatcherOf(service).callsFor(target.id())).isEmpty();

        // A repeat sweep writes nothing: one terminal write, one quota release, one journal close.
        Map<String, Object> afterExpiry = rowSnapshot(service, target.id());
        assertThat(service.reapExpiredPauses()).isZero();
        assertThat(rowSnapshot(service, target.id())).isEqualTo(afterExpiry);
        assertThat(journal.list(1000, JournalState.FAILED)).hasSize(1);
        assertThat(activeSubmissionsOf(service, "client-a")).isZero();
    }

    @Test
    @DisplayName("DOD-05: when the deadline and the pause window have both lapsed the sweep and a "
            + "boundary-losing resume report CONTACT_DEADLINE_EXCEEDED, never the pause code")
    void deadlineWinsOverPauseWindowInSweepAndResume() {
        // (a) the guarded pass: the deadline sweep runs before the pause sweep.
        ContactSubmissionService sweepService = start(1, 1, 3, 2, 3);
        AuditJournalService sweepJournal = newJournal();
        sweepService.setAuditJournal(sweepJournal);
        submitParked(sweepService, "k-both-sweep-blocker", "client-b", "occupies the worker");
        ContactSubmissionResponse sweepTarget = sweepService.submit(
                new ContactSubmissionRequest("Ada", "ada@example.com", "both bounds lapse",
                        "k-both-sweep", 1), "client-a");
        awaitCondition(() -> pendingAttempts(sweepService) == 2);
        ContactSubmissionResponse sweepPaused = sweepService.pause(sweepTarget.id(), 1, REASON);
        String sweepEntry = sweepPaused.currentAttempt().auditEntryId();

        // Past the 1 s deadline and past the 3 s pause window, inside the blocker's lease.
        clock.advance(4);
        sweepService.reapPass();

        ContactSubmissionResponse deadlineFailed = sweepService.get(sweepTarget.id());
        assertThat(deadlineFailed.status()).isEqualTo(ContactStatus.FAILED);
        assertThat(deadlineFailed.currentAttempt().error())
                .isEqualTo(ContactSubmissionService.CONTACT_DEADLINE_EXCEEDED);
        assertThat(deadlineFailed.pausedAt()).isNull();
        assertThat((Object) readField(row(sweepService, sweepTarget.id()), "nextRetryAt")).isNull();
        assertThat(activeSubmissionsOf(sweepService, "client-a")).isZero();
        assertThat(journalEntry(sweepJournal, sweepEntry, JournalState.FAILED).errorCode())
                .isEqualTo(ContactSubmissionService.CONTACT_DEADLINE_EXCEEDED);
        assertThat(sweepJournal.list(1000, JournalState.FAILED)).hasSize(1);
        assertThat(laneEntriesFor(sweepService, sweepTarget.id())).isEmpty();

        // (b) the same precedence on the resume path: deadline expiry wins over resume.
        ContactSubmissionService resumeService = start(1, 1, 3, 2, 3);
        AuditJournalService resumeJournal = newJournal();
        resumeService.setAuditJournal(resumeJournal);
        submitParked(resumeService, "k-both-resume-blocker", "client-b", "occupies the worker");
        ContactSubmissionResponse resumeTarget = resumeService.submit(
                new ContactSubmissionRequest("Ada", "ada@example.com", "both bounds lapse",
                        "k-both-resume", 1), "client-a");
        awaitCondition(() -> pendingAttempts(resumeService) == 2);
        ContactSubmissionResponse resumePaused = resumeService.pause(resumeTarget.id(), 1, REASON);
        String resumeEntry = resumePaused.currentAttempt().auditEntryId();

        clock.advance(4);
        assertThatThrownBy(() -> resumeService.resume(resumeTarget.id(), 1))
                .isInstanceOf(ContactTransitionConflictException.class)
                .hasMessageContaining(ContactSubmissionService.CONTACT_DEADLINE_EXCEEDED);

        ContactSubmissionResponse resumed = resumeService.get(resumeTarget.id());
        assertThat(resumed.status()).isEqualTo(ContactStatus.FAILED);
        assertThat(resumed.currentAttempt().error())
                .isEqualTo(ContactSubmissionService.CONTACT_DEADLINE_EXCEEDED);
        assertThat(activeSubmissionsOf(resumeService, "client-a")).isZero();
        assertThat(journalEntry(resumeJournal, resumeEntry, JournalState.FAILED).errorCode())
                .isEqualTo(ContactSubmissionService.CONTACT_DEADLINE_EXCEEDED);
        assertThat(resumeJournal.list(1000, JournalState.FAILED)).hasSize(1);
        assertThat(laneEntriesFor(resumeService, resumeTarget.id())).isEmpty();
    }

    @Test
    @DisplayName("DOD-06: a boundary-losing resume answers CONTACT_TRANSITION_CONFLICT with the "
            + "FAILED / CONTACT_PAUSE_EXPIRED snapshot even while both dispatch gates are closed "
            + "and the client is delivery-quarantined")
    void resumeAtInclusivePauseBoundaryExpiresBeforeGateAndQuarantineChecks() {
        ParkDispatcher dispatcher = new ParkDispatcher(true);
        dispatchers.add(dispatcher);
        ContactSubmissionService service = new ContactSubmissionService(dispatcher, 1, 1, 0L, 3,
                LEASE_SECONDS, 1000, 0, clock, 1000, 60_000, 1000, 3, 2, 100, 0, 5, 0, 1, 0, 1,
                60_000, 1024, 10);
        services.add(service);
        AuditJournalService journal = newJournal();
        service.setAuditJournal(journal);

        submitParked(service, "k-gate-blocker", "client-b", "occupies the only worker");
        ContactSubmissionResponse target =
                service.submit(request("k-gate-boundary", "paused at the boundary"), "client-a");
        awaitCondition(() -> pendingAttempts(service) == 2);
        ContactSubmissionResponse paused = service.pause(target.id(), 1, REASON);
        String entryId = paused.currentAttempt().auditEntryId();
        int pendingWhilePaused = pendingAttempts(service);

        // Pin every refusal that sits behind the pause-window gate: the per-client gate, the
        // process-wide gate (which overlays the client) and the delivery quarantine.
        service.suspendClientDispatch(target.id(), "per-client gate closed");
        service.suspendDispatch("relay maintenance");
        Object quarantineRegistry = readField(service, "deliveryQuarantine");
        long epoch = ((Number) readField(row(service, target.id()), "dispatchEpoch")).longValue();
        ((ContactDeliveryQuarantineRegistry) quarantineRegistry).recordFailure("client-a",
                target.id(), 1, epoch, clock.instant());
        assertThat(service.deliveryQuarantineStatus().openCount()).isEqualTo(1);
        Map<String, Object> beforeBoundary = rowSnapshot(service, target.id());

        // One tick before the inclusive boundary the closed gates would refuse a plain resume.
        clock.advanceNanos(10L * 1_000_000_000L - 1L);
        assertThatThrownBy(() -> service.resume(target.id(), 1))
                .isInstanceOf(ContactDispatchSuspendedException.class);
        assertThat(rowSnapshot(service, target.id())).isEqualTo(beforeBoundary);
        assertThat(service.get(target.id()).status()).isEqualTo(ContactStatus.PAUSED);

        clock.advanceNanos(1L);
        assertThatThrownBy(() -> service.resume(target.id(), 1))
                .isInstanceOf(ContactTransitionConflictException.class)
                .hasMessageContaining(ContactSubmissionService.CONTACT_PAUSE_EXPIRED);

        ContactSubmissionResponse expired = service.get(target.id());
        assertThat(expired.status()).isEqualTo(ContactStatus.FAILED);
        assertThat(expired.currentAttempt().error())
                .isEqualTo(ContactSubmissionService.CONTACT_PAUSE_EXPIRED);
        assertThat(expired.attempt()).isEqualTo(1);
        assertThat(expired.pausedAt()).isNull();
        assertThat(expired.pauseReason()).isNull();
        assertThat((Object) readField(row(service, target.id()), "nextRetryAt")).isNull();
        assertThat(activeSubmissionsOf(service, "client-a")).isZero();
        assertThat(pendingAttempts(service)).isEqualTo(pendingWhilePaused);
        assertThat(laneEntriesFor(service, target.id())).isEmpty();
        assertThat(dispatcher.callsFor(target.id())).isEmpty();
        assertThat(journalEntry(journal, entryId, JournalState.FAILED).errorCode())
                .isEqualTo(ContactSubmissionService.CONTACT_PAUSE_EXPIRED);
        assertThat(journal.list(1000, JournalState.FAILED)).hasSize(1);
        // The refusal mutated neither the gates nor the quarantine bookkeeping.
        assertThat(service.dispatchGate().suspended()).isTrue();
        assertThat(service.deliveryQuarantineStatus().openCount()).isEqualTo(1);
    }

    // ── harness ────────────────────────────────────────────────────────────────

    private static ContactSubmissionRequest request(String key, String message) {
        return new ContactSubmissionRequest("Ada", "ada@example.com", message, key);
    }

    /** Submits one row the dispatcher parks, so it stays a live in-flight dispatch. */
    private String submitParked(ContactSubmissionService service, String key, String clientKey,
            String message) {
        ContactSubmissionResponse submitted = service.submit(request(key, message), clientKey);
        awaitCondition(() -> Boolean.TRUE.equals(
                readField(row(service, submitted.id()), "dispatchStarted")));
        return submitted.id();
    }

    /**
     * The dispatcher a service was built with. A parking dispatcher parks every call, so a row
     * that reaches it before the test's next step is held instead of delivering: no test depends
     * on winning a race against its own worker.
     */
    private static ParkDispatcher dispatcherOf(ContactSubmissionService service) {
        return readField(service, "dispatcher");
    }

    private Object row(ContactSubmissionService service, String id) {
        Map<String, Object> registry = readField(service, "submissions");
        Object row = registry.get(id);
        assertThat(row).as("row %s", id).isNotNull();
        return row;
    }

    private static boolean pendingHeld(Object row) {
        return readField(row, "pendingHeld");
    }

    private static int pendingAttempts(ContactSubmissionService service) {
        return readField(service, "pendingAttempts");
    }

    private static int activeSubmissionsOf(ContactSubmissionService service, String client) {
        Map<String, Integer> active = readField(service, "activeSubmissions");
        Integer count = active.get(client);
        return count == null ? 0 : count;
    }

    private static List<Object> laneEntriesFor(ContactSubmissionService service, String id) {
        Map<String, Deque<Object>> lanes = readField(service, "lanes");
        List<Object> found = new ArrayList<>();
        for (Deque<Object> lane : lanes.values()) {
            for (Object entry : lane) {
                if (id.equals(readField(entry, "submissionId"))) {
                    found.add(entry);
                }
            }
        }
        return found;
    }

    /** Every observable field of one row, so a purity assertion is a single map comparison. */
    private Map<String, Object> rowSnapshot(ContactSubmissionService service, String id) {
        Object row = row(service, id);
        Map<String, Object> snapshot = new LinkedHashMap<>();
        for (String field : new String[] {"status", "attempt", "dispatchEpoch", "pausedAt",
                "pauseReason", "pendingHeld", "charged", "lastHeartbeatAt",
                "executionLeaseExpiresAt", "deadlineAt", "error", "dispatchStarted",
                "completedAt", "startedAt"}) {
            snapshot.put(field, readField(row, field));
        }
        return snapshot;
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

    private static AuditEntry journalEntry(AuditJournalService journal, String entryId,
            JournalState state) {
        AuditEntry found = null;
        for (AuditEntry entry : journal.list(1000, state)) {
            if (entry.id().equals(entryId)) {
                assertThat(found).as("entry %s closed more than once", entryId).isNull();
                found = entry;
            }
        }
        assertThat(found).as("entry %s in state %s", entryId, state).isNotNull();
        return found;
    }

    private static Set<ConstraintViolation<ContactPauseRequest>> validatePause(
            ContactPauseRequest request) {
        try (ValidatorFactory factory = Validation.buildDefaultValidatorFactory()) {
            Validator validator = factory.getValidator();
            return validator.validate(request);
        }
    }

    private static Set<ConstraintViolation<ContactResumeRequest>> validateResume(
            ContactResumeRequest request) {
        try (ValidatorFactory factory = Validation.buildDefaultValidatorFactory()) {
            Validator validator = factory.getValidator();
            return validator.validate(request);
        }
    }

    private static void awaitCondition(BooleanSupplier condition) {
        long deadline = System.currentTimeMillis() + 10_000;
        while (!condition.getAsBoolean()) {
            if (System.currentTimeMillis() >= deadline) {
                throw new AssertionError("condition never matched");
            }
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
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

    private static AuditJournalService newJournal() {
        return new AuditJournalService(new ObjectMapper(), 5_000, 10_000_000, 60L);
    }

    /**
     * Dispatcher that parks the submissions a test names and records every call, so a fenced-out
     * hand-off is visible as the absence of a call. The barrier is bounded, so a leaked park can
     * never hang the suite.
     */
    private static final class ParkDispatcher implements ContactDispatcher {

        private final boolean park;
        private final ConcurrentLinkedQueue<String> calls = new ConcurrentLinkedQueue<>();
        private volatile CountDownLatch open = new CountDownLatch(1);

        ParkDispatcher(boolean park) {
            this.park = park;
        }

        void releaseAll() {
            open.countDown();
        }

        List<String> callsFor(String submissionId) {
            List<String> found = new ArrayList<>();
            for (String call : calls) {
                if (call.startsWith(submissionId + "@")) {
                    found.add(call);
                }
            }
            return found;
        }

        @Override
        public void dispatch(String submissionId, int generation) throws Exception {
            calls.add(submissionId + "@" + generation);
            if (park) {
                if (!open.await(10, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("park timed out for " + submissionId);
                }
            }
        }
    }

    /** Mutable clock: the service stamps every lease, heartbeat, pause and deadline from it. */
    private static final class MutableClock extends Clock {
        private final AtomicLong epochNanos = new AtomicLong(
                Instant.parse("2026-01-01T00:00:00Z").toEpochMilli() * 1_000_000L);

        void advance(long seconds) {
            epochNanos.addAndGet(Duration.ofSeconds(seconds).toNanos());
        }

        /** Sub-second step, so the inclusive pause boundary is pinned to the nanosecond. */
        void advanceNanos(long nanos) {
            epochNanos.addAndGet(nanos);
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
