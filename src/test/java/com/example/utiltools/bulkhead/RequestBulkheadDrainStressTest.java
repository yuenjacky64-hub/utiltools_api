package com.example.utiltools.bulkhead;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Bounded concurrent stress coverage for the drain gate (REQ-02, REQ-06, DOD-02).
 *
 * <p>Eight admission workers race a single operator that alternates {@code suspend}/{@code resume}
 * for a bounded wall-clock window. Three invariants are checked as they happen:</p>
 *
 * <ol>
 *   <li><b>No admission linearizes while the gate is closed.</b> The operator brackets each closed
 *       window {@code [ts, tr]} with {@link System#nanoTime()} (comparable across threads). Any
 *       admission call whose <em>whole</em> execution {@code [t0, t1]} falls inside a closed window
 *       must have been answered {@code DRAINING}; a grant recorded with {@code ts <= t0 && t1 <= tr}
 *       is reported as a violation.</li>
 *   <li><b>No permit is granted past {@code maxConcurrent}.</b> Workers count held permits on entry
 *       and on exit, so the high-water mark of held permits may never exceed the bound, and every
 *       observed snapshot must satisfy {@code active <= maxConcurrent} and
 *       {@code active + available == maxConcurrent}.</li>
 *   <li><b>Every granted permit is released exactly once.</b> Every {@code ADMITTED} outcome holds
 *       its permit for a moment and releases it once (a fraction deliberately release a second
 *       time, which must be a no-op). At quiesce, {@code granted == released == admittedTotal} and
 *       {@code active == 0}.</li>
 * </ol>
 *
 * <p>Counter accounting is closed too: every non-admitted attempt increments {@code rejectedTotal}
 * exactly once, so {@code rejectedTotal == full + draining}.</p>
 */
@DisplayName("RequestBulkhead drain gate concurrency")
class RequestBulkheadDrainStressTest {

    private static final int MAX_CONCURRENT = 4;
    private static final int WORKERS = 8;
    private static final Duration RACE_WINDOW = Duration.ofMillis(300);

    @Test
    @DisplayName("admit, release, suspend and resume race without a leak, an over-grant or a late grant")
    void admitReleaseSuspendAndResumeRaceSafely() throws Exception {
        BulkheadProperties properties = new BulkheadProperties(true, MAX_CONCURRENT, 0L);
        RequestBulkhead bulkhead = new RequestBulkhead(properties);

        Queue<long[]> grantedIntervals = new ConcurrentLinkedQueue<>();
        Queue<long[]> closedWindows = new ConcurrentLinkedQueue<>();
        Queue<String> violations = new ConcurrentLinkedQueue<>();

        AtomicInteger granted = new AtomicInteger();
        AtomicInteger released = new AtomicInteger();
        AtomicInteger inFlight = new AtomicInteger();
        AtomicInteger maxInFlight = new AtomicInteger();
        AtomicInteger fullOutcomes = new AtomicInteger();
        AtomicInteger drainingOutcomes = new AtomicInteger();
        AtomicInteger suspensions = new AtomicInteger();
        AtomicReference<Throwable> failure = new AtomicReference<>();

        AtomicBoolean stop = new AtomicBoolean();
        CountDownLatch start = new CountDownLatch(1);

        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < WORKERS; i++) {
            String key = "client-" + i;
            boolean doubleRelease = i % 3 == 0;
            Thread worker = new Thread(() -> {
                try {
                    start.await(5, TimeUnit.SECONDS);
                    int iteration = 0;
                    while (!stop.get()) {
                        iteration++;
                        long t0 = System.nanoTime();
                        RequestBulkhead.Admission admission = bulkhead.admit(key);
                        long t1 = System.nanoTime();

                        switch (admission.outcome()) {
                            case ADMITTED -> {
                                granted.incrementAndGet();
                                int held = inFlight.incrementAndGet();
                                maxInFlight.accumulateAndGet(held, Math::max);
                                if (held > MAX_CONCURRENT) {
                                    violations.add("held permits " + held + " exceed maxConcurrent "
                                            + MAX_CONCURRENT);
                                }
                                grantedIntervals.add(new long[] {t0, t1});

                                RequestBulkhead.Snapshot snapshot = bulkhead.snapshot();
                                if (snapshot.active() > MAX_CONCURRENT) {
                                    violations.add("active " + snapshot.active()
                                            + " exceeds maxConcurrent " + MAX_CONCURRENT);
                                }
                                if (snapshot.active() + snapshot.available()
                                        != snapshot.maxConcurrent()) {
                                    violations.add("active " + snapshot.active() + " + available "
                                            + snapshot.available() + " != maxConcurrent "
                                            + snapshot.maxConcurrent());
                                }
                                if (snapshot.active() < 0) {
                                    violations.add("active went negative: " + snapshot.active());
                                }

                                Thread.onSpinWait();
                                inFlight.decrementAndGet();
                                RequestBulkhead.Permit permit = admission.permit();
                                permit.release();
                                released.incrementAndGet();
                                if (doubleRelease && iteration % 4 == 0) {
                                    // release() is idempotent: a duplicate must change nothing.
                                    permit.release();
                                    RequestBulkhead.Snapshot afterDuplicate = bulkhead.snapshot();
                                    if (afterDuplicate.active() < 0) {
                                        violations.add("duplicate release pushed active negative");
                                    }
                                }
                            }
                            case FULL -> fullOutcomes.incrementAndGet();
                            case DRAINING -> drainingOutcomes.incrementAndGet();
                            default -> violations.add("unexpected outcome: " + admission.outcome());
                        }
                    }
                } catch (Throwable ex) {
                    failure.compareAndSet(null, ex);
                }
            }, "drain-stress-worker-" + i);
            threads.add(worker);
            worker.start();
        }

        Thread operator = new Thread(() -> {
            try {
                start.await(5, TimeUnit.SECONDS);
                long deadline = System.nanoTime() + RACE_WINDOW.toNanos();
                int epoch = 0;
                while (System.nanoTime() < deadline) {
                    BulkheadDrainGateResponse gate;
                    try {
                        gate = bulkhead.suspendDrain("stress fence " + epoch);
                    } catch (BulkheadDrainConflictException ex) {
                        violations.add("unexpected suspend conflict: " + ex.kind());
                        continue;
                    }
                    epoch++;
                    suspensions.incrementAndGet();
                    long closedFrom = System.nanoTime();

                    // Hold the gate closed long enough for admissions to be fully contained in the
                    // window, so the containment check below is exercised rather than vacuous.
                    long closedUntil = System.nanoTime() + 60_000L;
                    while (System.nanoTime() < closedUntil) {
                        Thread.onSpinWait();
                    }
                    long closedTo = System.nanoTime();
                    closedWindows.add(new long[] {closedFrom, closedTo});

                    bulkhead.resumeDrain(gate.drainId());
                    Thread.onSpinWait();
                }
            } catch (Throwable ex) {
                failure.compareAndSet(null, ex);
            }
        }, "drain-stress-operator");
        operator.start();

        start.countDown();
        operator.join(TimeUnit.SECONDS.toMillis(20));
        stop.set(true);
        for (Thread worker : threads) {
            worker.join(TimeUnit.SECONDS.toMillis(20));
            assertThat(worker.isAlive()).as("worker %s finished", worker.getName()).isFalse();
        }
        assertThat(failure.get()).as("no thread failed").isNull();

        // ---- invariant 1: no admission linearizes inside a closed window ------------------------
        long containedGrants = 0;
        for (long[] grant : grantedIntervals) {
            for (long[] window : closedWindows) {
                if (window[0] <= grant[0] && grant[1] <= window[1]) {
                    containedGrants++;
                }
            }
        }
        assertThat(containedGrants)
                .as("a grant whose whole admit call ran inside a closed window would be a violation")
                .isZero();
        assertThat(violations).isEmpty();

        // ---- invariant 2: no over-grant --------------------------------------------------------
        assertThat(maxInFlight.get())
                .as("held permits never exceeded maxConcurrent")
                .isLessThanOrEqualTo(MAX_CONCURRENT)
                .isPositive();

        // ---- invariant 3: every granted permit released exactly once ---------------------------
        RequestBulkhead.Snapshot quiesced = bulkhead.snapshot();
        assertThat(granted.get()).isPositive();
        assertThat(released.get()).isEqualTo(granted.get());
        assertThat(quiesced.active()).as("no permit leaked").isZero();
        assertThat(quiesced.available()).isEqualTo(MAX_CONCURRENT);
        assertThat(quiesced.active() + quiesced.available()).isEqualTo(quiesced.maxConcurrent());
        assertThat(quiesced.waiting()).isZero();
        assertThat(quiesced.admittedTotal()).isEqualTo(granted.get());
        assertThat(quiesced.quarantinedClients())
                .as("a drain or a capacity refusal must never quarantine a client here")
                .isZero();
        assertThat(quiesced.draining()).as("the operator resumed after every suspend").isFalse();
        assertThat(quiesced.drainId()).isNull();

        // Counter accounting: every non-admitted attempt counted exactly one rejection.
        assertThat(quiesced.rejectedTotal())
                .isEqualTo((long) fullOutcomes.get() + drainingOutcomes.get());
        assertThat(suspensions.get()).as("the gate really did close repeatedly").isPositive();
        assertThat(drainingOutcomes.get())
                .as("admissions really did arrive while the gate was closed")
                .isPositive();
        assertThat(granted.get()).as("admissions really did succeed while the gate was open")
                .isPositive();
    }
}
