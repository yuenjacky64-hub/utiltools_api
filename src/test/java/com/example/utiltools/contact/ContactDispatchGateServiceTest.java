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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Service-level tests for the process-wide contact dispatch admission gate (REQ-01..REQ-04): plain
 * JUnit 5 + AssertJ, no Spring context, a mutable clock and a controllable dispatcher.
 *
 * <p>They prove the four behaviours the gate contract rests on: a due automatic retry is deferred
 * without consuming an attempt and runs after resume (DOD-04); deadline expiry and lease reaping
 * keep working while the gate is active and neither gate move rewrites a submission row (DOD-05);
 * already-admitted {@code QUEUED}/{@code DISPATCHING} attempts keep dispatching, heartbeating and
 * cancelling while the gate is active (DOD-06); and a gate refusal plus every gate move writes no
 * audit journal row (DOD-08 / INV-G2).</p>
 */
class ContactDispatchGateServiceTest {

    private static final int LEASE_SECONDS = 30;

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
     * DOD-04 / REQ-03: the gate defers a due automatic retry - the row stays {@code FAILED} with
     * {@code attempt} and {@code maxAttempts} unchanged, its {@code nextRetryAt} moves one backoff
     * slot on so the scanner cannot spin, no {@code CONTACT_SUBMIT} entry is opened or closed, and
     * after resume the row is admitted at that pushed slot.
     */
    @Test
    @DisplayName("REQ-03/DOD-04: a due automatic retry is deferred while the gate is active and runs at its slot after resume")
    void suspendedGateDefersDueAutomaticRetryWithoutConsumingAnAttempt() {
        startGateService(1, 4, 3, 2, 8, 20); // 3 attempts, backoff base 2s, cap 8s
        AuditJournalService journal = newJournal();
        service.setAuditJournal(journal);
        dispatcher.failGenerations.add(1);

        Instant t0 = clock.instant();
        ContactSubmissionResponse submitted = service.submit(request(null, "auto retry deferred"));
        ContactSubmissionResponse failed = pollUntil(submitted.id(), ContactStatus.FAILED);
        assertThat(failed.attempt()).isEqualTo(1);
        assertThat(failed.currentAttempt().nextRetryAt()).isEqualTo(t0.plusSeconds(2));
        assertThat(journal.size()).isEqualTo(1);

        // The operator closes the gate before the first backoff slot comes due.
        ContactDispatchGateResponse suspended = service.suspendDispatch("delivery seam failing");
        assertThat(suspended.suspended()).isTrue();

        clock.advance(2L); // the slot at t0 + 2s is now due
        assertThat(service.retryDueSubmissions(clock.instant())).isZero();

        ContactSubmissionResponse deferred = service.get(submitted.id());
        assertThat(deferred.status()).isEqualTo(ContactStatus.FAILED);
        assertThat(deferred.attempt()).isEqualTo(1);
        assertThat(deferred.maxAttempts()).isEqualTo(3);
        assertThat(deferred.currentAttempt().error())
                .isEqualTo(ContactSubmissionService.CONTACT_DISPATCH_FAILED);
        // Only the schedule moved: one backoff slot on, so the scanner does not spin.
        assertThat(deferred.currentAttempt().nextRetryAt()).isEqualTo(t0.plusSeconds(4));
        assertThat(dispatcher.calls()).containsExactly(1);
        // The deferral opened and closed nothing (INV-G2).
        assertThat(journal.size()).isEqualTo(1);
        assertThat(journal.list(10, JournalState.PENDING)).isEmpty();
        assertThat(journal.list(10, JournalState.FAILED)).hasSize(1);

        // A scan before the pushed slot admits nothing either.
        assertThat(service.retryDueSubmissions(clock.instant())).isZero();
        assertThat(journal.size()).isEqualTo(1);

        // At the pushed slot, resume: the deferred row is admitted as attempt+1, then delivers.
        clock.advance(2L); // now == t0 + 4s == the pushed slot
        dispatcher.holdAll = true; // hold the admitted attempt so the pre-dispatch shape is visible
        assertThat(service.resumeDispatch(suspended.suspensionId()).suspended()).isFalse();
        assertThat(service.retryDueSubmissions(clock.instant())).isEqualTo(1);

        // The admitted row is attempt+1 with a fresh open attempt: one journal entry is now open.
        ContactSubmissionResponse admitted = service.get(submitted.id());
        assertThat(admitted.attempt()).isEqualTo(2);
        assertThat(admitted.maxAttempts()).isEqualTo(3);
        assertThat(admitted.status()).isIn(ContactStatus.QUEUED, ContactStatus.DISPATCHING);
        assertThat(journal.size()).isEqualTo(2);
        assertThat(journal.list(10, JournalState.PENDING)).hasSize(1);

        dispatcher.holdAll = false;
        dispatcher.release();
        ContactSubmissionResponse delivered = pollUntil(submitted.id(), ContactStatus.DELIVERED);
        assertThat(delivered.attempt()).isEqualTo(2);
        assertThat(delivered.maxAttempts()).isEqualTo(3);
        assertThat(dispatcher.calls()).containsExactly(1, 2);
        assertThat(journal.size()).isEqualTo(2);
        assertThat(journal.list(10, JournalState.SUCCEEDED)).hasSize(1);
    }

