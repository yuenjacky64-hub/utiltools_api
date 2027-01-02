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
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Admission-path contract for the per-client pending-admission budget
 * ({@code utiltools.contact.max-pending-submissions-per-client}) — REQ-03, REQ-04, REQ-05 /
 * DOD-05, DOD-06, DOD-08.
 *
 * <p>The gate dispatcher parks every attempt inside {@code dispatch(...)} until the test releases
 * it, so a row keeps the pending slot it took at admission for as long as the assertions need.
 * "Refuses atomically" is asserted as a full row-and-service snapshot comparison: status,
 * {@code attempt}, {@code maxAttempts}, {@code redrives}, {@code nextRetryAt}, {@code deadlineAt},
 * {@code deadlineExtensions}, {@code pausedAt}/{@code pauseReason}, {@code dispatchEpoch},
 * {@code pendingHeld}/{@code charged}, the lane ring and the deadline-extension log are all
 * byte-identical across a refused admission.</p>
 */
class ContactPendingBudgetAdmissionPathTest {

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
     * DOD-05 / REQ-03: manual retry, redrive, resume and deadline extension each refuse at the
     * per-client pending cap without mutating a single field, and each succeeds immediately after
     * one pending slot is released.
     */
    @Test
    @DisplayName("DOD-05: retry, redrive, resume and deadline extension refuse atomically at the pending cap")
    void manualAdmissionPathsRefuseAtomicallyAtPendingLimitAndSucceedAfterRelease() {
        manualRetryRefusesAtPendingCap();
        redriveRefusesAtPendingCap();
        resumeRefusesAtPendingCap();
        deadlineExtensionRefusesAtPendingCap();
    }

    /**
     * DOD-06 / REQ-04: pausing a pre-dispatch row releases exactly one pending slot while the
     * per-client quota charge and the open journal entry survive, and a budget-refused resume
     * restores the exact prior {@code PAUSED} snapshot.
     */
    @Test
    @DisplayName("DOD-06: pause releases one pending slot and a refused resume restores the PAUSED snapshot")
    void pauseReleasesPendingBudgetOnceAndResumeRestoresPausedSnapshotOnRefusal() {
        GateDispatcher held = newDispatcher();
        ContactSubmissionService local = start(held, 1, 8, 3, 4, 2);
        AuditJournalService journal = newJournal();
        local.setAuditJournal(journal);
        held.holdAll = true;
        held.park();

        ContactSubmissionResponse a1 = local.submit(request("pq-a1", "first"), "client-a");
        ContactSubmissionResponse a2 = local.submit(request("pq-a2", "second"), "client-a");
        awaitCondition(() -> held.handOffs().contains(a1.id() + "@1"));
        assertThat(local.pendingAttemptsForClient("client-a")).isEqualTo(2);
        assertThat(activeSubmissionsOf(local, "client-a")).isEqualTo(2);
        assertThat(journalCount(journal, JournalState.PENDING)).isEqualTo(2);

        local.pause(a2.id(), 1, "operator pause");
        // REQ-04: exactly one pending slot is released; the quota charge and the open journal
        // entry of the paused generation are retained.
        assertThat(local.pendingAttemptsForClient("client-a")).isEqualTo(1);
        assertThat(local.pendingAttemptsTotal()).isEqualTo(1);
        assertThat(activeSubmissionsOf(local, "client-a")).isEqualTo(2);
        assertThat(journalCount(journal, JournalState.PENDING)).isEqualTo(2);
        assertThat(local.get(a2.id()).status()).isEqualTo(ContactStatus.PAUSED);
        Object pausedRow = row(local, a2.id());
        assertThat(readField(pausedRow, "pendingHeld")).isEqualTo(false);
        assertThat(readField(pausedRow, "pausedAt")).isNotNull();
        assertThat(readField(pausedRow, "pauseReason")).isEqualTo("operator pause");
        local.assertPendingConservation();

        // An idempotent repeat pause releases nothing a second time.
        local.pause(a2.id(), 1, "operator pause");
        assertThat(local.pendingAttemptsForClient("client-a")).isEqualTo(1);
        assertThat(journalCount(journal, JournalState.PENDING)).isEqualTo(2);

        // The paused row's own budget is taken by another of the client's rows, so the cap is
        // reached again and resume must refuse.
        ContactSubmissionResponse a3 = local.submit(request("pq-a3", "third"), "client-a");
        assertThat(local.pendingAttemptsForClient("client-a")).isEqualTo(2);
        assertThat(activeSubmissionsOf(local, "client-a")).isEqualTo(3);
        local.assertPendingConservation();

        Map<String, Object> pausedSnapshot = snapshotOf(local, a2.id());
        int entriesBeforeRefusal = journalTotal(journal);
        assertRefused(() -> local.resume(a2.id(), 1), 2, 2);
        assertThat(snapshotOf(local, a2.id())).isEqualTo(pausedSnapshot);
        assertThat(local.get(a2.id()).status()).isEqualTo(ContactStatus.PAUSED);
        // No second quota charge and no journal entry for the refused resume.
        assertThat(activeSubmissionsOf(local, "client-a")).isEqualTo(3);
        assertThat(journalTotal(journal)).isEqualTo(entriesBeforeRefusal);

        // Releasing one pending slot is enough: resume re-takes exactly one slot and never charges
        // the quota again. Neither the pause nor the resume touches the journal: the generation's
        // CONTACT_SUBMIT entry stays open across both, so the entry count is unchanged.
        int pendingEntriesBeforeRelease = journalCount(journal, JournalState.PENDING);
        int entriesBeforeRelease = journalTotal(journal);
        local.pause(a3.id(), 1, "release one pending slot");
        assertThat(local.pendingAttemptsForClient("client-a")).isEqualTo(1);
        assertThat(journalCount(journal, JournalState.PENDING)).isEqualTo(pendingEntriesBeforeRelease);
        ContactSubmissionResponse resumed = local.resume(a2.id(), 1);
        assertThat(resumed.status()).isIn(ContactStatus.QUEUED, ContactStatus.DISPATCHING);
        assertThat(resumed.attempt()).isEqualTo(1);
        assertThat(local.pendingAttemptsForClient("client-a")).isEqualTo(2);
        assertThat(activeSubmissionsOf(local, "client-a")).isEqualTo(3);
        assertThat(journalCount(journal, JournalState.PENDING)).isEqualTo(pendingEntriesBeforeRelease);
        assertThat(journalTotal(journal)).isEqualTo(entriesBeforeRelease);
        local.assertPendingConservation();
    }

