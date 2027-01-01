package com.example.utiltools.scheduling;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.example.utiltools.resilience.CircuitState;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * DOD-01 / DOD-02 / DOD-03 / DOD-04: proves {@code utiltools.scheduling.pass-timeout-ms} bounds
 * every maintenance tick.
 *
 * <ul>
 *   <li>a body blocked on a latch is interrupted at the deadline, recorded as a {@code TIMED_OUT}
 *       failure with the injected clock's instant, and rethrown — the lane is released;</li>
 *   <li>the timeout failure feeds the existing pass circuit, so the pass opens at the failure
 *       threshold and later ticks are refused ({@code skipped}) without invoking the body;</li>
 *   <li>a body that ignores interruption stays alive as one abandoned attempt: further ticks are
 *       counted as {@code overruns} and spawn no thread, and a later healthy tick succeeds once the
 *       abandoned body exits;</li>
 *   <li>a timed-out pass does not hold a maintenance lane: on a single-lane pool a second pass still
 *       completes while the abandoned body is blocked.</li>
 * </ul>
 *
 * <p>Plain JUnit against a real {@link MaintenancePassGuard} with a deterministic {@link Clock}; the
 * deadline is tens of milliseconds so the class stays fast. Every latch is released in
 * {@link #tearDown()} so a failing assertion cannot leak an attempt thread.</p>
 */
@DisplayName("Maintenance pass execution deadline (MaintenancePassTimeoutTest)")
final class MaintenancePassTimeoutTest {

    /** Short deadline: long enough to observe a timeout, short enough for a fast suite. */
    private static final long TIMEOUT_MS = 150L;

    private static final Instant START = Instant.parse("2026-01-01T00:00:00Z");

    private static final String ATTEMPT_THREAD_PREFIX = "maintenance-pass-";

    private final MutableClock clock = new MutableClock(START);
    /** Released by each test (and by {@link #tearDown()}) to let abandoned bodies exit. */
    private final CountDownLatch release = new CountDownLatch(1);
    private MaintenanceTaskScheduler scheduler;

    @AfterEach
    void tearDown() throws Exception {
        release.countDown();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (liveAttemptThreads() > 0 && System.nanoTime() < deadline) {
            Thread.sleep(20L);
        }
        if (scheduler != null) {
            scheduler.shutdown();
            scheduler = null;
        }
    }

    @Test
    @DisplayName("a body blocked past the deadline is interrupted, recorded as a timeout and rethrown")
    void hungBodyIsTimedOutAndRecorded() {
        MaintenancePassGuard guard =
                new MaintenancePassGuard(properties(8, 3), clock);
        MaintenancePass pass = MaintenancePass.CONTACT_REAP_SCHEDULED;
        AtomicInteger calls = new AtomicInteger();
        AtomicReference<Thread> attemptThread = new AtomicReference<>();

        long startedAt = System.nanoTime();
        assertThatThrownBy(() -> guard.run(pass, stubbornBody(calls, attemptThread)))
                .isInstanceOf(PassTimeoutException.class)
                .hasMessageContaining("utiltools.scheduling.pass-timeout-ms=" + TIMEOUT_MS)
                .hasMessageContaining(pass.name());
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);

        assertThat(elapsedMs)
                .as("run waited for the deadline, then returned instead of following the body")
                .isGreaterThanOrEqualTo(TIMEOUT_MS)
                .isLessThan(TIMEOUT_MS + 5_000L);
        assertThat(calls.get()).as("the body ran exactly once").isOne();

        MaintenancePassGuard.PassSnapshot row = row(guard, pass);
        assertThat(row.lastOutcome()).isEqualTo(MaintenancePassGuard.Outcome.TIMED_OUT);
        assertThat(row.timeouts()).isEqualTo(1);
        assertThat(row.failed()).isEqualTo(1);
        assertThat(row.succeeded()).isZero();
        assertThat(row.skipped()).isZero();
        assertThat(row.timeoutMs()).isEqualTo(TIMEOUT_MS);
        assertThat(row.lastTimeoutAt()).isEqualTo(START);
        assertThat(row.lastFailureAt()).isEqualTo(START);
        assertThat(row.consecutiveFailures()).isEqualTo(1);
        assertThat(row.state())
                .as("one timeout is below the threshold of 3").isEqualTo(CircuitState.CLOSED);
        assertThat(row.overrunning())
                .as("the body ignored the interrupt, so it is this pass's abandoned attempt")
                .isTrue();
        assertThat(row.overruns()).isZero();

        assertThat(attemptThread.get()).as("the attempt ran on its own thread").isNotNull();
        assertThat(attemptThread.get().isDaemon())
                .as("attempt threads must be daemons so they cannot block JVM exit").isTrue();
        assertThat(attemptThread.get().getName())
                .startsWith(ATTEMPT_THREAD_PREFIX + pass.name() + "-");
        assertThat(attemptThread.get()).isNotSameAs(Thread.currentThread());
    }

    @Test
    @DisplayName("timeouts feed the pass circuit: once open, ticks are skipped and never invoke the body")
    void timeoutsTripTheCircuitAndRefuseTicks() throws Exception {
        // one failed tick quarantines this pass (pass-failure-threshold=1)
        MaintenancePassGuard guard = new MaintenancePassGuard(properties(8, 1), clock);
        MaintenancePass pass = MaintenancePass.CONTACT_REAP_SCHEDULED;
        AtomicInteger calls = new AtomicInteger();
        AtomicReference<Thread> attemptThread = new AtomicReference<>();

        assertThatThrownBy(() -> guard.run(pass, stubbornBody(calls, attemptThread)))
                .isInstanceOf(PassTimeoutException.class);
        assertThat(row(guard, pass).state())
                .as("the timeout failure opened the pass circuit").isEqualTo(CircuitState.OPEN);

        // release the abandoned body so the circuit, not the overrun guard, decides the next ticks
        release.countDown();
        awaitTrue(() -> !row(guard, pass).overrunning(), "the abandoned attempt exited");

        for (int tick = 0; tick < 2; tick++) {
            guard.run(pass, calls::incrementAndGet);
        }

        assertThat(calls.get()).as("a refused tick never invokes the body").isOne();
        MaintenancePassGuard.PassSnapshot row = row(guard, pass);
        assertThat(row.skipped()).as("exactly one skip per refused tick").isEqualTo(2);
        assertThat(row.lastOutcome()).isEqualTo(MaintenancePassGuard.Outcome.SKIPPED);
        assertThat(row.timeouts()).isEqualTo(1);
        assertThat(row.failed()).isEqualTo(1);
        assertThat(row.succeeded()).isZero();
        assertThat(row.state()).isEqualTo(CircuitState.OPEN);
        assertThat(row.nextProbeAt()).isNotNull();
        assertThat(guard.snapshot().stream().filter(other -> other.pass() != pass))
                .as("no other pass moved off CLOSED")
                .allSatisfy(other -> {
                    assertThat(other.state()).isEqualTo(CircuitState.CLOSED);
                    assertThat(other.timeouts()).isZero();
                    assertThat(other.failed()).isZero();
                });
    }

    @Test
    @DisplayName("an abandoned attempt blocks new attempts for its pass, and recovery resumes once it exits")
    void abandonedAttemptRefusesFurtherAttempts() throws Exception {
        MaintenancePassGuard guard = new MaintenancePassGuard(properties(8, 3), clock);
        MaintenancePass pass = MaintenancePass.AUDIT_JOURNAL_REAP;
        AtomicInteger calls = new AtomicInteger();
        AtomicReference<Thread> attemptThread = new AtomicReference<>();

        assertThatThrownBy(() -> guard.run(pass, stubbornBody(calls, attemptThread)))
                .isInstanceOf(PassTimeoutException.class);
        assertThat(row(guard, pass).overrunning()).isTrue();

        long startedAt = System.nanoTime();
        for (int tick = 0; tick < 3; tick++) {
            guard.run(pass, calls::incrementAndGet);
        }
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);

        assertThat(elapsedMs)
                .as("refused ticks return immediately instead of waiting for another deadline")
                .isLessThan(TIMEOUT_MS);
        assertThat(calls.get()).as("no second attempt was spawned for the pass").isOne();
        MaintenancePassGuard.PassSnapshot row = row(guard, pass);
        assertThat(row.overruns()).isEqualTo(3);
        assertThat(row.overrunning()).isTrue();
        assertThat(row.lastOutcome()).isEqualTo(MaintenancePassGuard.Outcome.OVERRUN);
        assertThat(row.succeeded()).isZero();
        assertThat(row.failed()).as("only the timed-out tick counts as a failure").isEqualTo(1);
        assertThat(row.timeouts()).isEqualTo(1);
        assertThat(row.skipped()).as("overrun ticks never enter the circuit").isZero();
        assertThat(row.state()).isEqualTo(CircuitState.CLOSED);
        assertThat(row.consecutiveFailures()).isEqualTo(1);

        // the abandoned body exits -> the pass recovers on the next tick
        release.countDown();
        awaitTrue(() -> !row(guard, pass).overrunning(), "the abandoned attempt exited");

        guard.run(pass, calls::incrementAndGet);
        MaintenancePassGuard.PassSnapshot recovered = row(guard, pass);
        assertThat(calls.get()).isEqualTo(2);
        assertThat(recovered.succeeded()).isEqualTo(1);
        assertThat(recovered.lastOutcome()).isEqualTo(MaintenancePassGuard.Outcome.SUCCEEDED);
        assertThat(recovered.overrunning()).isFalse();
        assertThat(recovered.consecutiveFailures()).isZero();
        assertThat(recovered.timeouts()).isEqualTo(1);
        assertThat(recovered.overruns()).isEqualTo(3);
    }

    @Test
    @DisplayName("a timed-out pass releases its lane: a second pass runs while the body is still stuck")
    void timedOutPassDoesNotHoldTheLane() throws Exception {
        // one lane only: if the timed-out tick kept its lane, the second pass could never run
        MaintenanceSchedulingProperties properties = properties(1, 3);
        scheduler = new MaintenanceTaskScheduler(properties);
        scheduler.initialize();
        MaintenancePassGuard guard = new MaintenancePassGuard(properties, clock);

        MaintenancePass hung = MaintenancePass.RATE_LIMIT_EVICT_IDLE_BUCKETS;
        AtomicInteger hungCalls = new AtomicInteger();
        AtomicInteger otherCalls = new AtomicInteger();
        AtomicReference<Thread> attemptThread = new AtomicReference<>();
        CountDownLatch hungTickDone = new CountDownLatch(1);
        AtomicReference<Throwable> hungTickFailure = new AtomicReference<>();

        ScheduledFuture<?> hungTick = scheduler.schedule(() -> {
            try {
                guard.run(hung, stubbornBody(hungCalls, attemptThread));
            } catch (Throwable thrown) {
                hungTickFailure.set(thrown);
            } finally {
                hungTickDone.countDown();
            }
        }, Instant.now().plusMillis(1));

        // the lane must come back at the deadline, long before the body is released
        assertThat(hungTickDone.await(TIMEOUT_MS + 5_000L, TimeUnit.MILLISECONDS))
                .as("the scheduler lane was released at the deadline").isTrue();
        assertThat(hungTickFailure.get()).isInstanceOf(PassTimeoutException.class);
        assertThat(row(guard, hung).overrunning()).isTrue();

        ScheduledFuture<?> second = scheduler.schedule(
                () -> guard.run(MaintenancePass.CONTACT_REAP_SCHEDULED,
                        otherCalls::incrementAndGet),
                Instant.now().plusMillis(1));
        // the body increments the counter before the guard records the success row, so wait for
        // both: polling only the counter races the guard's own bookkeeping under load
        awaitTrue(() -> otherCalls.get() == 1
                        && row(guard, MaintenancePass.CONTACT_REAP_SCHEDULED).succeeded() == 1,
                "the second pass completed while the abandoned body was still blocked");

        assertThat(row(guard, MaintenancePass.CONTACT_REAP_SCHEDULED).succeeded()).isEqualTo(1);
        assertThat(row(guard, hung).overrunning())
                .as("the abandoned body was still blocked when the second pass ran").isTrue();
        assertThat(row(guard, hung).timeouts()).isEqualTo(1);
        assertThat(scheduler.poolSize()).isEqualTo(1);
        assertThat(scheduler.activeCount())
                .as("only the second pass occupies the lane; the abandoned body holds none")
                .isLessThanOrEqualTo(1);
    }

    @Test
    @DisplayName("attempt threads are daemons and bounded by MAX_ATTEMPT_THREADS")
    void attemptThreadsAreDaemonsAndBounded() throws Exception {
        MaintenancePassGuard guard = new MaintenancePassGuard(properties(8, 3), clock);
        MaintenancePass[] passes = MaintenancePass.values();
        assertThat(passes.length).isEqualTo(MaintenancePassGuard.MAX_ATTEMPT_THREADS);

        int baseline = liveAttemptThreads();
        for (MaintenancePass pass : passes) {
            AtomicReference<Thread> attemptThread = new AtomicReference<>();
            AtomicInteger calls = new AtomicInteger();
            assertThatThrownBy(() -> guard.run(pass, stubbornBody(calls, attemptThread)))
                    .isInstanceOf(PassTimeoutException.class);
            assertThat(attemptThread.get()).isNotNull();
            assertThat(attemptThread.get().isDaemon()).isTrue();
        }
        assertThat(liveAttemptThreads() - baseline)
                .as("one abandoned attempt per pass, and never more than the cap")
                .isEqualTo(MaintenancePassGuard.MAX_ATTEMPT_THREADS);

        // eight abandoned attempts exist: a further tick spawns no thread and is refused
        AtomicInteger extraCalls = new AtomicInteger();
        AtomicReference<Thread> extraThread = new AtomicReference<>();
        guard.run(passes[0], stubbornBody(extraCalls, extraThread));
        assertThat(extraThread.get()).as("no ninth attempt thread was spawned").isNull();
        assertThat(extraCalls.get()).isZero();
        assertThat(liveAttemptThreads() - baseline)
                .isEqualTo(MaintenancePassGuard.MAX_ATTEMPT_THREADS);
        assertThat(row(guard, passes[0]).overruns()).isEqualTo(1);
        assertThat(row(guard, passes[0]).lastOutcome())
                .isEqualTo(MaintenancePassGuard.Outcome.OVERRUN);
    }

    /** A body that records its thread and then ignores interruption until the latch is released. */
    private Runnable stubbornBody(AtomicInteger calls, AtomicReference<Thread> attemptThread) {
        return () -> {
            calls.incrementAndGet();
            attemptThread.set(Thread.currentThread());
            while (true) {
                try {
                    release.await();
                    return;
                } catch (InterruptedException ignored) {
                    // deliberately stubborn: this is the "hangs forever" body under test
                }
            }
        };
    }

    private static MaintenanceSchedulingProperties properties(int poolSize, int failureThreshold) {
        return new MaintenanceSchedulingProperties(poolSize, "maintenance-", 5, failureThreshold, 1,
                60_000L, 10_000L, TIMEOUT_MS);
    }

    private static MaintenancePassGuard.PassSnapshot row(MaintenancePassGuard guard,
            MaintenancePass pass) {
        return guard.snapshot().stream()
                .filter(snapshot -> snapshot.pass() == pass)
                .findFirst()
                .orElseThrow();
    }

    /** Live {@code maintenance-pass-*} threads in this JVM (attempt threads of every guard). */
    private static int liveAttemptThreads() {
        return (int) Thread.getAllStackTraces().keySet().stream()
                .filter(thread -> thread.getName().startsWith(ATTEMPT_THREAD_PREFIX))
                .count();
    }

    private static void awaitTrue(BooleanSupplier condition, String description)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(20L);
        }
        throw new AssertionError("timed out waiting until " + description);
    }

    /** Deterministic clock: the deadline is wall-clock based, timestamps are not. */
    private static final class MutableClock extends Clock {

        private final Instant now;

        private MutableClock(Instant now) {
            this.now = now;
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
            return now;
        }
    }
}
