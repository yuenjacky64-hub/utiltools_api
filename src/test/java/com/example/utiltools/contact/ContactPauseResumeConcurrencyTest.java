package com.example.utiltools.contact;

import com.example.utiltools.audit.model.AuditEntry;
import com.example.utiltools.audit.model.JournalState;
import com.example.utiltools.audit.service.AuditJournalService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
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
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Deterministic proof of the dispatch-epoch fence (REQ-04): a hand-off queued before a pause and
 * before a same-attempt resume can never reach the dispatcher, while exactly one current-epoch
 * dispatch per attempt does.
 *
 * <p>The worker that would have run the pre-pause hand-off is the test thread itself, driving the
 * service's own {@code runAttempt(submissionId, generation, epoch)} with the epoch the queued
 * {@code LaneEntry} really carried. Nothing depends on winning a thread race: the single worker
 * ticket is parked in the dispatcher, so the resumed entry only runs when the test releases it.</p>
 */
class ContactPauseResumeConcurrencyTest {

    private static final int LEASE_SECONDS = 30;
    private static final String REASON = "operator paused the row";

    private final MutableClock clock = new MutableClock();
    private final List<ContactSubmissionService> services = new ArrayList<>();
    private final List<ParkDispatcher> dispatchers = new ArrayList<>();

    @AfterEach
    void tearDown() {
        dispatchers.forEach(ParkDispatcher::releaseAll);
        services.forEach(ContactSubmissionService::shutdown);
    }

