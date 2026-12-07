package com.example.utiltools.scheduling;

import com.example.utiltools.resilience.AuditEntry;
import com.example.utiltools.resilience.AuditTrail;
import com.example.utiltools.resilience.CircuitBreaker;
import com.example.utiltools.resilience.CircuitBreakerConfig;
import com.example.utiltools.resilience.CircuitBreakerOpenException;
import com.example.utiltools.resilience.CircuitState;
import com.example.utiltools.resilience.PassResetConflictException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Per-pass quarantine around the eight {@code @Scheduled} maintenance passes (REQ-01 / REQ-04).
 *
 * <p>One {@link CircuitBreaker} named {@value #BREAKER_NAME} carries eight independent
 * CLOSED / OPEN / HALF_OPEN machines, one per {@link MaintenancePass#name() fingerprint}. A pass
 * that throws on {@code utiltools.scheduling.pass-failure-threshold} consecutive ticks moves its own
 * machine to {@code OPEN} and records a {@code QUARANTINE} row in the bounded {@link AuditTrail};
 * while {@code OPEN} every scheduled tick is counted as {@code skipped} and the body is <em>not</em>
 * invoked; after {@code utiltools.scheduling.pass-cooldown-ms} exactly one {@code HALF_OPEN} probe
 * is admitted, and a successful probe closes the pass again.</p>
 *
 * <p>Each tick is bounded by {@code utiltools.scheduling.pass-timeout-ms}: the body runs on a
 * daemon attempt thread named {@code <thread-name-prefix>pass-<PASS>-<n>} while the scheduler lane
 * keeps the breaker admission and waits in {@code join(deadline)}. A body that has not terminated
 * by the deadline is interrupted and turned into a {@link PassTimeoutException} thrown inside the
 * breaker delegate, so the existing failure threshold, cooldown and probe lease quarantine the pass
 * while the lane is released immediately. A body that ignores interruption stays alive as that
 * pass's single <em>abandoned</em> attempt: further ticks are refused and counted as
 * {@code overruns} instead of spawning more threads, and the flag clears when the body exits.</p>
 *
 * <p>The breaker is built here and never exposed as a bean: the application context keeps exactly
 * one {@code CircuitBreaker} bean (INV-2). The guard owns telemetry only — state,
 * {@code consecutiveFailures} and {@code nextProbeAt} are read from the breaker, so the two can
 * never drift. Pass failures are never written into {@code AuditJournalService}: its reaper is one
 * of the guarded passes, so journaling a failure would recurse (INV-6).</p>
 *
 * <p>{@link #run(MaintenancePass, Runnable)} is never invoked from inside a pass body: each of the
 * eight {@code @Scheduled} methods calls it exactly once and no body re-enters the guard. An
 * attempt thread inherits none of the caller's breaker admission, so a nested guarded call would be
 * admitted independently — which is why nesting is forbidden (INV-A).</p>
 *
 * <p>Every timestamp comes from the injected {@link Clock} (INV-7), which keeps cooldown and probe
 * behaviour testable without sleeping.</p>
 */
public final class MaintenancePassGuard {

    /** Breaker name shown in every audit row this guard produces. */
    public static final String BREAKER_NAME = "maintenance-passes";

    /** Bound on the guard's own audit trail; the only audit sink for pass failures (INV-6). */
    public static final int AUDIT_CAPACITY = 128;

    /** Upper bound on {@code recentTransitions} in the status route and in {@link #recentTransitions(int)}. */
    public static final int MAX_RECENT_TRANSITIONS = 20;

    /** Grace given to an interrupted attempt body before it is treated as abandoned (REQ-04). */
    public static final long INTERRUPT_GRACE_MS = 100L;

    /** Shortest operator suspension reason, in characters (REQ-02). */
    public static final int MIN_REASON_LENGTH = 1;

    /** Longest operator suspension reason, in characters (REQ-02). */
    public static final int MAX_REASON_LENGTH = 200;

    /** Longest accepted {@code suspensionId} echo bound on the resume route (REQ-03). */
    public static final int MAX_SUSPENSION_ID_LENGTH = 64;

    /**
     * Cap on simultaneously live attempt threads: at most one live attempt per {@link MaintenancePass}
     * for the eight documented passes, so the ninth concurrent attempt is refused, not spawned (REQ-04).
     */
    public static final int MAX_ATTEMPT_THREADS = 8;

    private final CircuitBreaker breaker;
    private final Clock clock;
    private final long passTimeoutMs;
    private final String attemptThreadPrefix;
    /** Live attempt threads across every pass; capped by {@value #MAX_ATTEMPT_THREADS}. */
    private final AtomicInteger liveAttemptThreads = new AtomicInteger();
    private final AtomicLong attemptSequence = new AtomicLong();
    /** Fixed shape after construction, so concurrent ticks never restructure it (INV-3). */
    private final Map<MaintenancePass, PassState> states = new EnumMap<>(MaintenancePass.class);

    /** Held only by {@link #suspend(String)} / {@link #resume(String)}; never by {@link #run}. */
    private final Object gateLock = new Object();
    /** The process-wide operator gate; {@code null} means "no gate", read once per tick (REQ-01). */
    private volatile Suspension suspension;

    public MaintenancePassGuard(MaintenanceSchedulingProperties properties, Clock clock) {
        Objects.requireNonNull(properties, "properties");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.passTimeoutMs = properties.passTimeoutMs();
        this.attemptThreadPrefix = properties.threadNamePrefix() + "pass-";
        this.breaker = new CircuitBreaker(
                BREAKER_NAME,
                new CircuitBreakerConfig(
                        properties.passFailureThreshold(),
                        properties.passSuccessThreshold(),
                        Duration.ofMillis(properties.passCooldownMs()),
                        Duration.ofMillis(properties.passProbeLeaseMs())),
                new AuditTrail(AUDIT_CAPACITY, clock),
                clock);
        for (MaintenancePass pass : MaintenancePass.values()) {
            states.put(pass, new PassState());
        }
    }

    /** A real guard with the documented defaults, so directly constructed owners stay guarded. */
    public static MaintenancePassGuard defaults() {
        return new MaintenancePassGuard(MaintenanceSchedulingProperties.defaults(), Clock.systemUTC());
    }

    /** The configured per-tick execution deadline, in milliseconds (REQ-01 / REQ-05). */
    public long passTimeoutMs() {
        return passTimeoutMs;
    }

    /**
     * Runs {@code body} under the pass's own circuit, bounded by {@code pass-timeout-ms}.
     *
     * <p>A refused tick (the pass is {@code OPEN}, or its probe lease is taken) is counted as
     * {@code skipped} and the body is not invoked. A tick refused because an earlier attempt for the
     * same pass is still alive — or because the attempt cap is reached — is counted as
     * {@code overrun} and never enters the circuit. A failing body is counted as {@code failed} and
     * rethrown unchanged; a body that outlives the deadline is counted as {@code failed} and
     * {@code timed out} and rethrown as {@link PassTimeoutException}, so the scheduler still logs
     * every tick (INV-5).</p>
     */
    public void run(MaintenancePass pass, Runnable body) {
        Objects.requireNonNull(pass, "pass");
        Objects.requireNonNull(body, "body");
        PassState state = states.get(pass);

        // Row 0 (REQ-01): process-wide operator gate. One volatile read; no lock, no breaker, no
        // counter other than this pass's suspended telemetry.
        Suspension gate = suspension;
        if (gate != null) {
            state.suspended.incrementAndGet();
            state.lastSuspendedAt = clock.instant();
            state.lastOutcome = Outcome.SUSPENDED;
            return;
        }

        // Row 3: a timed-out body for this pass is still alive -> refuse the tick, do not leak threads.
        Attempt abandoned = state.abandoned;
        if (abandoned != null) {
            if (abandoned.isAlive()) {
                state.overruns.incrementAndGet();
                state.lastOutcome = Outcome.OVERRUN;
                return;
            }
            // The abandoned body has exited: normal recovery proceeds.
            if (state.abandoned == abandoned) {
                state.abandoned = null;
            }
        }

        // Row 4: global attempt cap -> refuse the tick before admission, so the circuit stays clean.
        if (liveAttemptThreads.incrementAndGet() > MAX_ATTEMPT_THREADS) {
            liveAttemptThreads.decrementAndGet();
            state.overruns.incrementAndGet();
            state.lastOutcome = Outcome.OVERRUN;
            return;
        }

        boolean[] slotHandedOver = new boolean[1];
        try {
            breaker.execute(pass.name(), () -> {
                Attempt attempt =
                        new Attempt(attemptThreadPrefix + pass.name() + "-"
                                + attemptSequence.incrementAndGet(), state, body, liveAttemptThreads);
                attempt.start();
                slotHandedOver[0] = true;
                runWithinDeadline(pass, state, attempt);
                return null;
            });
            state.succeeded.incrementAndGet();
            state.lastSuccessAt = clock.instant();
            state.lastOutcome = Outcome.SUCCEEDED;
        } catch (CircuitBreakerOpenException refused) {
            state.skipped.incrementAndGet();
            state.lastOutcome = Outcome.SKIPPED;
        } catch (PassTimeoutException timeout) {
            state.failed.incrementAndGet();
            state.timeouts.incrementAndGet();
            Instant failedAt = clock.instant();
            state.lastFailureAt = failedAt;
            state.lastTimeoutAt = failedAt;
            state.lastOutcome = Outcome.TIMED_OUT;
            throw timeout;
        } catch (RuntimeException | Error failure) {
            state.failed.incrementAndGet();
            state.lastFailureAt = clock.instant();
            state.lastOutcome = Outcome.FAILED;
            throw failure;
        } finally {
            // The attempt thread releases its own slot as it dies; a slot whose attempt was never
            // started (refused tick, failed start) or never created (open circuit) is ours.
            if (!slotHandedOver[0]) {
                liveAttemptThreads.decrementAndGet();
            }
        }
    }

    /**
     * Waits at most {@code pass-timeout-ms} for {@code attempt} and translates the outcome: a
     * deadline miss interrupts the body, bounds it as this pass's abandoned attempt and throws
     * {@link PassTimeoutException}; a terminated attempt rethrows the body's own throwable unchanged.
     */
    private void runWithinDeadline(MaintenancePass pass, PassState state, Attempt attempt) {
        try {
            attempt.join(passTimeoutMs);
        } catch (InterruptedException interrupted) {
            // Shutdown interrupted the lane: keep the interrupt flag, but never skip the bookkeeping.
            Thread.currentThread().interrupt();
        }
        if (attempt.isAlive()) {
            attempt.interrupt();
            try {
                attempt.join(INTERRUPT_GRACE_MS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            if (attempt.isAlive()) {
                state.abandoned = attempt;
                if (!attempt.isAlive() && state.abandoned == attempt) {
                    // Died inside the publication window: clear the flag so the pass recovers.
                    state.abandoned = null;
                }
            }
            throw new PassTimeoutException(pass, passTimeoutMs);
        }
        Throwable failure = attempt.failure();
        if (failure == null) {
            return;
        }
        if (failure instanceof RuntimeException runtimeFailure) {
            throw runtimeFailure;
        }
        if (failure instanceof Error error) {
            throw error;
        }
        throw new IllegalStateException("maintenance pass " + pass.name() + " failed", failure);
    }

    /** One row per {@link MaintenancePass}, in enum declaration order; read-only (INV-3). */
    public List<PassSnapshot> snapshot() {
        List<PassSnapshot> rows = new ArrayList<>(MaintenancePass.values().length);
        for (MaintenancePass pass : MaintenancePass.values()) {
            rows.add(snapshot(pass));
        }
        return List.copyOf(rows);
    }

    /** Current audit trail size; always {@code <= auditCapacity()} (INV-4). */
    public int auditSize() {
        return breaker.auditTrail().size();
    }

    /** Audit trail capacity, {@value #AUDIT_CAPACITY}. */
    public int auditCapacity() {
        return breaker.auditTrail().capacity();
    }

    /** Newest-first audit rows (matching {@link com.example.utiltools.resilience.AuditTrail#recent}), clamped to {@code [0, }{@value #MAX_RECENT_TRANSITIONS}{@code ]}. */
    public List<AuditEntry> recentTransitions(int limit) {
        int clamped = Math.max(0, Math.min(limit, MAX_RECENT_TRANSITIONS));
        if (clamped == 0) {
            return List.of();
        }
        return List.copyOf(breaker.auditTrail().recent(clamped));
    }

    /**
     * Operator reset of one quarantined pass (REQ-03 / REQ-07): {@code OPEN} to {@code CLOSED} when
     * the caller's expected state and consecutive-failure count still match.
     *
     * <p>The guard refuses <em>before</em> touching the breaker when an attempt it timed out is
     * still alive: closing the circuit would let the next tick run beside the abandoned body. Every
     * other precondition is the breaker's ({@link CircuitBreaker#reset}); a refusal therefore never
     * moves state, a counter, a timestamp or an audit row.</p>
     *
     * @throws PassResetConflictException when the reset is refused; nothing has been mutated
     */
    public PassSnapshot reset(MaintenancePass pass, CircuitState expectedState,
                              int expectedConsecutiveFailures) {
        Objects.requireNonNull(pass, "pass");
        PassState state = states.get(pass);
        if (state.abandoned != null) {
            throw PassResetConflictException.attemptAlive(pass.name(),
                    breaker.state(pass.name()), breaker.consecutiveFailures(pass.name()));
        }
        breaker.reset(pass.name(), expectedState, expectedConsecutiveFailures);
        state.resets.incrementAndGet();
        state.lastResetAt = clock.instant();
        return snapshot(pass);
    }

    /**
     * Read-only projection of the operator gate (REQ-05): the last three components are {@code null}
     * while no gate is active. Pure projection of a {@code volatile} field — it never locks, never
     * refreshes tick metadata and never moves a counter, so polling stays strictly read-only.
     */
    public SuspensionSnapshot suspension() {
        Suspension active = suspension;
        if (active == null) {
            return new SuspensionSnapshot(false, null, null, null);
        }
        return new SuspensionSnapshot(true, active.suspensionId(), active.suspendedAt(), active.reason());
    }

    /**
     * Closes the process-wide gate (REQ-02): after this returns every arriving tick records
     * {@link Outcome#SUSPENDED} instead of invoking its body or entering the breaker.
     *
     * <p>In-flight work is untouched — no attempt is signalled, interrupted or joined. The call
     * writes only the gate; the breaker, the counters and the audit trail are unchanged.</p>
     *
     * @throws PassSuspensionConflictException when a gate is already active; nothing has been written
     * @throws IllegalArgumentException when {@code reason} is blank or longer than
     *         {@value #MAX_REASON_LENGTH} characters (defensive; the route validates first)
     */
    public SuspensionSnapshot suspend(String reason) {
        if (reason == null || reason.isBlank()
                || reason.length() < MIN_REASON_LENGTH || reason.length() > MAX_REASON_LENGTH) {
            throw new IllegalArgumentException("reason must be "
                    + MIN_REASON_LENGTH + ".." + MAX_REASON_LENGTH + " printable characters");
        }
        synchronized (gateLock) {
            Suspension active = suspension;
            if (active != null) {
                throw PassSuspensionConflictException.alreadySuspended(active.suspendedAt());
            }
            Suspension published = new Suspension(UUID.randomUUID().toString(), clock.instant(), reason);
            suspension = published;
            return new SuspensionSnapshot(true, published.suspensionId(), published.suspendedAt(),
                    published.reason());
        }
    }

    /**
     * Releases the gate (REQ-03): only the exact active {@code suspensionId} is accepted.
     *
     * <p>The success path writes only {@code suspension = null} — no breaker call, no reset, no
     * counter, no audit row — so a pass that was {@code OPEN} before the suspension is still
     * {@code OPEN} with the same {@code consecutiveFailures} and probe timing afterwards.</p>
     *
     * @throws PassSuspensionConflictException when no gate is active or the token does not match
     *         exactly; the gate and every pass row are left byte-identical
     */
    public SuspensionSnapshot resume(String suspensionId) {
        synchronized (gateLock) {
            Suspension active = suspension;
            if (active == null) {
                throw PassSuspensionConflictException.notSuspended();
            }
            if (!active.suspensionId().equals(suspensionId)) {
                throw PassSuspensionConflictException.tokenMismatch(active.suspendedAt());
            }
            suspension = null;
            return new SuspensionSnapshot(false, active.suspensionId(), active.suspendedAt(),
                    active.reason());
        }
    }

    private PassSnapshot snapshot(MaintenancePass pass) {
        PassState state = states.get(pass);
        CircuitState circuitState = breaker.state(pass.name());
        Instant nextProbeAt = circuitState == CircuitState.OPEN ? breaker.resetAt(pass.name()) : null;
        return new PassSnapshot(pass, circuitState, breaker.consecutiveFailures(pass.name()),
                state.lastOutcome, state.lastFailureAt, state.lastSuccessAt, nextProbeAt,
                state.succeeded.get(), state.failed.get(), state.skipped.get(), passTimeoutMs,
                state.timeouts.get(), state.lastTimeoutAt, state.abandoned != null,
                state.overruns.get(), state.resets.get(), state.lastResetAt,
                state.suspended.get(), state.lastSuspendedAt);
    }

    /** What the last admitted, refused or overrun tick did; {@code NONE} until the first tick. */
    public enum Outcome {
        NONE,
        SUCCEEDED,
        FAILED,
        SKIPPED,
        /** The body outlived {@code pass-timeout-ms}; counted as a failure at the deadline. */
        TIMED_OUT,
        /**
         * The tick was refused before admission: either an earlier attempt for this pass is still
         * alive (it ignored interruption) or the {@value #MAX_ATTEMPT_THREADS} attempt cap is reached.
         */
        OVERRUN,
        /**
         * The tick arrived while the process-wide operator gate was active (REQ-01): the body was
         * never invoked, the breaker was never called and only this pass's suspended telemetry moved.
         */
        SUSPENDED
    }

    /** Read-only view of one pass: circuit state plus the guard's telemetry counters. */
    public record PassSnapshot(MaintenancePass pass, CircuitState state, int consecutiveFailures,
            Outcome lastOutcome, Instant lastFailureAt, Instant lastSuccessAt, Instant nextProbeAt,
            long succeeded, long failed, long skipped,
            long timeoutMs, long timeouts, Instant lastTimeoutAt, boolean overrunning,
            long overruns,
            /** Successful operator resets of this pass (REQ-06); refusals never move it. */
            long resets,
            /** Guard-clock instant of the last accepted reset, {@code null} until one is accepted. */
            Instant lastResetAt,
            /** Ticks refused by the process-wide operator gate (REQ-01); resets never move it. */
            long suspended,
            /** Guard-clock instant of the last suspended tick, {@code null} until one is refused. */
            Instant lastSuspendedAt) {
    }

    /** Read-only view of the process-wide operator gate (REQ-05); never mutates anything. */
    public record SuspensionSnapshot(boolean suspended, String suspensionId, Instant suspendedAt,
            String reason) {
    }

    /** Immutable published gate; replace-by-assignment under {@link #gateLock} (REQ-01). */
    private record Suspension(String suspensionId, Instant suspendedAt, String reason) {
    }

    /**
     * Mutable telemetry for one pass. Counters are {@link AtomicLong}s and the timestamp/outcome
     * fields are {@code volatile}, so eight pool lanes can tick concurrently without a guard lock.
     *
     * <p>{@code abandoned} is written by the lane that timed the tick out ({@code null -> Attempt})
     * and cleared by the attempt thread as it dies, or by the next tick once the attempt is dead.</p>
     */
    private static final class PassState {

        private final AtomicLong succeeded = new AtomicLong();
        private final AtomicLong failed = new AtomicLong();
        private final AtomicLong skipped = new AtomicLong();
        private final AtomicLong timeouts = new AtomicLong();
        private final AtomicLong overruns = new AtomicLong();
        private final AtomicLong resets = new AtomicLong();
        private final AtomicLong suspended = new AtomicLong();
        private volatile Instant lastFailureAt;
        private volatile Instant lastSuccessAt;
        private volatile Instant lastTimeoutAt;
        private volatile Instant lastResetAt;
        private volatile Instant lastSuspendedAt;
        private volatile Outcome lastOutcome = Outcome.NONE;
        private volatile Attempt abandoned;
    }

    /**
     * One bounded execution of a pass body: a daemon thread so it can never hold JVM exit or the
     * scheduler's {@code await-termination-seconds} grace (REQ-06).
     *
     * <p>The attempt never touches the breaker, the tick counters or any timestamp — it only stashes
     * the body's {@link Throwable}, clears its own abandoned flag and releases its attempt slot, so
     * exactly one counter moves per tick (INV-C).</p>
     */
    private static final class Attempt extends Thread {

        private final PassState state;
        private final Runnable body;
        private final AtomicInteger liveAttempts;
        private volatile Throwable failure;

        private Attempt(String name, PassState state, Runnable body, AtomicInteger liveAttempts) {
            super(name);
            this.state = state;
            this.body = body;
            this.liveAttempts = liveAttempts;
            setDaemon(true);
        }

        @Override
        public void run() {
            try {
                body.run();
            } catch (Throwable thrown) {
                failure = thrown;
            } finally {
                if (state.abandoned == this) {
                    state.abandoned = null;
                }
                liveAttempts.decrementAndGet();
            }
        }

        private Throwable failure() {
            return failure;
        }
    }
}