    /**
     * DOD-08 / REQ-05: the automatic-retry scan defers a client parked at its pending cap without
     * burning an attempt or opening a journal entry, skips that client's remaining candidates,
     * keeps admitting other clients in the same scan, and — because the cursor commits to the
     * deferred client — serves the competing client first on the next scan. Global saturation
     * still answers {@code CONTACT_QUEUE_FULL}.
     */
    @Test
    @DisplayName("DOD-08: the automatic-retry scan defers a capped client, keeps admitting others and rotates")
    void automaticRetryDefersCappedClientWithoutJournalAndRotatesCursor() {
        // 4 workers + 1 queue slot = a global pending gate of 5; client-az is capped at 2.
        GateDispatcher held = newDispatcher();
        ContactSubmissionService local = start(held, 4, 1, 3, 4, 2);
        AuditJournalService journal = newJournal();
        local.setAuditJournal(journal);

        // --- phase A: three due automatic-retry candidates at staggered backoff instants.
        held.failAll = true;
        ContactSubmissionResponse a1 = local.submit(request("az-1", "a first"), "client-az");
        ContactSubmissionResponse aD2 = local.submit(request("az-2", "a second"), "client-az");
        awaitCondition(() -> local.get(a1.id()).status() == ContactStatus.FAILED
                && local.get(aD2.id()).status() == ContactStatus.FAILED);
        Instant t1 = clock.advance(1).instant();
        ContactSubmissionResponse b1 = local.submit(request("bz-1", "b first"), "client-bz");
        awaitCondition(() -> local.get(b1.id()).status() == ContactStatus.FAILED);
        assertThat(local.pendingAttemptsTotal()).isZero();
        Instant t3 = clock.advance(2).instant();
        assertThat(journalCount(journal, JournalState.FAILED)).isEqualTo(3);
        assertThat(journalCount(journal, JournalState.PENDING)).isZero();

        // --- phase B: two parked rows put client-az at its per-client pending cap.
        held.failAll = false;
        held.holdAll = true;
        held.park();
        ContactSubmissionResponse ha1 = local.submit(request("az-h1", "hold one"), "client-az");
        ContactSubmissionResponse ha2 = local.submit(request("az-h2", "hold two"), "client-az");
        awaitCondition(() -> held.handOffs().contains(ha1.id() + "@1"));
        assertThat(local.pendingAttemptsForClient("client-az")).isEqualTo(2);
        assertThat(journalCount(journal, JournalState.PENDING)).isEqualTo(2);

        Object errorBefore = readField(row(local, a1.id()), "error");

        // --- scan 1: client-az is capped, client-bz is admitted in the very same scan.
        int admittedScan1 = local.retryDueSubmissions(t3);
        assertThat(admittedScan1).isEqualTo(1);
        // The capped client's attempted row keeps its status, attempt and error; only the backoff
        // deferral moves its schedule, and no journal entry is opened for it.
        Object deferredRow = row(local, a1.id());
        assertThat(readField(deferredRow, "status")).isEqualTo(ContactStatus.FAILED);
        assertThat(readField(deferredRow, "attempt")).isEqualTo(1);
        assertThat(readField(deferredRow, "error")).isEqualTo(errorBefore);
        assertThat(readField(deferredRow, "nextRetryAt")).isEqualTo(t3.plusSeconds(1));
        // The capped client's remaining candidate is skipped, not deferred.
        assertThat(readField(row(local, aD2.id()), "nextRetryAt")).isEqualTo(t1);
        assertThat(readField(row(local, aD2.id()), "attempt")).isEqualTo(1);
        // client-bz got its attempt in the same scan.
        assertThat(readField(row(local, b1.id()), "attempt")).isEqualTo(2);
        assertThat(readField(row(local, b1.id()), "nextRetryAt")).isNull();
        assertThat(local.pendingAttemptsForClient("client-bz")).isEqualTo(1);
        // 3 original failures + ha1/ha2 + the one admission for client-bz.
        assertThat(journalTotal(journal)).isEqualTo(6);
        assertThat(journalCount(journal, JournalState.PENDING)).isEqualTo(3);
        assertThat(cursorOf(local)).isEqualTo("client-bz");
        local.assertPendingConservation();

        // --- client-dz fails once, so it becomes due at the third scan's instant.
        clock.advance(1);
        Instant t4 = clock.instant();
        // Every earlier dispatch (ha1, ha2 and the scan-1 admission of client-bz) must already be
        // parked past the one-shot failure check before the failure is armed; otherwise a worker
        // that is still on its way into dispatch under load could steal the armed failure and
        // leave dz-1 parked instead of FAILED.
        awaitCondition(() -> held.parkedCount() == 3);
        held.failNext.set(true);
        ContactSubmissionResponse d1 = local.submit(request("dz-1", "d first"), "client-dz");
        awaitCondition(() -> local.get(d1.id()).status() == ContactStatus.FAILED);
        assertThat(readField(row(local, d1.id()), "nextRetryAt")).isEqualTo(t4.plusSeconds(1));
        // client-bz takes its second pending slot, leaving the global gate exactly one slot short.
        ContactSubmissionResponse b2 = local.submit(request("bz-2", "b second"), "client-bz");
        assertThat(local.pendingAttemptsForClient("client-bz")).isEqualTo(2);
        assertThat(local.pendingAttemptsTotal()).isEqualTo(4);

        // --- scan 2: client-az is the only due client, so the deferred client becomes the anchor
        // the next scan rotates away from. Nothing is admitted and no journal entry is written.
        int entriesBeforeScan2 = journalTotal(journal);
        int admittedScan2 = local.retryDueSubmissions(t4);
        assertThat(admittedScan2).isZero();
        assertThat(journalTotal(journal)).isEqualTo(entriesBeforeScan2);
        assertThat(local.pendingAttemptsTotal()).isEqualTo(4);
        assertThat(readField(row(local, a1.id()), "status")).isEqualTo(ContactStatus.FAILED);
        assertThat(readField(row(local, a1.id()), "attempt")).isEqualTo(1);
        assertThat(readField(row(local, a1.id()), "nextRetryAt")).isEqualTo(t4.plusSeconds(1));
        assertThat(readField(row(local, aD2.id()), "nextRetryAt")).isEqualTo(t1);
        assertThat(cursorOf(local)).isEqualTo("client-az");
        local.assertPendingConservation();

        // --- scan 3: one pending slot is freed for client-az and a filler row takes the released
        // global slot, so exactly one global admission is possible. The rotation cursor points at
        // client-az, so client-dz — not the recently deferred client — takes it.
        clock.advance(1);
        Instant t5 = clock.instant();
        local.abort(ha2.id(), 1, "release one pending slot");
        assertThat(local.pendingAttemptsForClient("client-az")).isEqualTo(1);
        ContactSubmissionResponse filler = local.submit(request("ez-1", "filler"), "client-ez");
        assertThat(filler.status()).isIn(ContactStatus.QUEUED, ContactStatus.DISPATCHING);
        assertThat(local.pendingAttemptsTotal()).isEqualTo(4);

        int entriesBeforeScan3 = journalTotal(journal);
        int admittedScan3 = local.retryDueSubmissions(t5);
        assertThat(admittedScan3).isEqualTo(1);
        assertThat(readField(row(local, d1.id()), "attempt")).isEqualTo(2);
        assertThat(readField(row(local, d1.id()), "nextRetryAt")).isNull();
        assertThat(local.pendingAttemptsForClient("client-dz")).isEqualTo(1);
        // The global gate refused client-az: the scan broke and its last candidate is untouched.
        assertThat(readField(row(local, a1.id()), "status")).isEqualTo(ContactStatus.FAILED);
        assertThat(readField(row(local, a1.id()), "attempt")).isEqualTo(1);
        assertThat(readField(row(local, a1.id()), "error")).isEqualTo(errorBefore);
        assertThat(readField(row(local, a1.id()), "nextRetryAt")).isEqualTo(t5.plusSeconds(1));
        assertThat(readField(row(local, aD2.id()), "nextRetryAt")).isEqualTo(t1);
        assertThat(cursorOf(local)).isEqualTo("client-dz");
        // One journal entry for client-dz's admission plus the refused-attempt record, and
        // nothing at all for the deferred client-az candidate.
        assertThat(journalTotal(journal)).isEqualTo(entriesBeforeScan3 + 2);
        assertThat(journalCount(journal, JournalState.PENDING)).isEqualTo(5);
        local.assertPendingConservation();

        // Global saturation keeps answering CONTACT_QUEUE_FULL: the gate is now fully taken.
        assertThat(local.pendingAttemptsTotal()).isEqualTo(5);
        int totalBeforeSaturation = local.pendingAttemptsTotal();
        assertThatThrownBy(() -> local.submit(request("fz-1", "overflow"), "client-fz"))
                .isInstanceOf(ContactQueueFullException.class);
        assertThat(local.pendingAttemptsForClient("client-fz")).isZero();
        assertThat(local.pendingAttemptsTotal()).isEqualTo(totalBeforeSaturation);
        local.assertPendingConservation();
    }