    /**
     * DOD-05 / REQ-03: the sweeps keep running while the gate is active - a row past its frozen
     * deadline still fails as {@code CONTACT_DEADLINE_EXCEEDED} and a lapsed lease is still reaped
     * as {@code CONTACT_DELIVERY_LEASE_EXPIRED} - while neither suspend nor resume rewrites any
     * submission row.
     */
    @Test
    @DisplayName("REQ-03/DOD-05: deadline expiry and lease reaping continue while the gate is active")
    void deadlineSweepAndLeaseReapingContinueWhileSuspended() {
        startGateService(2, 4, 3, 2, 8, 20);
        dispatcher.holdAll = true;

        ContactSubmissionResponse expiring = service.submit(new ContactSubmissionRequest(
                "Ada", "ada@example.com", "past its deadline", null, 5));
        ContactSubmissionResponse leased = service.submit(new ContactSubmissionRequest(
                "Ada", "ada@example.com", "past its lease", null, 3600));
        awaitCondition(() -> dispatcher.dispatchOrder().size() == 2);
        assertThat(service.get(expiring.id()).status()).isEqualTo(ContactStatus.DISPATCHING);
        assertThat(service.get(leased.id()).status()).isEqualTo(ContactStatus.DISPATCHING);

        Map<String, String> beforeSuspend = submissionRowSnapshot();
        ContactDispatchGateResponse suspended = service.suspendDispatch("deadline seam failing");
        assertThat(suspended.suspended()).isTrue();
        assertThat(submissionRowSnapshot()).isEqualTo(beforeSuspend); // suspend rewrote no row

        Map<String, String> beforeResume = submissionRowSnapshot();
        assertThat(service.resumeDispatch(suspended.suspensionId()).suspended()).isFalse();
        assertThat(submissionRowSnapshot()).isEqualTo(beforeResume); // resume rewrote no row

        // Close the gate again and let both bounds lapse while it stays shut.
        assertThat(service.suspendDispatch("still failing").suspended()).isTrue();
        clock.advance(LEASE_SECONDS + 1L);

        assertThat(service.reapExpiredDeadlines()).isEqualTo(1);
        ContactSubmissionResponse deadlineFailed = service.get(expiring.id());
        assertThat(deadlineFailed.status()).isEqualTo(ContactStatus.FAILED);
        assertThat(deadlineFailed.currentAttempt().error())
                .isEqualTo(ContactSubmissionService.CONTACT_DEADLINE_EXCEEDED);
        assertThat(deadlineFailed.currentAttempt().nextRetryAt()).isNull();

        assertThat(service.reapStaleDispatching()).isEqualTo(1);
        ContactSubmissionResponse leaseFailed = service.get(leased.id());
        assertThat(leaseFailed.status()).isEqualTo(ContactStatus.FAILED);
        assertThat(leaseFailed.currentAttempt().error())
                .isEqualTo(ContactSubmissionService.CONTACT_DELIVERY_LEASE_EXPIRED);

        // Neither sweep moved the gate itself.
        assertThat(service.dispatchGate().suspended()).isTrue();
    }

