package com.example.utiltools.contact;

import com.example.utiltools.audit.model.JournalState;
import com.example.utiltools.audit.service.AuditJournalService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * REQ-07: the operator abort is a new quarantine <em>origin</em>, not a new exit. An operator-aborted
 * {@code DEAD_LETTERED} row stays inside the existing recovery paths - {@code /redrive} under the
 * existing redrive budget and deadline gate, {@code /purge} with one payload-free tombstone, and the
 * {@code quarantine-status} counts.
 */
class ContactAbortRecoveryTest {

    private static final int LEASE_SECONDS = 30;
    private static final int MAX_REDRIVES = 1;

    private final MutableClock clock = new MutableClock();
    private HoldingDispatcher dispatcher;
    private ContactSubmissionService service;
    private AuditJournalService journal;

    @AfterEach
    void tearDown() {
        if (dispatcher != null) {
            dispatcher.releaseAll();
        }
        if (service != null) {
            service.shutdown();
        }
    }

    private ContactSubmissionService startService(int deadlineSeconds) {
        dispatcher = new HoldingDispatcher();
        service = new ContactSubmissionService(dispatcher, 2, 2, 0L, 3, LEASE_SECONDS, 1000, 0,
                clock, 1000, 60_000, 1000, MAX_REDRIVES, 20);
        journal = newJournal();
        service.setAuditJournal(journal);
        return service;
    }

    @Test
    @DisplayName("DOD-12: an operator-aborted row is redrivable under the existing budget, purgeable "
            + "with one payload-free tombstone, and counted by quarantine-status")
    void operatorAbortedRowIsRedrivenPurgedAndCounted() {
        ContactSubmissionService svc = startService(0);

        // Three rows, all quarantined by the operator while DISPATCHING.
        String redrivable = abortRow(svc, "k-recover-1", "redrive me");
        String purgeable = abortRow(svc, "k-recover-2", "purge me");
        String budgeted = abortRow(svc, "k-recover-3", "spend the budget");

        // ── quarantine-status counts every operator-aborted row ──────────────────
        ContactQuarantineStatusResponse status = svc.quarantineStatus();
        assertThat(status.deadLetteredCount()).isEqualTo(3);
        assertThat(status.redriveExhaustedCount()).isZero();
        assertThat(status.maxRedrives()).isEqualTo(MAX_REDRIVES);
        assertThat(status.pendingCount()).isZero();
        assertThat(status.purgedCount()).isZero();

        // ── /redrive stays open under the existing budget ───────────────────────
        dispatcher.releaseAll();
        ContactSubmissionResponse redriven = svc.redrive(redrivable);
        assertThat(redriven.attempt()).isEqualTo(2);
        ContactSubmissionResponse delivered = awaitStatus(svc, redrivable, ContactStatus.DELIVERED);
        assertThat(delivered.attempt()).isEqualTo(2);
        assertThat(delivered.currentAttempt().error()).isNull();
        // The abort's own record survives the recovery: one quarantined generation, one record.
        assertThat(abortRecordsFor(svc, redrivable)).hasSize(1);
        assertThat(abortRecordsFor(svc, redrivable).get(0).attempt()).isEqualTo(1);
        // Both generations closed exactly one CONTACT_SUBMIT entry apiece.
        assertThat(journal.list(100, JournalState.FAILED)).hasSize(3);
        assertThat(journal.list(100, JournalState.SUCCEEDED)).hasSize(1);
        assertThat(journal.list(100, JournalState.PENDING)).isEmpty();
        assertThat(journal.list(100, JournalState.FAILED).stream()
                .filter(entry -> ContactSubmissionService.CONTACT_DEAD_LETTERED
                        .equals(entry.errorCode())))
                .hasSize(3);

        // ── the existing redrive budget still bounds the operator-aborted row ────
        svc.redrive(budgeted);
        awaitStatus(svc, budgeted, ContactStatus.DELIVERED);
        assertThatThrownBy(() -> svc.redrive(budgeted))
                .isInstanceOf(ContactTransitionConflictException.class);

        // ── /purge appends exactly one payload-free tombstone ────────────────────
        ContactPurgeRecord tombstone = svc.purge(purgeable, 1);
        assertThat(tombstone.submissionId()).isEqualTo(purgeable);
        assertThat(tombstone.attempt()).isEqualTo(1);
        assertThat(tombstone.priorStatus()).isEqualTo(ContactStatus.DEAD_LETTERED);
        assertThat(tombstone.redrives()).isZero();
        assertThatThrownBy(() -> svc.get(purgeable))
                .isInstanceOf(ContactSubmissionNotFoundException.class);

        ContactPurgeLogResponse purgeLog = svc.purgeLog(20);
        assertThat(purgeLog.purges()).hasSize(1);
        ContactPurgeRecord logged = purgeLog.purges().get(0);
        assertThat(logged).isEqualTo(tombstone);
        String tombstoneJson = toJson(logged);
        assertThat(tombstoneJson)
                .doesNotContain("Ada")
                .doesNotContain("ada@example.com")
                .doesNotContain("purge me")
                .doesNotContain("k-recover-2");

        // The purged row no longer counts; the recovered ones are delivered, not quarantined.
        ContactQuarantineStatusResponse after = svc.quarantineStatus();
        assertThat(after.purgedCount()).isEqualTo(1);
        assertThat(after.deadLetteredCount()).isZero();
        assertThat(after.pendingCount()).isZero();

        // ── the deadline gate still bounds the operator-aborted row ──────────────
        // A fresh service/dispatcher pair: the shared dispatcher above is already released, so
        // its generations no longer park and cannot hold a row in DISPATCHING. The hold is
        // registered before the submit so it cannot race the worker.
        svc.shutdown();
        ContactSubmissionService fresh = startService(60);
        dispatcher.holdGenerations.add(1);
        String deadlineBound = fresh.submit(new ContactSubmissionRequest("Ada", "ada@example.com",
                "deadline me", "k-recover-4", 60), "client-d").id();
        ContactSubmissionResponse dispatching = awaitStatus(fresh, deadlineBound,
                ContactStatus.DISPATCHING);
        assertThat(dispatching.status()).isEqualTo(ContactStatus.DISPATCHING);
        fresh.abort(deadlineBound, 1, "operator abort");
        clock.advance(120);
        assertThatThrownBy(() -> fresh.redrive(deadlineBound))
                .isInstanceOf(ContactTransitionConflictException.class)
                .hasMessageContaining("deadline");
        assertThat(abortRecordsFor(fresh, deadlineBound)).hasSize(1);
    }