    @Test
    @DisplayName("DOD-05: the hand-off queued before the pause and before the same-attempt resume is "
            + "fenced out, and exactly one current-epoch dispatch invokes the dispatcher and finishes")
    void staleHandoffIsFencedAfterPauseAndSameAttemptResume() throws Exception {
        ParkDispatcher dispatcher = new ParkDispatcher();
        dispatchers.add(dispatcher);
        ContactSubmissionService service = new ContactSubmissionService(dispatcher, 1, 1, 0L, 3,
                LEASE_SECONDS, 1000, 0, clock, 1000, 60_000, 1000, 3, 2);
        services.add(service);
        AuditJournalService journal = new AuditJournalService(new ObjectMapper(), 5_000,
                10_000_000, 60L);
        service.setAuditJournal(journal);

        // One worker, parked in the dispatcher by this row: the target stays a pre-dispatch
        // DISPATCHING row sitting in its lane, i.e. a real queued hand-off.
        ContactSubmissionResponse blocker = service.submit(
                request("k-blocker", "occupies the only worker"), "client-b");
        awaitCondition(() -> Boolean.TRUE.equals(
                readField(row(service, blocker.id()), "dispatchStarted")));
        ContactSubmissionResponse target =
                service.submit(request("k-target", "queued then paused"), "client-a");
        awaitCondition(() -> laneEntriesFor(service, target.id()).size() == 1);

        Object queuedEntry = laneEntriesFor(service, target.id()).get(0);
        int staleEpoch = readField(queuedEntry, "epoch");
        int staleGeneration = readField(queuedEntry, "generation");
        assertThat(staleGeneration).isEqualTo(1);
        String entryId = target.currentAttempt().auditEntryId();

        // Pause the row: the queued entry is withdrawn and the epoch moves on.
        ContactSubmissionResponse paused = service.pause(target.id(), 1, REASON);
        int epochWhilePaused = readField(row(service, target.id()), "dispatchEpoch");
        assertThat(epochWhilePaused).isEqualTo(staleEpoch + 1);
        assertThat(laneEntriesFor(service, target.id())).isEmpty();

        // The old hand-off's worker wakes up now, while the row is PAUSED: fenced out entirely.
        runAttempt(service, target.id(), staleGeneration, staleEpoch);
        assertThat(dispatcher.callsFor(target.id())).isEmpty();
        assertThat(service.get(target.id())).isEqualTo(paused);
        assertThat(pendingAttempts(service)).isEqualTo(1);
        assertThat(journalEntry(journal, entryId, JournalState.PENDING)).isNotNull();

        // Same-attempt resume: a fresh epoch and a fresh lane entry for the same attempt.
        ContactSubmissionResponse resumed = service.resume(target.id(), 1);
        int currentEpoch = readField(row(service, target.id()), "dispatchEpoch");
        assertThat(currentEpoch).isEqualTo(epochWhilePaused + 1);
        assertThat(resumed.status()).isEqualTo(ContactStatus.DISPATCHING);
        assertThat(laneEntriesFor(service, target.id())).extracting(
                entry -> readField(entry, "epoch")).containsExactly(currentEpoch);

        // The pre-pause hand-off runs again after the resume, still carrying the stale epoch.
        Map<String, Object> rowBeforeStaleRun = rowSnapshot(service, target.id());
        Map<String, String> journalBeforeStaleRun = journalSnapshot(journal);
        runAttempt(service, target.id(), staleGeneration, staleEpoch);
        runAttempt(service, target.id(), staleGeneration, epochWhilePaused);
        assertThat(dispatcher.callsFor(target.id())).isEmpty();
        assertThat(rowSnapshot(service, target.id())).isEqualTo(rowBeforeStaleRun);
        assertThat(journalSnapshot(journal)).isEqualTo(journalBeforeStaleRun);
        assertThat(pendingAttempts(service)).isEqualTo(2);
        assertThat(activeSubmissionsOf(service, "client-a")).isEqualTo(1);

        // Release the parked worker: only the current-epoch entry is ever handed to the dispatcher.
        dispatcher.releaseAll();
        awaitCondition(() -> service.get(target.id()).status() == ContactStatus.DELIVERED);

        assertThat(dispatcher.callsFor(target.id())).containsExactly(target.id() + "@1");
        assertThat(dispatcher.callsFor(blocker.id())).containsExactly(blocker.id() + "@1");
        assertThat(journalEntry(journal, entryId, JournalState.SUCCEEDED)).isNotNull();
        assertThat(journal.list(1000, JournalState.FAILED)).isEmpty();
        assertThat(activeSubmissionsOf(service, "client-a")).isZero();
        awaitCondition(() -> pendingAttempts(service) == 0);

        // A late stale hand-off after completion is still a no-op on the terminal row.
        Map<String, Object> rowAfterDelivery = rowSnapshot(service, target.id());
        Map<String, String> journalAfterDelivery = journalSnapshot(journal);
        runAttempt(service, target.id(), staleGeneration, staleEpoch);
        assertThat(rowSnapshot(service, target.id())).isEqualTo(rowAfterDelivery);
        assertThat(journalSnapshot(journal)).isEqualTo(journalAfterDelivery);
        assertThat(dispatcher.callsFor(target.id())).containsExactly(target.id() + "@1");
        assertThat(dispatcher.totalCallsFor(target.id())).isEqualTo(1);
    }

    @Test
    @DisplayName("DOD-05: a resume refused by a closed gate leaves no current-epoch entry behind, so "
            + "the released worker dispatches nothing at all")
    void refusedResumeQueuesNoCurrentEpochEntry() {
        ParkDispatcher dispatcher = new ParkDispatcher();
        dispatchers.add(dispatcher);
        ContactSubmissionService service = new ContactSubmissionService(dispatcher, 1, 1, 0L, 3,
                LEASE_SECONDS, 1000, 0, clock, 1000, 60_000, 1000, 3, 2);
        services.add(service);
        AuditJournalService journal = new AuditJournalService(new ObjectMapper(), 5_000,
                10_000_000, 60L);
        service.setAuditJournal(journal);

        ContactSubmissionResponse blocker = service.submit(
                request("k-blocker-2", "occupies the only worker"), "client-b");
        awaitCondition(() -> Boolean.TRUE.equals(
                readField(row(service, blocker.id()), "dispatchStarted")));
        ContactSubmissionResponse target =
                service.submit(request("k-target-2", "pause then refused resume"), "client-a");
        awaitCondition(() -> laneEntriesFor(service, target.id()).size() == 1);

        service.pause(target.id(), 1, REASON);
        String suspension = service.suspendDispatch("relay maintenance").suspensionId();
        try {
            service.resume(target.id(), 1);
            throw new AssertionError("a closed dispatch gate must refuse the resume");
        } catch (ContactDispatchSuspendedException expected) {
            // the refusal is the point of this test
        }
        assertThat(laneEntriesFor(service, target.id())).isEmpty();
        assertThat(pendingAttempts(service)).isEqualTo(1);
        service.resumeDispatch(suspension);

        // The worker is free now, but a PAUSED row owns no entry: nothing is dispatched for it.
        dispatcher.releaseAll();
        awaitCondition(() -> service.get(blocker.id()).status() == ContactStatus.DELIVERED);
        sleepQuietly(200);
        assertThat(dispatcher.callsFor(target.id())).isEmpty();
        assertThat(service.get(target.id()).status()).isEqualTo(ContactStatus.PAUSED);
        assertThat(journal.list(1000, JournalState.FAILED)).isEmpty();
    }