    /**
     * DOD-06 / REQ-04: an admission that committed before the suspend is unaffected - the
     * {@code DISPATCHING} attempt keeps heartbeating and dispatching to completion and the
     * admitted-once {@code QUEUED} attempt is still cancellable, all while the gate is closed.
     */
    @Test
    @DisplayName("REQ-04/DOD-06: admitted attempts keep dispatching, heartbeating and cancelling while the gate is active")
    void inFlightAndQueuedAttemptsAreUnaffectedBySuspendAndResume() {
        startGateService(1, 4, 3, 2, 8, 20); // one worker: the second admission waits in its lane
        dispatcher.holdAll = true;

        ContactSubmissionResponse inFlight =
                service.submit(request("k-flight", "in flight"), "client-a");
        awaitCondition(() -> dispatcher.dispatchOrder().contains(inFlight.id() + "@1"));
        ContactSubmissionResponse waiting =
                service.submit(request("k-wait", "waiting"), "client-b");
        assertThat(service.get(waiting.id()).status()).isEqualTo(ContactStatus.DISPATCHING);

        // The transient pre-dispatch QUEUED shape is admitted state too, so it is carried through
        // both gate moves unchanged (the same white-box shape the redrive tests use).
        setField(rowOf(waiting.id()), "status", ContactStatus.QUEUED);

        Map<String, String> beforeSuspend = submissionRowSnapshot();
        ContactDispatchGateResponse suspended = service.suspendDispatch("delivery seam failing");
        assertThat(submissionRowSnapshot()).isEqualTo(beforeSuspend);

        // 1. The in-flight attempt still heartbeats while the gate is closed.
        clock.advance(1L);
        ContactSubmissionResponse renewed = service.heartbeat(inFlight.id(), 1);
        assertThat(renewed.status()).isEqualTo(ContactStatus.DISPATCHING);
        assertThat(renewed.currentAttempt().lastHeartbeatAt()).isEqualTo(clock.instant());

        // 2. The admitted QUEUED attempt is still cancellable while the gate is closed.
        assertThat(service.cancel(waiting.id()).status()).isEqualTo(ContactStatus.CANCELLED);
        assertThat(activeSubmissionsOf("client-b")).isZero();
        assertThat(service.dispatchGate().suspended()).isTrue();

        // 3. The in-flight attempt keeps dispatching to completion while the gate is closed.
        dispatcher.holdAll = false;
        dispatcher.release();
        ContactSubmissionResponse delivered = pollUntil(inFlight.id(), ContactStatus.DELIVERED);
        assertThat(delivered.attempt()).isEqualTo(1);
        assertThat(service.dispatchGate().suspended()).isTrue();

        // 4. Resume rewrites no row either, and drops the token.
        Map<String, String> beforeResume = submissionRowSnapshot();
        assertThat(service.resumeDispatch(suspended.suspensionId()).suspended()).isFalse();
        assertThat(submissionRowSnapshot()).isEqualTo(beforeResume);
        assertThat(service.dispatchGate())
                .isEqualTo(new ContactDispatchGateResponse(false, null, null, null));
    }

