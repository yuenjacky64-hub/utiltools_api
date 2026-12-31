package com.example.utiltools.contact;

import com.example.utiltools.audit.model.AuditEntry;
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
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Generation-fence and concurrency invariants of the operator abort (REQ-04): the abort racing a
 * worker completion and the abort racing the stale-lease reaper each have exactly one winner, a
 * late worker completion for the aborted generation is ignored, and a worker from the aborted
 * generation writes nothing after {@code /redrive} has created {@code attempt + 1}.
 */
class ContactAbortFencingConcurrencyTest {

    private static final int LEASE_SECONDS = 30;
    private static final String REASON = "worker wedged";

    private final MutableClock clock = new MutableClock();
    private RaceDispatcher dispatcher;
    private ContactSubmissionService service;
    private ExecutorService racers;

    @AfterEach
    void tearDown() {
        if (racers != null) {
            racers.shutdownNow();
        }
        if (dispatcher != null) {
            dispatcher.releaseAll();
        }
        if (service != null) {
            service.shutdown();
        }
    }

    private ContactSubmissionService startService(int workerCount, int queueCapacity,
            int maxAttempts, int maxRedrives) {
        dispatcher = new RaceDispatcher();
        racers = Executors.newFixedThreadPool(2);
        service = new ContactSubmissionService(dispatcher, workerCount, queueCapacity, 0L,
                maxAttempts, LEASE_SECONDS, 1000, 0, clock, 1000, 60_000, 1000, maxRedrives, 50);
        return service;
    }