    // ── harness ────────────────────────────────────────────────────────────────

    /** Submits a row, waits until its attempt is DISPATCHING, then quarantines it as the operator. */
    private String abortRow(ContactSubmissionService svc, String key, String message) {
        dispatcher.holdGenerations.add(1);
        String id = svc.submit(new ContactSubmissionRequest("Ada", "ada@example.com", message, key),
                "client-a").id();
        awaitStatus(svc, id, ContactStatus.DISPATCHING);
        ContactSubmissionResponse aborted = svc.abort(id, 1, "worker wedged");
        assertThat(aborted.status()).isEqualTo(ContactStatus.DEAD_LETTERED);
        assertThat(aborted.currentAttempt().error())
                .isEqualTo(ContactSubmissionService.CONTACT_OPERATOR_ABORTED);
        return id;
    }

    private static java.util.List<ContactAbortRecord> abortRecordsFor(ContactSubmissionService svc,
            String id) {
        return svc.abortLog(100).aborts().stream()
                .filter(record -> record.submissionId().equals(id))
                .toList();
    }

    private static ContactSubmissionResponse awaitStatus(ContactSubmissionService svc, String id,
            ContactStatus status) {
        long deadline = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(5);
        ContactSubmissionResponse snapshot;
        while (true) {
            snapshot = svc.get(id);
            if (snapshot.status() == status) {
                return snapshot;
            }
            if (System.currentTimeMillis() >= deadline) {
                throw new AssertionError("never reached " + status + " for " + id + ", saw "
                        + snapshot.status());
            }
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        }
    }

    private static String toJson(Object value) {
        try {
            return new ObjectMapper().registerModule(new JavaTimeModule())
                    .writeValueAsString(value);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private static AuditJournalService newJournal() {
        return new AuditJournalService(new ObjectMapper(), 5_000, 10_000_000, 60L);
    }

    /** Parks the named generations and propagates the abort's interrupt, releasing the lane. */
    private static final class HoldingDispatcher implements ContactDispatcher {

        final java.util.Set<Integer> holdGenerations = ConcurrentHashMap.newKeySet();
        private final ConcurrentLinkedQueue<Integer> completed = new ConcurrentLinkedQueue<>();
        private final Object monitor = new Object();
        private boolean open;

        void releaseAll() {
            synchronized (monitor) {
                open = true;
                monitor.notifyAll();
            }
        }

        @Override
        public void dispatch(String submissionId, int generation) throws Exception {
            if (holdGenerations.contains(generation)) {
                synchronized (monitor) {
                    while (!open) {
                        monitor.wait(60_000L);
                    }
                }
            }
            completed.add(generation);
        }
    }

    /** Mutable clock: lease, heartbeat, deadline and completion stamps all come from it. */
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