    /**
     * DOD-08 / REQ-02 / REQ-04: a gate refusal opens and closes nothing - no {@code CONTACT_SUBMIT}
     * row is written by a refused submit, retry, redrive or automatic retry - and neither suspend,
     * resume nor GET writes a journal row (INV-G2), with every refused move leaving the gate
     * snapshot and every submission row unchanged.
     */
    @Test
    @DisplayName("REQ-02/DOD-08: gate refusals and gate moves write no audit journal row")
    void gateRefusalAndGateMovesJournalNothing() {
        startGateService(1, 4, 3, 1, 8, 20); // base 1s backoff, 3 attempts, 3 redrives
        AuditJournalService journal = newJournal();
        service.setAuditJournal(journal);

        // Row A: driven through its whole budget to DEAD_LETTERED (redrive would be legal).
        dispatcher.failGenerations.addAll(Set.of(1, 2, 3));
        ContactSubmissionResponse quarantined =
                service.submit(request("k-quarantined", "quarantined"));
        pollUntil(quarantined.id(), ContactStatus.FAILED);
        clock.advance(1L); // first automatic-retry slot
        assertThat(service.retryDueSubmissions(clock.instant())).isEqualTo(1);
        pollUntil(quarantined.id(), ContactStatus.FAILED);
        clock.advance(2L); // second, doubled slot
        assertThat(service.retryDueSubmissions(clock.instant())).isEqualTo(1);
        ContactSubmissionResponse deadLettered =
                pollUntil(quarantined.id(), ContactStatus.DEAD_LETTERED);
        assertThat(deadLettered.attempt()).isEqualTo(3);

        // Row B: one failed attempt, so a manual retry and a due automatic retry are both legal.
        dispatcher.failGenerations.add(4);
        ContactSubmissionResponse retryable = service.submit(request("k-retryable", "retryable"));
        ContactSubmissionResponse failed = pollUntil(retryable.id(), ContactStatus.FAILED);
        assertThat(failed.attempt()).isEqualTo(1);

        int journalRowsBeforeGate = journal.size();
        assertThat(journalRowsBeforeGate).isEqualTo(4); // 3 quarantined attempts + 1 retryable
        assertThat(journal.list(10, JournalState.PENDING)).isEmpty();

        ContactDispatchGateResponse suspended = service.suspendDispatch("delivery seam failing");
        Instant suspendedAt = suspended.suspendedAt();
        Map<String, String> rowsBefore = submissionRowSnapshot();
        assertThat(journal.size()).isEqualTo(journalRowsBeforeGate);

        // 1. A new submission is refused and leaves no row, no mapping and no journal entry.
        assertThatThrownBy(() -> service.submit(request("k-refused", "refused"), "client-a"))
                .isInstanceOf(ContactDispatchSuspendedException.class)
                .satisfies(ex -> assertThat(((ContactDispatchSuspendedException) ex).suspendedAt())
                        .isEqualTo(suspendedAt));
        assertThat(submissionRegistry()).hasSize(2);
        assertThat(idempotencyIndex()).containsOnlyKeys("k-quarantined", "k-retryable");
        assertThat((Object) readField(service, "pendingAttempts")).isEqualTo(0);
        assertThat(journal.size()).isEqualTo(journalRowsBeforeGate);

        // 2. A manual retry is refused: no attempt, no lease, no journal entry.
        assertThatThrownBy(() -> service.retry(retryable.id()))
                .isInstanceOf(ContactDispatchSuspendedException.class);
        assertThat(submissionRowSnapshot()).isEqualTo(rowsBefore);
        assertThat(journal.size()).isEqualTo(journalRowsBeforeGate);

        // 3. A redrive is refused: the quarantine keeps its attempt, maxAttempts and redrives.
        assertThatThrownBy(() -> service.redrive(quarantined.id()))
                .isInstanceOf(ContactDispatchSuspendedException.class);
        assertThat(submissionRowSnapshot()).isEqualTo(rowsBefore);
        assertThat(service.get(quarantined.id()).maxAttempts()).isEqualTo(3);
        assertThat(journal.size()).isEqualTo(journalRowsBeforeGate);

        // 4. The due automatic retry is deferred, not journaled.
        clock.advance(2L);
        assertThat(service.retryDueSubmissions(clock.instant())).isZero();
        assertThat(service.get(retryable.id()).attempt()).isEqualTo(1);
        assertThat(service.get(retryable.id()).status()).isEqualTo(ContactStatus.FAILED);
        assertThat(journal.size()).isEqualTo(journalRowsBeforeGate);

        // 5. GET writes nothing, and a refused gate move changes neither the gate nor the journal.
        assertThat(service.dispatchGate().suspended()).isTrue();
        assertThat(journal.size()).isEqualTo(journalRowsBeforeGate);
        assertThatThrownBy(() -> service.suspendDispatch("second reason"))
                .isInstanceOf(ContactDispatchGateConflictException.class);
        assertThatThrownBy(() -> service.resumeDispatch("stale-token"))
                .isInstanceOf(ContactDispatchGateConflictException.class);
        assertThat(journal.size()).isEqualTo(journalRowsBeforeGate);
        assertThat(service.dispatchGate().suspended()).isTrue();
        assertThat(service.dispatchGate().suspendedAt()).isEqualTo(suspendedAt);

        // 6. A successful resume writes nothing, and a resume of the released gate conflicts.
        assertThat(service.resumeDispatch(suspended.suspensionId()).suspended()).isFalse();
        assertThat(journal.size()).isEqualTo(journalRowsBeforeGate);
        assertThat(journal.list(10, JournalState.PENDING)).isEmpty();
        assertThatThrownBy(() -> service.resumeDispatch(suspended.suspensionId()))
                .isInstanceOf(ContactDispatchGateConflictException.class);
        assertThat(journal.size()).isEqualTo(journalRowsBeforeGate);
    }