    // ------------------------------------------------------------------
    //  DOD-05 sub-paths
    // ------------------------------------------------------------------

    private void manualRetryRefusesAtPendingCap() {
        GateDispatcher held = newDispatcher();
        ContactSubmissionService local = start(held, 1, 8, 3, 4, 2);
        held.failAll = true;
        ContactSubmissionResponse target = local.submit(request("rt-0", "will fail"), "client-rt");
        awaitCondition(() -> local.get(target.id()).status() == ContactStatus.FAILED);
        assertThat(local.pendingAttemptsForClient("client-rt")).isZero();

        held.failAll = false;
        held.holdAll = true;
        held.park();
        ContactSubmissionResponse h1 = local.submit(request("rt-h1", "hold one"), "client-rt");
        ContactSubmissionResponse h2 = local.submit(request("rt-h2", "hold two"), "client-rt");
        awaitCondition(() -> held.handOffs().contains(h1.id() + "@1"));
        assertThat(local.pendingAttemptsForClient("client-rt")).isEqualTo(2);

        Map<String, Object> before = snapshotOf(local, target.id());
        assertRefused(() -> local.retry(target.id()), 2, 2);
        assertThat(snapshotOf(local, target.id())).isEqualTo(before);
        assertThat(local.get(target.id()).status()).isEqualTo(ContactStatus.FAILED);
        assertThat(local.pendingAttemptsForClient("client-rt")).isEqualTo(2);
        local.assertPendingConservation();

        local.pause(h2.id(), 1, "release one pending slot");
        assertThat(local.pendingAttemptsForClient("client-rt")).isEqualTo(1);
        ContactSubmissionResponse retried = local.retry(target.id());
        assertThat(retried.attempt()).isEqualTo(2);
        assertThat(retried.status()).isIn(ContactStatus.QUEUED, ContactStatus.DISPATCHING);
        assertThat(local.pendingAttemptsForClient("client-rt")).isEqualTo(2);
        local.assertPendingConservation();
    }