    // ── DOD-09 ─────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("DOD-09: abort racing worker completion and abort racing a lease reap each have "
            + "exactly one winner")
    void abortRacesWorkerCompletionAndLeaseReapWithExactlyOneWinner() throws Exception {
        AuditJournalService journal = newJournal();
        startService(2, 4, 3, 3);
        service.setAuditJournal(journal);

        // ── leg 1: abort racing a worker that is about to complete ───────────────
        int iterations = 24;
        int delivered = 0;
        int operatorAborted = 0;
        int abortLost = 0;
        for (int i = 0; i < iterations; i++) {
            String client = (i % 2 == 0) ? "client-a" : "client-b";
            String id = service.submit(request("k-race-" + i, "race me"), client).id();
            Map<String, String> before = journalSnapshot(journal);
            ContactSubmissionResponse outcome = null;
            try {
                // Even iterations race immediately; odd ones let the worker get ahead, so both
                // sides of the race are exercised on the same lock.
                if (i % 2 == 1) {
                    sleepQuietly(1);
                }
                outcome = service.abort(id, 1, REASON);
            } catch (ContactTransitionConflictException lost) {
                abortLost++;
            }

            ContactSubmissionResponse settled = settle(id);
            Set<String> changed = journalChanges(before, journalSnapshot(journal));
            assertThat(changed).as("journal closes in iteration %d", i)
                    .hasSizeLessThanOrEqualTo(1);

            if (outcome != null) {
                // The abort won: the row is quarantined with the operator error and the late
                // completion was fenced out - no overwrite, no second close, no charge leak.
                operatorAborted++;
                assertThat(settled.status()).isEqualTo(ContactStatus.DEAD_LETTERED);
                assertThat(settled.currentAttempt().error())
                        .isEqualTo(ContactSubmissionService.CONTACT_OPERATOR_ABORTED);
            } else {
                // The worker won: the abort answered 409 and the row is the delivered snapshot.
                delivered++;
                assertThat(settled.status()).isEqualTo(ContactStatus.DELIVERED);
            }

            // Exactly one journal close for the generation, matching the winner.
            if (changed.size() == 1) {
                AuditEntry entry = journal.find(changed.iterator().next()).orElseThrow();
                assertThat(entry.state()).isIn(JournalState.FAILED, JournalState.SUCCEEDED);
                if (outcome != null) {
                    assertThat(entry.state()).isEqualTo(JournalState.FAILED);
                    assertThat(entry.errorCode())
                            .isEqualTo(ContactSubmissionService.CONTACT_DEAD_LETTERED);
                } else {
                    assertThat(entry.state()).isEqualTo(JournalState.SUCCEEDED);
                }
            }
            // Exactly one charge release: no leftover slot for either client, no pendingAttempt.
            assertThat(pendingAttempts()).isZero();
            assertThat((Object) readField(service, "activeSubmissions")).isEqualTo(Map.of());
        }
        assertThat(delivered + operatorAborted).isEqualTo(iterations);
        assertThat(abortLost).isEqualTo(delivered);
        // At most one abort record per winning abort, and none for a lost race.
        assertThat(service.abortLog(ContactSubmissionService.MAX_LIST_LIMIT).aborts())
                .hasSize(operatorAborted);
        assertThat(service.abortLog(1000).aborts())
                .allMatch(record -> record.status() == ContactStatus.DEAD_LETTERED);

        // ── leg 2: abort racing the stale-lease reaper ───────────────────────────
        int reapIterations = 12;
        int reapWon = 0;
        int abortWon = 0;
        for (int i = 0; i < reapIterations; i++) {
            String client = (i % 2 == 0) ? "client-a" : "client-b";
            dispatcher.holdGenerations.add(1);
            int generation = 1;
            String id = service.submit(request("k-reap-" + i, "reap race"), client).id();
            pollUntil(id, ContactStatus.DISPATCHING);
            awaitDispatchStarted(1);
            clock.advance(LEASE_SECONDS + 1L);

            String gen1Entry = generationEntry(id, 1);
            Map<String, String> before = journalSnapshot(journal);
            Future<Integer> reaps = racers.submit(() -> service.reapStaleDispatching());
            ContactSubmissionResponse outcome = null;
            try {
                outcome = service.abort(id, generation, REASON);
            } catch (ContactTransitionConflictException lost) {
                // The reaper got there first: the generation is no longer DISPATCHING.
            }
            int reaped = reaps.get(10, TimeUnit.SECONDS);

            ContactSubmissionResponse settled = service.get(id);
            Set<String> changed = journalChanges(before, journalSnapshot(journal));

            if (outcome != null) {
                abortWon++;
                assertThat(reaped).isZero();
                assertThat(settled.currentAttempt().error())
                        .isEqualTo(ContactSubmissionService.CONTACT_OPERATOR_ABORTED);
                assertThat(settled.status()).isEqualTo(ContactStatus.DEAD_LETTERED);
            } else {
                reapWon++;
                assertThat(reaped).isEqualTo(1);
                assertThat(settled.currentAttempt().error())
                        .isNotEqualTo(ContactSubmissionService.CONTACT_OPERATOR_ABORTED);
            }
            // The gen-1 CONTACT_SUBMIT entry is closed exactly once, by whichever side won.
            AuditEntry entry = journal.find(gen1Entry).orElseThrow();
            assertThat(entry.state()).isEqualTo(JournalState.FAILED);
            assertThat(entry.errorCode()).isIn(ContactSubmissionService.CONTACT_DEAD_LETTERED,
                    ContactSubmissionService.CONTACT_DELIVERY_LEASE_EXPIRED);
            assertThat(changed).contains(gen1Entry);

            // Drain whatever the reaper re-opened, so the loop starts from a clean registry.
            dispatcher.holdGenerations.clear();
            ContactSubmissionResponse drained = drain(id);
            assertThat(drained.status()).isIn(ContactStatus.DELIVERED, ContactStatus.DEAD_LETTERED,
                    ContactStatus.FAILED, ContactStatus.DISPATCHING);
            assertThat(service.abortLog(1000).aborts()).hasSize(abortWon + operatorAborted);
        }
        assertThat(reapWon + abortWon).isEqualTo(reapIterations);
        assertThat(service.abortLog(1000).aborts()).hasSize(abortWon + operatorAborted);
        // MAX_LIST_LIMIT, not the default 20: both legs together can win more than 20 aborts.
        assertThat(service.abortLog(ContactSubmissionService.MAX_LIST_LIMIT).aborts())
                .hasSize(abortWon + operatorAborted);
    }

    // ── DOD-10 ─────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("DOD-10: a late worker completion for the aborted generation is ignored")
    void lateWorkerCompletionAfterAbortIsIgnored() {
        AuditJournalService journal = newJournal();
        startService(1, 1, 3, 3);
        service.setAuditJournal(journal);
        // Interrupt-hostile worker: it swallows the abort's interrupt and returns normally later,
        // which is the worst case for the fence.
        dispatcher.swallowInterrupts = true;
        dispatcher.holdGenerations.add(1);

        String id = service.submit(request("k-late", "late completion"), "client-a").id();
        pollUntil(id, ContactStatus.DISPATCHING);
        awaitDispatchStarted(1);
        clock.advance(3);

        ContactSubmissionResponse aborted = service.abort(id, 1, REASON);
        Instant completedAt = aborted.currentAttempt().completedAt();
        Map<String, String> rowsAfterAbort = submissionRowSnapshot();
        int journalSize = journal.size();
        int aborts = service.abortLog(null).aborts().size();

        // The worker now finishes "successfully": the completion carries the aborted generation.
        dispatcher.releaseAll();
        awaitCondition(() -> dispatcher.completedGenerations.contains(1));
        sleepQuietly(100);

        ContactSubmissionResponse after = service.get(id);
        assertThat(after.status()).isEqualTo(ContactStatus.DEAD_LETTERED);
        assertThat(after.currentAttempt().error())
                .isEqualTo(ContactSubmissionService.CONTACT_OPERATOR_ABORTED);
        assertThat(after.currentAttempt().completedAt()).isEqualTo(completedAt);
        assertThat(after.currentAttempt().lastHeartbeatAt()).isNull();
        assertThat(after.currentAttempt().executionLeaseExpiresAt()).isNull();
        assertThat(after.currentAttempt().nextRetryAt()).isNull();
        // Counters, journal and abort log are untouched by the late completion.
        assertThat(pendingAttempts()).isZero();
        assertThat((Object) readField(service, "activeSubmissions")).isEqualTo(Map.of());
        assertThat(journal.size()).isEqualTo(journalSize);
        assertThat(journal.list(10, JournalState.FAILED)).hasSize(1);
        assertThat(journal.list(10, JournalState.FAILED).get(0).errorCode())
                .isEqualTo(ContactSubmissionService.CONTACT_DEAD_LETTERED);
        assertThat(journal.list(10, JournalState.SUCCEEDED)).isEmpty();
        assertThat(journal.list(10, JournalState.PENDING)).isEmpty();
        assertThat(service.abortLog(null).aborts()).hasSize(aborts);
        assertThat(submissionRowSnapshot()).isEqualTo(rowsAfterAbort);
    }

    // ── DOD-11 ─────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("DOD-11: a worker from the aborted generation writes nothing after /redrive "
            + "created attempt+1")
    void abortedGenerationWorkerWritesNothingAfterRedrive() {
        AuditJournalService journal = newJournal();
        startService(1, 1, 3, 3);
        service.setAuditJournal(journal);
        dispatcher.swallowInterrupts = true;
        dispatcher.holdGenerations.add(1);

        String id = service.submit(request("k-redrive", "redrive me"), "client-a").id();
        pollUntil(id, ContactStatus.DISPATCHING);
        awaitDispatchStarted(1);
        ContactSubmissionResponse aborted = service.abort(id, 1, REASON);
        assertThat(aborted.status()).isEqualTo(ContactStatus.DEAD_LETTERED);

        // The existing redrive exit re-opens the row as attempt+1 and dispatches it; that new
        // generation is held too so the state under test stays observable.
        dispatcher.holdGenerations.add(2);
        ContactSubmissionResponse redriven = service.redrive(id);
        assertThat(redriven.attempt()).isEqualTo(2);
        pollUntil(id, ContactStatus.DISPATCHING);
        assertThat(service.get(id).attempt()).isEqualTo(2);
        assertThat(service.get(id).currentAttempt().error()).isNull();

        Map<String, String> rowsBeforeLateCompletion = submissionRowSnapshot();
        int journalSize = journal.size();
        int aborts = service.abortLog(null).aborts().size();

        // Release both parked generations: the old (aborted) worker returns first, then the new
        // generation's worker completes normally.
        dispatcher.releaseAll();
        awaitCondition(() -> dispatcher.completedGenerations.contains(1));
        ContactSubmissionResponse delivered = pollUntil(id, ContactStatus.DELIVERED);
        sleepQuietly(100);

        // The late write of generation 1 changed nothing: attempt 2 is the delivered snapshot.
        assertThat(delivered.attempt()).isEqualTo(2);
        assertThat(delivered.currentAttempt().error()).isNull();
        assertThat(service.get(id).status()).isEqualTo(ContactStatus.DELIVERED);
        assertThat(service.get(id).attempt()).isEqualTo(2);
        assertThat(service.abortLog(null).aborts()).hasSize(aborts);
        assertThat(journal.size()).isEqualTo(journalSize);
        assertThat(journal.list(10, JournalState.SUCCEEDED)).hasSize(1);
        assertThat(journal.list(10, JournalState.FAILED)).hasSize(1);
        assertThat(journal.list(10, JournalState.FAILED).get(0).errorCode())
                .isEqualTo(ContactSubmissionService.CONTACT_DEAD_LETTERED);
        assertThat(journal.list(10, JournalState.PENDING)).isEmpty();
        assertThat(service.abortLog(null).aborts().get(0).submissionId()).isEqualTo(id);
        assertThat(rowsBeforeLateCompletion).isNotEmpty();
    }

    // ── harness ────────────────────────────────────────────────────────────────

    private static ContactSubmissionRequest request(String key, String message) {
        return new ContactSubmissionRequest("Ada", "ada@example.com", message, key);
    }

    /** Waits until the row is terminal, so the winner's write is fully visible. */
    private ContactSubmissionResponse settle(String id) {
        long deadline = System.currentTimeMillis() + 5_000;
        ContactSubmissionResponse snapshot;
        while (true) {
            snapshot = service.get(id);
            if (snapshot.status() == ContactStatus.DELIVERED
                    || snapshot.status() == ContactStatus.DEAD_LETTERED
                    || snapshot.status() == ContactStatus.FAILED) {
                return snapshot;
            }
            if (System.currentTimeMillis() >= deadline) {
                throw new AssertionError("never settled for " + id + ", saw " + snapshot.status());
            }
            sleepQuietly(10);
        }
    }

    /** Lets a re-opened row finish, so the next iteration starts from a quiet registry. */
    private ContactSubmissionResponse drain(String id) {
        long deadline = System.currentTimeMillis() + 5_000;
        ContactSubmissionResponse snapshot = service.get(id);
        while (!dispatcher.completedGenerations.contains(snapshot.attempt())
                && snapshot.status() != ContactStatus.DEAD_LETTERED) {
            if (System.currentTimeMillis() >= deadline) {
                return snapshot;
            }
            sleepQuietly(10);
            snapshot = service.get(id);
        }
        return snapshot;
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

    private int pendingAttempts() {
        return readField(service, "pendingAttempts");
    }

    /** The open journal entry id of one generation, read off the row before the race. */
    @SuppressWarnings("unchecked")
    private String generationEntry(String id, int generation) {
        Map<String, Object> registry = readField(service, "submissions");
        Object row = registry.get(id);
        Map<Integer, String> entries = readField(row, "auditEntryIds");
        String entry = entries.get(generation);
        assertThat(entry).as("journal entry of %s@%d", id, generation).isNotNull();
        return entry;
    }

    /** Every journal entry's id mapped to its state and error, so a close is a visible change. */
    private static Map<String, String> journalSnapshot(AuditJournalService journal) {
        Map<String, String> snapshot = new LinkedHashMap<>();
        for (JournalState state : JournalState.values()) {
            for (AuditEntry entry : journal.list(1000, state)) {
                snapshot.put(entry.id(), state + ":" + entry.errorCode());
            }
        }
        return snapshot;
    }

    /** Ids that appeared or changed state between two snapshots. */
    private static Set<String> journalChanges(Map<String, String> before,
            Map<String, String> after) {
        Set<String> changed = new HashSet<>();
        for (Map.Entry<String, String> entry : after.entrySet()) {
            if (!entry.getValue().equals(before.get(entry.getKey()))) {
                changed.add(entry.getKey());
            }
        }
        return changed;
    }

    /** Waits until the attempt's worker is really inside dispatch. */
    private void awaitDispatchStarted(int generation) {
        awaitCondition(() -> dispatcher.startedGenerations.contains(generation));
    }

    /** Every row's observable state, so a purity assertion is a single map comparison. */
    private Map<String, String> submissionRowSnapshot() {
        Map<String, String> rows = new LinkedHashMap<>();
        Map<String, Object> registry = readField(service, "submissions");
        for (Map.Entry<String, Object> entry : registry.entrySet()) {
            Object row = entry.getValue();
            rows.put(entry.getKey(), readField(row, "status") + "|" + readField(row, "attempt")
                    + "|" + readField(row, "redrives") + "|" + readField(row, "error")
                    + "|" + readField(row, "completedAt") + "|" + readField(row, "nextRetryAt")
                    + "|" + readField(row, "dispatchStarted") + "|" + readField(row, "charged"));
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

    private static AuditJournalService newJournal() {
        return new AuditJournalService(new ObjectMapper(), 5_000, 10_000_000, 60L);
    }

    /**
     * Dispatcher that parks named generations until released and records the completions that ran.
     * With {@link #swallowInterrupts} set it ignores the abort's interrupt and returns normally
     * after the release, which is the late completion the generation fence must discard.
     */
    private static final class RaceDispatcher implements ContactDispatcher {

        final Set<Integer> holdGenerations = ConcurrentHashMap.newKeySet();
        final ConcurrentLinkedQueue<Integer> startedGenerations = new ConcurrentLinkedQueue<>();
        final ConcurrentLinkedQueue<Integer> completedGenerations = new ConcurrentLinkedQueue<>();
        private final ConcurrentLinkedQueue<String> dispatchOrder = new ConcurrentLinkedQueue<>();
        private final Object monitor = new Object();
        private boolean open;
        volatile boolean swallowInterrupts;

        void releaseAll() {
            synchronized (monitor) {
                open = true;
                monitor.notifyAll();
            }
        }

        @Override
        public void dispatch(String submissionId, int generation) throws Exception {
            dispatchOrder.add(submissionId + "@" + generation);
            startedGenerations.add(generation);
            if (holdGenerations.contains(generation)) {
                synchronized (monitor) {
                    while (!open) {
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