    /**
     * DOD-02 / REQ-01 / REQ-02 / REQ-05: one per-client gate opens through a selector submission
     * and retires only for its exact token, two clients hold independent gates, a per-client gate
     * cannot open under the process-wide gate while a process-wide suspend overlays it and its
     * resume leaves it intact - and every refusal (duplicate suspend, unknown selector, stale
     * token, resume of a retired token, resume with no gate) leaves the gate map and every
     * submission row byte-identical, with no journal entry and no normalized client key in any
     * response or conflict.
     */
    @Test
    @DisplayName("REQ-01/REQ-02/REQ-05/DOD-02: the per-client gate lifecycle, independent clients, global overlay and every refusal leave state byte-identical")
    void perClientGateLifecycleAndRefusalsLeaveStateByteIdentical() {
        startGateServiceWithClientGateCapacity(3);
        AuditJournalService journal = newJournal();
        service.setAuditJournal(journal);

        ContactSubmissionResponse alphaRow = deliveredRow("k-alpha", "client-alpha");
        ContactSubmissionResponse betaRow = deliveredRow("k-beta", "client-beta");
        int journalRows = journal.size();
        Map<String, String> rows = submissionRowSnapshot();
        assertThat(service.clientDispatchGates()).isEmpty();
        assertThat(clientGateMap()).isEmpty();

        // -- 1. A suspend resolves the selector to its normalized client under registryLock and
        //       hands out an opaque token; nothing about the client key reaches the snapshot.
        Instant openedAt = clock.instant();
        String alphaReason = "noisy sender flooding the delivery seam";
        ContactClientDispatchGateResponse alpha =
                service.suspendClientDispatch(alphaRow.id(), alphaReason);
        assertThat(alpha.suspended()).isTrue();
        assertThat(alpha.submissionId()).isEqualTo(alphaRow.id());
        assertThat(alpha.suspendedAt()).isEqualTo(openedAt);
        assertThat(alpha.reason()).isEqualTo(alphaReason);
        assertThat(alpha.suspensionId()).isNotBlank()
                .hasSizeLessThanOrEqualTo(ContactSubmissionService.MAX_DISPATCH_SUSPENSION_ID_LENGTH)
                .doesNotContain("client-alpha");
        assertThat(alpha.toString()).doesNotContain("client-alpha");
        assertThat(service.clientDispatchGates()).containsExactly(alpha);
        assertThat(service.clientDispatchGates().toString())
                .doesNotContain("client-alpha", "client-beta");
        // A gate move rewrites no submission row, opens no journal entry and charges no quota.
        assertThat(submissionRowSnapshot()).isEqualTo(rows);
        assertThat(activeSubmissionsOf("client-alpha")).isZero();
        assertThat(journal.size()).isEqualTo(journalRows);

        // -- 2. The other client keeps its own independent gate.
        clock.advance(5L);
        ContactClientDispatchGateResponse beta =
                service.suspendClientDispatch(betaRow.id(), "second noisy sender");
        assertThat(beta.suspended()).isTrue();
        assertThat(beta.suspendedAt()).isEqualTo(clock.instant());
        assertThat(beta.suspensionId()).isNotEqualTo(alpha.suspensionId());
        assertThat(service.clientDispatchGates()).containsExactly(alpha, beta);
        assertThat(clientGateMap()).containsOnlyKeys("client-alpha", "client-beta");
        assertThat(submissionRowSnapshot()).isEqualTo(rows);
        assertThat(journal.size()).isEqualTo(journalRows);

        // -- 3. Duplicate suspend: single-winner refusal, the live gate untouched.
        Map<String, Object> gatesAtRefusal = clientGateMap();
        assertThatThrownBy(() -> service.suspendClientDispatch(alphaRow.id(), "duplicate suspend"))
                .isInstanceOf(ContactDispatchGateConflictException.class)
                .satisfies(ex -> {
                    ContactDispatchGateConflictException conflict =
                            (ContactDispatchGateConflictException) ex;
                    assertThat(conflict.kind())
                            .isEqualTo(ContactDispatchGateConflictException.Kind.ALREADY_SUSPENDED);
                    assertThat(conflict.suspendedAt()).isEqualTo(alpha.suspendedAt());
                    assertThat(conflict.getMessage()).doesNotContain("client-alpha");
                });
        assertThat(clientGateMap()).isEqualTo(gatesAtRefusal);
        assertThat(submissionRowSnapshot()).isEqualTo(rows);
        assertThat(journal.size()).isEqualTo(journalRows);

        // -- 4. An unknown selector answers 404 and changes nothing.
        assertThatThrownBy(() -> service.suspendClientDispatch("no-such-submission", "unknown selector"))
                .isInstanceOf(ContactSubmissionNotFoundException.class);
        assertThat(clientGateMap()).isEqualTo(gatesAtRefusal);
        assertThat(journal.size()).isEqualTo(journalRows);

        // -- 5. A stale token cannot release a live gate.
        assertThatThrownBy(() -> service.resumeClientDispatch("stale-token"))
                .isInstanceOf(ContactDispatchGateConflictException.class)
                .satisfies(ex -> {
                    ContactDispatchGateConflictException conflict =
                            (ContactDispatchGateConflictException) ex;
                    assertThat(conflict.kind())
                            .isEqualTo(ContactDispatchGateConflictException.Kind.TOKEN_MISMATCH);
                    assertThat(conflict.suspendedAt()).isNull();
                });
        assertThat(clientGateMap()).isEqualTo(gatesAtRefusal);
        assertThat(submissionRowSnapshot()).isEqualTo(rows);
        assertThat(journal.size()).isEqualTo(journalRows);

        // -- 6. The exact token retires exactly its own gate and is echoed once.
        ContactClientDispatchGateResponse retiredAlpha =
                service.resumeClientDispatch(alpha.suspensionId());
        assertThat(retiredAlpha.suspended()).isFalse();
        assertThat(retiredAlpha.suspensionId()).isEqualTo(alpha.suspensionId());
        assertThat(retiredAlpha.submissionId()).isEqualTo(alphaRow.id());
        assertThat(retiredAlpha.suspendedAt()).isEqualTo(alpha.suspendedAt());
        assertThat(retiredAlpha.reason()).isEqualTo(alphaReason);
        assertThat(service.clientDispatchGates()).containsExactly(beta);
        assertThat(clientGateMap()).containsOnlyKeys("client-beta");
        assertThat(journal.size()).isEqualTo(journalRows);

        // A late replay of the retired token cannot release the other client's gate.
        assertThatThrownBy(() -> service.resumeClientDispatch(alpha.suspensionId()))
                .isInstanceOf(ContactDispatchGateConflictException.class)
                .satisfies(ex -> assertThat(((ContactDispatchGateConflictException) ex).kind())
                        .isEqualTo(ContactDispatchGateConflictException.Kind.TOKEN_MISMATCH));
        assertThat(service.clientDispatchGates()).containsExactly(beta);
        assertThat(clientGateMap()).containsOnlyKeys("client-beta");
        assertThat(submissionRowSnapshot()).isEqualTo(rows);

        // -- 7. The last gate retires too; a resume with no gate is NOT_SUSPENDED.
        assertThat(service.resumeClientDispatch(beta.suspensionId()).suspended()).isFalse();
        assertThat(service.clientDispatchGates()).isEmpty();
        assertThat(clientGateMap()).isEmpty();
        assertThatThrownBy(() -> service.resumeClientDispatch(beta.suspensionId()))
                .isInstanceOf(ContactDispatchGateConflictException.class)
                .satisfies(ex -> {
                    ContactDispatchGateConflictException conflict =
                            (ContactDispatchGateConflictException) ex;
                    assertThat(conflict.kind())
                            .isEqualTo(ContactDispatchGateConflictException.Kind.NOT_SUSPENDED);
                    assertThat(conflict.suspendedAt()).isNull();
                });
        assertThat(clientGateMap()).isEmpty();
        assertThat(submissionRowSnapshot()).isEqualTo(rows);
        assertThat(journal.size()).isEqualTo(journalRows);

        // -- 8. Global overlay: no per-client gate opens under the process-wide gate, and the
        //       process-wide resume leaves the existing per-client gate intact.
        ContactClientDispatchGateResponse alphaAgain =
                service.suspendClientDispatch(alphaRow.id(), "alpha again");
        ContactDispatchGateResponse global = service.suspendDispatch("delivery seam failing");
        assertThat(global.suspended()).isTrue();
        Map<String, Object> gatesUnderGlobal = clientGateMap();
        assertThat(gatesUnderGlobal).containsOnlyKeys("client-alpha");
        assertThatThrownBy(() -> service.suspendClientDispatch(betaRow.id(), "under the global gate"))
                .isInstanceOf(ContactDispatchGateConflictException.class)
                .satisfies(ex -> {
                    ContactDispatchGateConflictException conflict =
                            (ContactDispatchGateConflictException) ex;
                    assertThat(conflict.kind()).isEqualTo(
                            ContactDispatchGateConflictException.Kind.PROCESS_WIDE_GATE_ACTIVE);
                    assertThat(conflict.suspendedAt()).isEqualTo(global.suspendedAt());
                    assertThat(conflict.getMessage()).doesNotContain("client-beta");
                });
        assertThat(clientGateMap()).isEqualTo(gatesUnderGlobal);
        assertThat(submissionRowSnapshot()).isEqualTo(rows);
        assertThat(journal.size()).isEqualTo(journalRows);

        assertThat(service.resumeDispatch(global.suspensionId()).suspended()).isFalse();
        assertThat(service.dispatchGate().suspended()).isFalse();
        assertThat(service.clientDispatchGates()).containsExactly(alphaAgain);
        assertThat(clientGateMap()).containsOnlyKeys("client-alpha");
        assertThat(submissionRowSnapshot()).isEqualTo(rows);
        assertThat(journal.size()).isEqualTo(journalRows);
    }