    private void redriveRefusesAtPendingCap() {
        GateDispatcher held = newDispatcher();
        // max-attempts = 1 so the first failure quarantines the row for redrive.
        ContactSubmissionService local = start(held, 1, 8, 1, 4, 2);
        held.failAll = true;
        ContactSubmissionResponse target =
                local.submit(request("rd-0", "quarantine me"), "client-rd");
        awaitCondition(() -> local.get(target.id()).status() == ContactStatus.DEAD_LETTERED);
        assertThat(local.pendingAttemptsForClient("client-rd")).isZero();

        held.failAll = false;
        held.holdAll = true;
        held.park();
        ContactSubmissionResponse h1 = local.submit(request("rd-h1", "hold one"), "client-rd");
        ContactSubmissionResponse h2 = local.submit(request("rd-h2", "hold two"), "client-rd");
        awaitCondition(() -> held.handOffs().contains(h1.id() + "@1"));
        assertThat(local.pendingAttemptsForClient("client-rd")).isEqualTo(2);

        Map<String, Object> before = snapshotOf(local, target.id());
        assertRefused(() -> local.redrive(target.id()), 2, 2);
        assertThat(snapshotOf(local, target.id())).isEqualTo(before);
        assertThat(local.get(target.id()).status()).isEqualTo(ContactStatus.DEAD_LETTERED);
        assertThat(readField(row(local, target.id()), "redrives")).isEqualTo(0);
        assertThat(readField(row(local, target.id()), "maxAttempts")).isEqualTo(1);
        local.assertPendingConservation();

        local.pause(h2.id(), 1, "release one pending slot");
        assertThat(local.pendingAttemptsForClient("client-rd")).isEqualTo(1);
        ContactSubmissionResponse redriven = local.redrive(target.id());
        assertThat(redriven.attempt()).isEqualTo(2);
        assertThat(redriven.maxAttempts()).isEqualTo(2);
        assertThat(readField(row(local, target.id()), "redrives")).isEqualTo(1);
        assertThat(local.pendingAttemptsForClient("client-rd")).isEqualTo(2);
        local.assertPendingConservation();
    }