    // ── harness ────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("DOD-07: a resume racing the reaper at the inclusive pause boundary produces "
            + "exactly one terminal write, one quota release and one journal close")
    void resumeRacingReaperAtPauseBoundaryHasExactlyOneWinner() throws Exception {
        for (int round = 0; round < 6; round++) {
            ParkDispatcher dispatcher = new ParkDispatcher();
            dispatchers.add(dispatcher);
            ContactSubmissionService service = new ContactSubmissionService(dispatcher, 1, 1, 0L,
                    3, LEASE_SECONDS, 1000, 0, clock, 1000, 60_000, 1000, 3, 2, 100, 0, 5, 0, 1, 0,
                    0, 30_000, 1024, 10);
            services.add(service);
            AuditJournalService journal = new AuditJournalService(new ObjectMapper(), 5_000,
                    10_000_000, 60L);
            service.setAuditJournal(journal);

            ContactSubmissionResponse blocker = service.submit(
                    request("k-race-blocker-" + round, "occupies the only worker"), "client-b");
            awaitCondition(() -> Boolean.TRUE.equals(
                    readField(row(service, blocker.id()), "dispatchStarted")));
            ContactSubmissionResponse target = service.submit(
                    request("k-race-target-" + round, "paused into the boundary"), "client-a");
            awaitCondition(() -> laneEntriesFor(service, target.id()).size() == 1);
            ContactSubmissionResponse paused = service.pause(target.id(), 1, REASON);
            String entryId = paused.currentAttempt().auditEntryId();

            // The inclusive boundary is the race point: both writers observe the same instant.
            clock.advance(10);
            CountDownLatch go = new CountDownLatch(1);
            AtomicReference<Throwable> resumeFailure = new AtomicReference<>();
            Thread resumer = new Thread(() -> {
                awaitQuietly(go);
                try {
                    service.resume(target.id(), 1);
                } catch (Throwable failure) {
                    resumeFailure.set(failure);
                }
            });
            Thread reaper = new Thread(() -> {
                awaitQuietly(go);
                service.reapExpiredPauses();
            });
            resumer.start();
            reaper.start();
            go.countDown();
            resumer.join(10_000);
            reaper.join(10_000);
            assertThat(resumer.isAlive()).as("round %s resume finished", round).isFalse();
            assertThat(reaper.isAlive()).as("round %s reaper finished", round).isFalse();

            Throwable failure = resumeFailure.get();
            if (failure != null) {
                // The loser of the race sees either a row it expired itself or an already
                // terminal row: both are the same bounded 409 CONTACT_TRANSITION_CONFLICT.
                assertThat(failure).isInstanceOf(ContactTransitionConflictException.class);
                assertThat(failure.getMessage()).satisfiesAnyOf(
                        message -> assertThat(message)
                                .contains(ContactSubmissionService.CONTACT_PAUSE_EXPIRED),
                        message -> assertThat(message)
                                .contains("may only be resumed while PAUSED"));
            }
            // The loser observed a row it could no longer transition: a second sweep is a no-op.
            assertThat(service.reapExpiredPauses()).as("round %s second sweep", round).isZero();
            assertThat(laneEntriesFor(service, target.id())).as("round %s lanes", round).isEmpty();

            dispatcher.releaseAll();
            awaitCondition(() -> isTerminal(service.get(target.id()).status()));

            assertThat(service.get(target.id()).pausedAt()).isNull();
            assertThat(service.get(target.id()).pauseReason()).isNull();
            if (failure == null) {
                // The resume won: one dispatch, one successful close, no pause-expiry write.
                assertThat(service.get(target.id()).status()).isEqualTo(ContactStatus.DELIVERED);
                assertThat(dispatcher.callsFor(target.id())).hasSize(1);
                assertThat(journal.list(1000, JournalState.FAILED)).isEmpty();
            } else {
                // The reaper won: no dispatch at all, one CONTACT_PAUSE_EXPIRED close.
                assertThat(service.get(target.id()).status()).isEqualTo(ContactStatus.FAILED);
                assertThat(service.get(target.id()).currentAttempt().error())
                        .isEqualTo(ContactSubmissionService.CONTACT_PAUSE_EXPIRED);
                assertThat(dispatcher.callsFor(target.id())).isEmpty();
                assertThat(journal.list(1000, JournalState.FAILED)).hasSize(1);
            }
            // Exactly one quota release (no double release, no leak) and one journal close.
            assertThat(activeSubmissionsOf(service, "client-a")).isZero();
            awaitCondition(() -> pendingAttempts(service) == 0);
            int closes = 0;
            for (JournalState state : JournalState.values()) {
                if (state == JournalState.PENDING) {
                    continue;
                }
                for (AuditEntry entry : journal.list(1000, state)) {
                    if (entry.id().equals(entryId)) {
                        closes++;
                    }
                }
            }
            assertThat(closes).as("round %s journal closes for %s", round, entryId).isEqualTo(1);
            assertThat(journal.list(1000, JournalState.PENDING)).isEmpty();
        }
    }


    /** One ordinary attempt hand-off, driven exactly the way {@code handOff} drives it. */
    private static void runAttempt(ContactSubmissionService service, String id, int generation,
            int epoch) throws Exception {
        Method method = ContactSubmissionService.class.getDeclaredMethod("runAttempt",
                String.class, int.class, int.class);
        method.setAccessible(true);
        method.invoke(service, id, generation, epoch);
    }

    private static ContactSubmissionRequest request(String key, String message) {
        return new ContactSubmissionRequest("Ada", "ada@example.com", message, key);
    }

    private Object row(ContactSubmissionService service, String id) {
        Map<String, Object> registry = readField(service, "submissions");
        Object row = registry.get(id);
        assertThat(row).as("row %s", id).isNotNull();
        return row;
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

    private Map<String, Object> rowSnapshot(ContactSubmissionService service, String id) {
        Object row = row(service, id);
        Map<String, Object> snapshot = new LinkedHashMap<>();
        for (String field : new String[] {"status", "attempt", "dispatchEpoch", "pausedAt",
                "pauseReason", "pendingHeld", "charged", "lastHeartbeatAt",
                "executionLeaseExpiresAt", "deadlineAt", "error", "dispatchStarted",
                "completedAt"}) {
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

    private static void awaitCondition(BooleanSupplier condition) {
        long deadline = System.currentTimeMillis() + 10_000;
        while (!condition.getAsBoolean()) {
            if (System.currentTimeMillis() >= deadline) {
                throw new AssertionError("condition never matched");
            }
            sleepQuietly(10);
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

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new AssertionError("latch never opened");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    private static boolean isTerminal(ContactStatus status) {
        return status == ContactStatus.DELIVERED || status == ContactStatus.FAILED
                || status == ContactStatus.DEAD_LETTERED;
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

    /** Parks every dispatch until {@link #releaseAll()}, and records every call it saw. */
    private static final class ParkDispatcher implements ContactDispatcher {

        private final ConcurrentLinkedQueue<String> calls = new ConcurrentLinkedQueue<>();
        private volatile CountDownLatch open = new CountDownLatch(1);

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

        int totalCallsFor(String submissionId) {
            return callsFor(submissionId).size();
        }

        @Override
        public void dispatch(String submissionId, int generation) throws Exception {
            calls.add(submissionId + "@" + generation);
            if (!open.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("park timed out for " + submissionId);
            }
        }
    }

    /** Mutable clock: every lease, heartbeat and pause stamp comes from it. */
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