    /**
     * DOD-06 / REQ-05: {@code utiltools.contact.max-client-dispatch-gates} bounds the per-client
     * gate map - at the bound a new gate is refused with 409 kind
     * {@code CLIENT_GATE_CAPACITY_EXCEEDED} and no live gate is evicted, the refused client keeps
     * admitting, and resuming one gate frees exactly one slot. A non-positive bound fails
     * construction, mirroring the startup property validation.
     */
    @Test
    @DisplayName("REQ-05/DOD-06: a full per-client gate map refuses without eviction and a non-positive bound fails construction")
    void clientGateCapacityRefusesWithoutEvictionAndInvalidBoundFailsStartup() {
        startGateServiceWithClientGateCapacity(2);
        ContactSubmissionResponse alphaRow = deliveredRow("k-alpha", "client-alpha");
        ContactSubmissionResponse betaRow = deliveredRow("k-beta", "client-beta");
        ContactSubmissionResponse gammaRow = deliveredRow("k-gamma", "client-gamma");

        ContactClientDispatchGateResponse alpha =
                service.suspendClientDispatch(alphaRow.id(), "first noisy sender");
        ContactClientDispatchGateResponse beta =
                service.suspendClientDispatch(betaRow.id(), "second noisy sender");
        Map<String, Object> gatesAtBound = clientGateMap();
        Map<String, String> rowsAtBound = submissionRowSnapshot();
        assertThat(gatesAtBound).hasSize(2);

        // The bounded map refuses the third gate instead of evicting a live one.
        assertThatThrownBy(() -> service.suspendClientDispatch(gammaRow.id(), "third noisy sender"))
                .isInstanceOf(ContactDispatchGateConflictException.class)
                .satisfies(ex -> {
                    ContactDispatchGateConflictException conflict =
                            (ContactDispatchGateConflictException) ex;
                    assertThat(conflict.kind()).isEqualTo(
                            ContactDispatchGateConflictException.Kind.CLIENT_GATE_CAPACITY_EXCEEDED);
                    assertThat(conflict.suspendedAt()).isNull();
                    assertThat(conflict.getMessage()).contains("max-client-dispatch-gates=2")
                            .doesNotContain("client-alpha", "client-beta", "client-gamma");
                });
        assertThat(clientGateMap()).isEqualTo(gatesAtBound);
        assertThat(service.clientDispatchGates()).containsExactly(alpha, beta);
        assertThat(submissionRowSnapshot()).isEqualTo(rowsAtBound);

        // The refused client was never gated and no gate was evicted: it still admits.
        ContactSubmissionResponse admitted = service.submit(
                request("k-gamma-2", "still admitted"), "client-gamma");
        assertThat(pollUntil(admitted.id(), ContactStatus.DELIVERED).id()).isEqualTo(admitted.id());
        assertThat(service.clientDispatchGates()).containsExactly(alpha, beta);

        // Resuming one gate frees exactly one slot, so the refused client's gate then opens.
        assertThat(service.resumeClientDispatch(alpha.suspensionId()).suspended()).isFalse();
        ContactClientDispatchGateResponse gamma =
                service.suspendClientDispatch(gammaRow.id(), "third noisy sender");
        assertThat(gamma.suspended()).isTrue();
        assertThat(service.clientDispatchGates()).containsExactly(beta, gamma);
        assertThat(clientGateMap()).containsOnlyKeys("client-beta", "client-gamma");

        // A non-positive bound fails construction like every other startup property validation.
        for (int invalidBound : new int[] {0, -3}) {
            assertThatThrownBy(() -> new ContactSubmissionService(new GateDispatcher(), 1, 4, 0L,
                    3, LEASE_SECONDS, 1000, 0, clock, 1000, 60_000, 1000, 3, 20,
                    ContactSubmissionService.DEFAULT_PURGE_TOMBSTONE_CAPACITY, 0, invalidBound))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("max-client-dispatch-gates");
        }
    }