    private void resumeRefusesAtPendingCap() {
        GateDispatcher held = newDispatcher();
        ContactSubmissionService local = start(held, 1, 8, 3, 4, 2);
        held.holdAll = true;
        held.park();

        ContactSubmissionResponse a1 = local.submit(request("rs-1", "run one"), "client-rs");
        ContactSubmissionResponse a2 = local.submit(request("rs-2", "park me"), "client-rs");
        awaitCondition(() -> held.handOffs().contains(a1.id() + "@1"));
        local.pause(a2.id(), 1, "park");
        assertThat(local.pendingAttemptsForClient("client-rs")).isEqualTo(1);
        ContactSubmissionResponse a3 = local.submit(request("rs-3", "run two"), "client-rs");
        assertThat(local.pendingAttemptsForClient("client-rs")).isEqualTo(2);

        Map<String, Object> paused = snapshotOf(local, a2.id());
        assertRefused(() -> local.resume(a2.id(), 1), 2, 2);
        assertThat(snapshotOf(local, a2.id())).isEqualTo(paused);
        assertThat(local.get(a2.id()).status()).isEqualTo(ContactStatus.PAUSED);
        local.assertPendingConservation();

        local.pause(a3.id(), 1, "release one pending slot");
        assertThat(local.pendingAttemptsForClient("client-rs")).isEqualTo(1);
        ContactSubmissionResponse resumed = local.resume(a2.id(), 1);
        assertThat(resumed.attempt()).isEqualTo(1);
        assertThat(resumed.status()).isIn(ContactStatus.QUEUED, ContactStatus.DISPATCHING);
        assertThat(local.pendingAttemptsForClient("client-rs")).isEqualTo(2);
        local.assertPendingConservation();
    }

