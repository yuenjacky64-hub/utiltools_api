package com.example.utiltools.contact;

import com.example.utiltools.audit.model.JournalState;
import com.example.utiltools.audit.service.AuditJournalService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Generation-fence invariants of the operator deadline extension (DOD-04, T-EX-6): the deadline
 * reap that strands a row and the worker still in flight both belong to the pre-extension
 * generation, so once {@code POST .../deadline/extend} has admitted {@code attempt + 1} neither of
 * them may overwrite the new attempt, its fresh future {@code deadlineAt} or its journal entry.
 */
class ContactDeadlineExtensionConcurrencyTest {

    private static final int LEASE_SECONDS = 30;
    private static final int DEADLINE_SECONDS = 20;
    private static final String REASON = "venue re-opened";

    private final MutableClock clock = new MutableClock();
    private ParkDispatcher dispatcher;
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

    private void startService() {
        dispatcher = new ParkDispatcher();
        service = new ContactSubmissionService(dispatcher, 1, 1, 0L, 3, LEASE_SECONDS, 1000, 0,
                clock, 1000, 60_000, 1000, 3, 5, 100, 0, 5, 0, 1);
    }

    // ── DOD-04 ─────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("DOD-04: a late completion and a late reap from the pre-extension generation "
            + "cannot overwrite the extended attempt or its deadline")
    void lateCompletionFromPreExtensionGenerationIsFencedOut() {
        AuditJournalService journal = newJournal();
        startService();
        service.setAuditJournal(journal);
        // Hostile worker: it swallows the reap's interrupt and returns normally, so its late
        // completion really does reach the service carrying generation 1.
        dispatcher.swallowInterrupts = true;
        dispatcher.hold(1);
        dispatcher.hold(2);

        String id = service.submit(
                new ContactSubmissionRequest("Ada Lovelace", "ada@example.com",
                        "please call me back", "k-fence", DEADLINE_SECONDS), "client-a").id();
        pollUntil(id, ContactStatus.DISPATCHING);
        awaitCondition(() -> dispatcher.startedGenerations.contains(1));
        String gen1Entry = generationEntry(id, 1);

        // The total-life bound lapses: the reap moves the row to FAILED/CONTACT_DEADLINE_EXCEEDED
        // while its generation-1 worker is still parked inside dispatch.
        clock.advance(DEADLINE_SECONDS);
        assertThat(service.reapExpiredDeadlines()).isEqualTo(1);
        ContactSubmissionResponse failed = service.get(id);
        assertThat(failed.status()).isEqualTo(ContactStatus.FAILED);
        assertThat(failed.currentAttempt().error())
                .isEqualTo(ContactSubmissionService.CONTACT_DEADLINE_EXCEEDED);

        // The operator extension admits attempt 2 with a fresh future deadline and a new journal
        // entry; that new generation is parked too, so the state under test stays observable.
        ContactSubmissionResponse extended = service.extendDeadline(id, 1, 60, REASON);
        Instant newDeadline = extended.deadlineAt();
        assertThat(extended.attempt()).isEqualTo(2);
        assertThat(extended.status()).isEqualTo(ContactStatus.DISPATCHING);
        assertThat(newDeadline).isAfter(clock.instant());
        String gen2Entry = generationEntry(id, 2);
        assertThat(gen2Entry).isNotEqualTo(gen1Entry);
        // The single worker is still parked inside generation 1, so generation 2 is admitted and
        // queued behind it: the fence must hold while the stale worker is genuinely in flight.
        assertThat(journal.find(gen2Entry).orElseThrow().state())
                .isEqualTo(JournalState.PENDING);

        // ── leg 1: the late generation-1 completion ─────────────────────────────
        // The parked pre-extension worker now returns "successfully" with generation 1.
        dispatcher.release(1);
        awaitCondition(() -> dispatcher.completedGenerations.contains(1));
        sleepQuietly(150);

        ContactSubmissionResponse afterLateCompletion = service.get(id);
        assertThat(afterLateCompletion.attempt()).as("the new attempt survives the late write")
                .isEqualTo(2);
        assertThat(afterLateCompletion.status()).isEqualTo(ContactStatus.DISPATCHING);
        assertThat(afterLateCompletion.currentAttempt().error()).isNull();
        assertThat(afterLateCompletion.currentAttempt().completedAt()).isNull();
        assertThat(afterLateCompletion.deadlineAt())
                .as("the extended deadline is not replaced or shortened")
                .isEqualTo(newDeadline);
        // The stale generation closed nothing: gen-1 keeps its deadline failure, gen-2 stays open.
        assertThat(journal.find(gen1Entry).orElseThrow().state()).isEqualTo(JournalState.FAILED);
        assertThat(journal.find(gen1Entry).orElseThrow().errorCode())
                .isEqualTo(ContactSubmissionService.CONTACT_DEADLINE_EXCEEDED);
        assertThat(journal.find(gen2Entry).orElseThrow().state())
                .isEqualTo(JournalState.PENDING);
        assertThat(journal.list(10, JournalState.SUCCEEDED)).isEmpty();

        // ── leg 2: a late deadline reap cannot fail the extended attempt ─────────
        // The clock is still before the extended bound, so the stranded-state precondition of the
        // pre-extension generation no longer holds: nothing is reaped and nothing moves.
        assertThat(service.reapExpiredDeadlines()).isZero();
        assertThat(service.reapStaleDispatching()).isZero();
        ContactSubmissionResponse afterReap = service.get(id);
        assertThat(afterReap.attempt()).isEqualTo(2);
        assertThat(afterReap.status()).isEqualTo(ContactStatus.DISPATCHING);
        assertThat(afterReap.deadlineAt()).isEqualTo(newDeadline);
        assertThat(afterReap.currentAttempt().error()).isNull();

        // ── the new generation still completes normally ──────────────────────────
        dispatcher.release(2);
        ContactSubmissionResponse delivered = pollUntil(id, ContactStatus.DELIVERED);
        assertThat(delivered.attempt()).isEqualTo(2);
        assertThat(delivered.currentAttempt().error()).isNull();
        assertThat(delivered.deadlineAt()).isEqualTo(newDeadline);
        assertThat(journal.find(gen2Entry).orElseThrow().state())
                .isEqualTo(JournalState.SUCCEEDED);
        assertThat(journal.find(gen1Entry).orElseThrow().state()).isEqualTo(JournalState.FAILED);
        assertThat(service.deadlineExtensionLog(100).extensions()).hasSize(1);
    }

    // ── harness ────────────────────────────────────────────────────────────────

    private ContactSubmissionResponse pollUntil(String id, ContactStatus status) {
        long deadline = System.currentTimeMillis() + 5_000;
        while (true) {
            ContactSubmissionResponse snapshot = service.get(id);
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

    /** The open journal entry id of one generation, read off the row. */
    @SuppressWarnings("unchecked")
    private String generationEntry(String id, int generation) {
        java.util.Map<String, Object> registry = readField(service, "submissions");
        Object row = registry.get(id);
        java.util.Map<Integer, String> entries = readField(row, "auditEntryIds");
        String entry = entries.get(generation);
        assertThat(entry).as("journal entry of %s@%d", id, generation).isNotNull();
        return entry;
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
     * Dispatcher that parks named generations until that exact generation is released and records
     * which generations entered and left dispatch. With {@link #swallowInterrupts} set it ignores
     * the reaper's interrupt and returns normally after the release, which is the late completion
     * the generation fence must discard.
     */
    private static final class ParkDispatcher implements ContactDispatcher {

        final java.util.Set<Integer> holdGenerations = ConcurrentHashMap.newKeySet();
        private final java.util.Set<Integer> releasedGenerations = ConcurrentHashMap.newKeySet();
        final ConcurrentLinkedQueue<Integer> startedGenerations = new ConcurrentLinkedQueue<>();
        final ConcurrentLinkedQueue<Integer> completedGenerations = new ConcurrentLinkedQueue<>();
        private final Object monitor = new Object();
        volatile boolean swallowInterrupts;

        void hold(int generation) {
            holdGenerations.add(generation);
        }

        void release(int generation) {
            synchronized (monitor) {
                releasedGenerations.add(generation);
                monitor.notifyAll();
            }
        }

        void releaseAll() {
            synchronized (monitor) {
                releasedGenerations.addAll(holdGenerations);
                monitor.notifyAll();
            }
        }

        @Override
        public void dispatch(String submissionId, int generation) throws Exception {
            startedGenerations.add(generation);
            if (holdGenerations.contains(generation)) {
                synchronized (monitor) {
                    while (!releasedGenerations.contains(generation)) {
                        try {
                            monitor.wait(60_000L);
                        } catch (InterruptedException e) {
                            if (!swallowInterrupts) {
                                throw e;
                            }
                            // Hostile mode: the interrupt is swallowed and the call stays parked.
                        }
                    }
                }
            }
            completedGenerations.add(generation);
        }
    }

    /** Mutable clock: the service stamps every lease, deadline and completion from it. */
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