    // ---------------------------------------------------------------------
    //  Harness
    // ---------------------------------------------------------------------

    /** startGateService plus an explicit per-client gate capacity (REQ-05). */
    private ContactSubmissionService startGateServiceWithClientGateCapacity(int maxClientGates) {
        dispatcher = new GateDispatcher();
        service = new ContactSubmissionService(dispatcher, 2, 16, 0L, 3, LEASE_SECONDS, 1000, 0,
                clock, 1000, 60_000, 1000, 3, 20,
                ContactSubmissionService.DEFAULT_PURGE_TOMBSTONE_CAPACITY, 0, maxClientGates);
        return service;
    }

    /** A delivered row owned by {@code clientKey}: the selector one client's gate opens through. */
    private ContactSubmissionResponse deliveredRow(String key, String clientKey) {
        ContactSubmissionResponse submitted =
                service.submit(request(key, "gate selector " + key), clientKey);
        return pollUntil(submitted.id(), ContactStatus.DELIVERED);
    }

    /** The live per-client gate map (normalized key -> gate), copied for byte-identity checks. */
    private Map<String, Object> clientGateMap() {
        Map<String, Object> live = readField(service, "clientDispatchSuspensions");
        return new LinkedHashMap<>(live);
    }

    private ContactSubmissionService startGateService(int workerCount, int queueCapacity,
            int maxAttempts, int baseSeconds, int capSeconds, int maxActive) {
        dispatcher = new GateDispatcher();
        service = new ContactSubmissionService(dispatcher, workerCount, queueCapacity, 0L,
                maxAttempts, LEASE_SECONDS, 1000, 0, clock, baseSeconds * 1000, capSeconds * 1000,
                1000, 3, maxActive);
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

    /** The live {@code submissions} registry, seen as raw rows so a test can compare them. */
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

    private Object rowOf(String id) {
        return submissionRegistry().get(id);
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

    /** White-box write used only to reach the transient pre-dispatch QUEUED shape. */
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

    /** Dispatcher that can hold every attempt (interrupt-responsive) and fail chosen generations. */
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