    private void deadlineExtensionRefusesAtPendingCap() {
        GateDispatcher held = newDispatcher();
        ContactSubmissionService local = start(held, 1, 8, 3, 4, 2);
        held.holdAll = true;
        held.park();

        // A lapsed bound: the held attempt passes its 20 s deadline and the reaper fails it.
        ContactSubmissionResponse target =
                local.submit(request("ex-0", "bounded life", 20), "client-ex");
        awaitCondition(() -> held.handOffs().contains(target.id() + "@1"));
        clock.advance(21);
        assertThat(local.reapExpiredDeadlines()).isEqualTo(1);
        assertThat(local.get(target.id()).status()).isEqualTo(ContactStatus.FAILED);
        assertThat(readField(row(local, target.id()), "error"))
                .isEqualTo("CONTACT_DEADLINE_EXCEEDED");
        assertThat(local.pendingAttemptsForClient("client-ex")).isZero();

        ContactSubmissionResponse h1 = local.submit(request("ex-h1", "hold one"), "client-ex");
        ContactSubmissionResponse h2 = local.submit(request("ex-h2", "hold two"), "client-ex");
        awaitCondition(() -> held.handOffs().contains(h1.id() + "@1"));
        assertThat(local.pendingAttemptsForClient("client-ex")).isEqualTo(2);

        Map<String, Object> before = snapshotOf(local, target.id());
        assertRefused(() -> local.extendDeadline(target.id(), 1, 60, "extend the bound"), 2, 2);
        assertThat(snapshotOf(local, target.id())).isEqualTo(before);
        assertThat(readField(row(local, target.id()), "deadlineExtensions")).isEqualTo(0);
        assertThat(deadlineExtensionLogSize(local)).isZero();
        local.assertPendingConservation();

        local.pause(h2.id(), 1, "release one pending slot");
        assertThat(local.pendingAttemptsForClient("client-ex")).isEqualTo(1);
        ContactSubmissionResponse extended = local.extendDeadline(target.id(), 1, 60, "extend it");
        assertThat(extended.attempt()).isEqualTo(2);
        assertThat(readField(row(local, target.id()), "deadlineExtensions")).isEqualTo(1);
        assertThat(deadlineExtensionLogSize(local)).isEqualTo(1);
        assertThat(local.pendingAttemptsForClient("client-ex")).isEqualTo(2);
        local.assertPendingConservation();
    }

    // ------------------------------------------------------------------
    //  Helpers
    // ------------------------------------------------------------------

    private ContactSubmissionService start(ContactDispatcher target, int workerCount,
            int queueCapacity, int maxAttempts, int maxActive, int maxPending) {
        ContactSubmissionService started = new ContactSubmissionService(target, workerCount,
                queueCapacity, 3600L, maxAttempts, EXECUTION_LEASE_SECONDS, 200, 0, clock, 1000,
                60_000, 1000, 3, maxActive, 100, 0, 20, 0, 5, maxPending);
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

    private static void assertRefused(ThrowingCall call, int limit, int pending) {
        assertThatThrownBy(call::run)
                .isInstanceOf(ContactPendingLimitExceededException.class)
                .satisfies(e -> {
                    ContactPendingLimitExceededException refused =
                            (ContactPendingLimitExceededException) e;
                    assertThat(refused.limit()).isEqualTo(limit);
                    assertThat(refused.pending()).isEqualTo(pending);
                })
                .hasMessageContaining("limit=" + limit)
                .hasMessageContaining("pending=" + pending);
    }

    /**
     * The row's own lifecycle fields plus the service-level structures an admission touches, so a
     * refusal can be asserted as "nothing moved" (REQ-03 atomicity).
     */
    private static Map<String, Object> snapshotOf(ContactSubmissionService service, String id) {
        Object target = row(service, id);
        Map<String, Object> snapshot = new LinkedHashMap<>();
        for (String field : new String[] {"status", "attempt", "maxAttempts", "redrives",
                "deadlineAt", "deadlineExtensions", "pausedAt", "pauseReason", "dispatchEpoch",
                "pendingHeld", "charged", "nextRetryAt", "error", "completedAt", "startedAt",
                "lastHeartbeatAt", "executionLeaseExpiresAt", "dispatchStarted"}) {
            snapshot.put(field, readField(target, field));
        }
        snapshot.put("laneOrder", new ArrayList<>((Deque<?>) readField(service, "laneOrder")));
        snapshot.put("laneSizes", laneSizes(service));
        snapshot.put("deadlineExtensionLog", deadlineExtensionLogSize(service));
        return snapshot;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Integer> laneSizes(ContactSubmissionService service) {
        Map<String, Deque<?>> lanes = (Map<String, Deque<?>>) readField(service, "lanes");
        Map<String, Integer> sizes = new HashMap<>();
        for (Map.Entry<String, Deque<?>> entry : lanes.entrySet()) {
            sizes.put(entry.getKey(), entry.getValue().size());
        }
        return sizes;
    }

    private static int deadlineExtensionLogSize(ContactSubmissionService service) {
        Deque<?> log = (Deque<?>) readField(service, "deadlineExtensionLog");
        return log.size();
    }

    private static Object row(ContactSubmissionService service, String id) {
        Map<?, ?> submissions = (Map<?, ?>) readField(service, "submissions");
        Object found = submissions.get(id);
        assertThat(found).as("retained row " + id).isNotNull();
        return found;
    }

    private static String cursorOf(ContactSubmissionService service) {
        return (String) readField(service, "retryRotationCursor");
    }

    @SuppressWarnings("unchecked")
    private static int activeSubmissionsOf(ContactSubmissionService service, String client) {
        Map<String, Integer> active = (Map<String, Integer>) readField(service, "activeSubmissions");
        Integer count = active.get(client);
        return count == null ? 0 : count;
    }

    private static int journalCount(AuditJournalService journal, JournalState state) {
        return journal.list(100, state).size();
    }

    private static int journalTotal(AuditJournalService journal) {
        int total = 0;
        for (JournalState state : JournalState.values()) {
            total += journalCount(journal, state);
        }
        return total;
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

    /** A call that is expected to be refused at the per-client pending budget. */
    private interface ThrowingCall {
        void run() throws Exception;
    }

    /**
     * Dispatcher that records the hand-off order and holds every attempt until the test releases
     * it. {@code failAll} / {@code failNext} fail the dispatch instead (no hold), so a scenario can
     * manufacture FAILED and DEAD_LETTERED rows while the other rows stay parked.
     */
    private static final class GateDispatcher implements ContactDispatcher {

        private final ConcurrentLinkedQueue<String> handOffs = new ConcurrentLinkedQueue<>();
        private final Object monitor = new Object();
        private final AtomicInteger parked = new AtomicInteger();
        private boolean open;
        volatile boolean holdAll;
        volatile boolean failAll;
        final AtomicBoolean failNext = new AtomicBoolean();

        List<String> handOffs() {
            return new ArrayList<>(handOffs);
        }

        /** Dispatch calls that already passed the one-shot failure check and are parked. */
        int parkedCount() {
            return parked.get();
        }

        void park() {
            synchronized (monitor) {
                open = false;
            }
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
            if (failAll || failNext.compareAndSet(true, false)) {
                throw new IllegalStateException("dispatcher failure for " + submissionId);
            }
            if (holdAll) {
                synchronized (monitor) {
                    parked.incrementAndGet();
                    try {
                        while (!open) {
                            monitor.wait(60_000L);
                        }
                    } finally {
                        parked.decrementAndGet();
                    }
                }
            }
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
