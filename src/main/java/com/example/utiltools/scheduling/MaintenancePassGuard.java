package com.example.utiltools.scheduling;

import com.example.utiltools.resilience.AuditEntry;
import com.example.utiltools.resilience.AuditTrail;
import com.example.utiltools.resilience.CircuitBreaker;
import com.example.utiltools.resilience.CircuitBreakerConfig;
import com.example.utiltools.resilience.CircuitBreakerOpenException;
import com.example.utiltools.resilience.CircuitState;
import com.example.utiltools.resilience.FingerprintResetConflictException;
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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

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
 * {@code overruns} instead of spawning more threads, and the flag clears when the body exits. An
 * abandoned attempt that never exits is released only by the operator-fenced
 * {@link #detachAbandoned(MaintenancePass, String, String)}, which frees its attempt slot exactly
 * once so the pass can admit a fresh body without the old thread ever touching the new one.</p>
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
 *
 * <h2>Concurrency invariants</h2>
 *
 * <p>Five numbered invariants govern both operator gate maps and the attempt-slot budget. Gate state
 * is published by reference replacement under the single {@link #gateLock} monitor, counters are
 * {@link AtomicLong}s, and no second lock exists — so the ordering below is the whole contract.</p>
 *
 * <ul>
 *   <li><strong>INV-GATE-1 (gate mutual exclusion, process-wide first).</strong> At most one
 *       process-wide gate and, per pass, at most one per-pass gate exist; both maps are only ever
 *       replaced by a fresh immutable map under {@code gateLock}. While the process-wide gate is
 *       active it governs all eight passes: {@code suspend(pass, reason)} and a per-pass
 *       {@code resume} with no local gate refuse with
 *       {@link PassSuspensionConflictException.Kind#PROCESS_WIDE_GATE_ACTIVE}, reported <em>before</em>
 *       any per-pass check. The asymmetry is deliberate: releasing an <em>already registered</em>
 *       per-pass gate is still allowed while the global gate is up, so a pass can never be stranded
 *       once the global gate is released.</li>
 *   <li><strong>INV-GATE-2 (no silent gate replacement).</strong> A gate is only ever installed where
 *       none exists and only ever removed by echoing its exact {@code suspensionId}. A second
 *       process-wide {@code suspend} refuses with {@code ALREADY_SUSPENDED}, a second per-pass one
 *       with {@code PASS_ALREADY_SUSPENDED}, and a foreign or stale token refuses with
 *       {@code TOKEN_MISMATCH} — the newer gate stays in place and no id is reissued.</li>
 *   <li><strong>INV-GATE-3 (validation precedes conflict).</strong> {@code reason} is validated
 *       before the gate monitor is entered and before any attempt-slot check, so a blank, oversized
 *       or non-printable reason raises {@link IllegalArgumentException} even when a conflict
 *       ({@code PROCESS_WIDE_GATE_ACTIVE}, {@code NO_ABANDONED_ATTEMPT}, …) also applies.</li>
 *   <li><strong>INV-GATE-4 (attempt-slot release, exactly once).</strong> One slot unit is taken
 *       before an attempt is admitted ({@link #liveAttemptThreads()} never exceeds
 *       {@value #MAX_ATTEMPT_THREADS}); each unit is released exactly once — by the attempt thread as
 *       it dies, by the tick that never handed the slot over, or by {@link #detachAbandoned} — and
 *       the counter never goes below zero. A detached thread's later exit therefore drifts
 *       nothing.</li>
 *   <li><strong>INV-GATE-5 (dead-slot recovery).</strong> The slot is cleared by the attempt thread
 *       itself as it dies ({@code Attempt#run}'s {@code finally}), so a <em>live</em> abandoned
 *       attempt is the only steady state an observer ever sees from the public API: once
 *       {@code Thread#isAlive()} answers {@code false}, the unit has already been released and the
 *       slot already holds {@code null}. One window escapes that self-clear — the publication window
 *       between a lane's {@code abandoned.set(attempt)} and its own dead-slot compare-and-clear,
 *       where a lane that dies (an {@link Error}, say) can leave a terminated attempt published.
 *       {@link #reset} therefore checks only {@code abandoned.get() != null}, alive or not, and
 *       refuses with {@code ATTEMPT_ALIVE}; {@link #detachAbandoned} refuses that same dead slot with
 *       {@code NO_ABANDONED_ATTEMPT} because its live check comes first. Such a slot is reclaimed by
 *       the next tick's compare-and-clear, never by a detach: allowing detach to free a dead slot
 *       would double-release the unit the attempt's own death already released.</li>
 * </ul>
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
     * Longest accepted {@code attemptId}: {@code passName-sequence}, bounded by the longest
     * {@link MaintenancePass} name plus a {@code long} suffix (52 characters documented, 64 accepted).
     */
    public static final int MAX_ATTEMPT_ID_LENGTH = 64;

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
    /** Per-pass gates; immutable snapshot replaced under {@link #gateLock}, one volatile read per tick (REQ-01). */
    private volatile Map<MaintenancePass, Suspension> passSuspensions = Map.of();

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

        // Row 1 (REQ-01): per-pass operator gate. One volatile read of the map reference plus one
        // lookup; no lock, no breaker, no audit row, no counter other than this pass's telemetry.
        Map<MaintenancePass, Suspension> gates = passSuspensions;
        if (gates.get(pass) != null) {
            state.passSuspended.incrementAndGet();
            state.lastPassSuspendedAt = clock.instant();
            state.lastOutcome = Outcome.SUSPENDED;
            return;
        }

        // Row 3: a timed-out body for this pass is still alive -> refuse the tick, do not leak threads.
        Attempt abandoned = state.abandoned.get();
        if (abandoned != null) {
            if (abandoned.isAlive()) {
                state.overruns.incrementAndGet();
                state.lastOutcome = Outcome.OVERRUN;
                return;
            }
            // The abandoned body has exited: normal recovery proceeds.
            state.abandoned.compareAndSet(abandoned, null);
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
                String attemptId = pass.name() + "-" + attemptSequence.incrementAndGet();
                Attempt attempt = new Attempt(attemptThreadPrefix + attemptId, attemptId, state, body,
                        liveAttemptThreads);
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
                state.abandoned.set(attempt);
                if (!attempt.isAlive()) {
                    // Died inside the publication window: clear the flag so the pass recovers.
                    state.abandoned.compareAndSet(attempt, null);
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

    /**
     * Live <em>attached</em> attempt units across every pass, never above
     * {@value #MAX_ATTEMPT_THREADS}. A detached attempt still holds no unit, so this read-only
     * accessor is how slot arithmetic is asserted without counting physical threads.
     */
    public int liveAttemptThreads() {
        return liveAttemptThreads.get();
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
     * <p><strong>INV-GATE-5.</strong> The abandoned slot is checked unconditionally — {@code
     * abandoned.get() != null}, with no {@code isAlive()} test. The attempt thread clears its own slot
     * as it dies, so the check never needs liveness for the steady state; it is unconditional because
     * the one residue that survives the self-clear is a terminated attempt published by a lane that
     * died inside the publication window, and that residue must keep refusing {@code ATTEMPT_ALIVE}
     * until the next tick's compare-and-clear reclaims it. Operators recover a dead slot by waiting one
     * tick — never by detaching it, which refuses {@code NO_ABANDONED_ATTEMPT}.</p>
     *
     * @throws PassResetConflictException when the reset is refused; nothing has been mutated
     */
    public PassSnapshot reset(MaintenancePass pass, CircuitState expectedState,
                              int expectedConsecutiveFailures) {
        Objects.requireNonNull(pass, "pass");
        PassState state = states.get(pass);
        if (state.abandoned.get() != null) {
            throw PassResetConflictException.attemptAlive(pass.name(),
                    breaker.state(pass.name()), breaker.consecutiveFailures(pass.name()));
        }
        try {
            breaker.reset(pass.name(), expectedState, expectedConsecutiveFailures);
        } catch (FingerprintResetConflictException refusal) {
            // The breaker speaks the fingerprint route's vocabulary; this route's contract is the
            // pass vocabulary, so translate one-for-one instead of duplicating the preconditions.
            throw translate(refusal, pass);
        }
        state.resets.incrementAndGet();
        state.lastResetAt = clock.instant();
        return snapshot(pass);
    }

    /**
     * Operator-fenced detach of this pass's abandoned attempt (REQ-02 / REQ-03): clears the
     * abandoned slot, releases that attempt's slot unit exactly once and counts the detach.
     *
     * <p>The slot is compare-and-cleared only when the live abandoned attempt still carries exactly
     * {@code expectedAttemptId}, so a replayed token can never release a newer attempt and two
     * concurrent detaches are single-winner. A pass with no live abandoned attempt, a stale token or
     * an attempt that already exited is refused with no mutation of any kind.</p>
     *
     * <p>Detach is <em>not</em> a circuit transition: the breaker state, {@code consecutiveFailures},
     * the probe deadline, every failure counter and the guard's audit trail are untouched, so the
     * operator's audited step stays the following {@link #reset} ({@code OPERATOR_RESET}). The
     * {@code reason} is validated but never stored or echoed.</p>
     *
     * <p><strong>INV-GATE-3</strong> validates {@code reason} before the slot is even read, so a blank
     * reason is an {@link IllegalArgumentException} even when there is nothing to detach.
     * <strong>INV-GATE-4</strong> releases the slot unit exactly once: the compare-and-clear is the
     * single winner, so a replayed token cannot double-release and the detached thread's own late exit
     * drifts nothing. <strong>INV-GATE-5</strong> refuses a dead slot with
     * {@code NO_ABANDONED_ATTEMPT}: the liveness test precedes the token compare, so the terminated
     * attempt a lane can leave behind in the publication window is reclaimed by the next tick's
     * compare-and-clear and never released a second time here.</p>
     *
     * @throws PassResetConflictException when there is no live abandoned attempt
     *         ({@code NO_ABANDONED_ATTEMPT}) or the token does not match
     *         ({@code ATTEMPT_ID_MISMATCH}); nothing has been mutated
     * @throws IllegalArgumentException when {@code reason} is blank, longer than
     *         {@value #MAX_REASON_LENGTH} characters or not printable (defensive; the route
     *         validates first)
     */
    public PassSnapshot detachAbandoned(MaintenancePass pass, String expectedAttemptId, String reason) {
        Objects.requireNonNull(pass, "pass");
        requirePrintableReason(reason);
        PassState state = states.get(pass);
        synchronized (state.detachLock) {
            Attempt current = state.abandoned.get();
            if (current == null || !current.isAlive()) {
                throw PassResetConflictException.noAbandonedAttempt(pass.name(),
                        breaker.state(pass.name()), breaker.consecutiveFailures(pass.name()));
            }
            if (expectedAttemptId == null || expectedAttemptId.isBlank()
                    || expectedAttemptId.length() > MAX_ATTEMPT_ID_LENGTH
                    || !current.attemptId().equals(expectedAttemptId)) {
                throw PassResetConflictException.attemptIdMismatch(pass.name(),
                        breaker.state(pass.name()), breaker.consecutiveFailures(pass.name()));
            }
            if (!state.abandoned.compareAndSet(current, null)) {
                throw PassResetConflictException.noAbandonedAttempt(pass.name(),
                        breaker.state(pass.name()), breaker.consecutiveFailures(pass.name()));
            }
            current.releaseSlot();
            state.detaches.incrementAndGet();
            state.lastDetachAt = clock.instant();
            return snapshot(pass);
        }
    }

    /**
     * Translates the breaker's fingerprint refusal vocabulary into this route's pass vocabulary,
     * keeping the message and the reported actual/expected values identical.
     */
    private static PassResetConflictException translate(FingerprintResetConflictException refusal,
                                                        MaintenancePass pass) {
        return switch (refusal.reason()) {
            case UNKNOWN_PASS -> PassResetConflictException.unknownPass(pass.name());
            case LIVE_PROBE -> PassResetConflictException.probeLeaseLive(pass.name(),
                    refusal.actualState(), refusal.actualConsecutiveFailures());
            case STATE_MISMATCH -> PassResetConflictException.notOpen(pass.name(),
                    refusal.actualState(), refusal.actualConsecutiveFailures(),
                    refusal.expectedState());
            case COUNT_MISMATCH -> PassResetConflictException.failureCountMismatch(pass.name(),
                    refusal.actualState(), refusal.actualConsecutiveFailures(),
                    refusal.expectedConsecutiveFailures());
        };
    }

    /** Defensive reason bound for {@link #detachAbandoned}: 1..200 printable characters. */
    private static void requirePrintableReason(String reason) {
        if (reason == null || reason.isBlank()
                || reason.length() < MIN_REASON_LENGTH || reason.length() > MAX_REASON_LENGTH) {
            throw new IllegalArgumentException("reason must be "
                    + MIN_REASON_LENGTH + ".." + MAX_REASON_LENGTH + " printable characters");
        }
        for (int i = 0; i < reason.length(); i++) {
            if (Character.isISOControl(reason.charAt(i))) {
                throw new IllegalArgumentException("reason must be "
                        + MIN_REASON_LENGTH + ".." + MAX_REASON_LENGTH + " printable characters");
            }
        }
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
     * <p><strong>INV-GATE-1</strong> makes this the single process-wide gate that governs all eight
     * passes; <strong>INV-GATE-2</strong> forbids replacing it ({@code ALREADY_SUSPENDED}) and
     * <strong>INV-GATE-3</strong> validates {@code reason} before {@code gateLock} is entered.</p>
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
     * <p><strong>INV-GATE-2:</strong> only the exact active {@code suspensionId} releases the gate; a
     * stale token is {@code TOKEN_MISMATCH} and no id is ever reissued. Per-pass gates are untouched —
     * they are released only through {@link #resume(MaintenancePass, String)} (INV-GATE-1).</p>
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

    /**
     * Read-only projection of one pass's own gate (REQ-01): the last three components are
     * {@code null} while no per-pass gate is registered. Never mutates anything.
     */
    public PassSuspensionSnapshot passSuspension(MaintenancePass pass) {
        Objects.requireNonNull(pass, "pass");
        Suspension active = passSuspensions.get(pass);
        if (active == null) {
            return new PassSuspensionSnapshot(pass, false, null, null, null);
        }
        return new PassSuspensionSnapshot(pass, true, active.suspensionId(), active.suspendedAt(),
                active.reason());
    }

    /**
     * Closes one pass's own gate (REQ-01): after this returns every tick for {@code pass} records
     * {@link Outcome#SUSPENDED} instead of invoking its body or entering the breaker.
     *
     * <p>Only the named pass's map entry is written. The process-wide gate stays exactly as it was
     * (and, while it is active, it governs every pass and this call is refused), the breaker, every
     * counter of every pass and the audit trail are untouched.</p>
     *
     * <p><strong>INV-GATE-3</strong> validates {@code reason} first, then <strong>INV-GATE-1</strong>
     * reports the process-wide gate, then the attempt slot is checked and only then the local gate
     * ({@code PROCESS_WIDE_GATE_ACTIVE} → {@code PASS_ATTEMPT_ALIVE} → {@code PASS_ALREADY_SUSPENDED};
     * INV-GATE-2). A refused move writes nothing at all.</p>
     *
     * @throws PassSuspensionConflictException when the process-wide gate is active
     *         ({@code PROCESS_WIDE_GATE_ACTIVE}), the pass still has a live abandoned attempt
     *         ({@code PASS_ATTEMPT_ALIVE}) or a per-pass gate is already registered
     *         ({@code PASS_ALREADY_SUSPENDED}); nothing has been written
     * @throws IllegalArgumentException when {@code reason} is blank, longer than
     *         {@value #MAX_REASON_LENGTH} characters or not printable (defensive; the route
     *         validates first)
     */
    public PassSuspensionSnapshot suspend(MaintenancePass pass, String reason) {
        Objects.requireNonNull(pass, "pass");
        requirePrintableReason(reason);
        synchronized (gateLock) {
            Suspension global = suspension;
            if (global != null) {
                throw PassSuspensionConflictException.processWideGateActive(global.suspendedAt());
            }
            Attempt abandoned = states.get(pass).abandoned.get();
            if (abandoned != null && abandoned.isAlive()) {
                throw PassSuspensionConflictException.passAttemptAlive();
            }
            Suspension active = passSuspensions.get(pass);
            if (active != null) {
                throw PassSuspensionConflictException.passAlreadySuspended(active.suspendedAt());
            }
            Suspension published = new Suspension(UUID.randomUUID().toString(), clock.instant(), reason);
            Map<MaintenancePass, Suspension> next = new EnumMap<>(MaintenancePass.class);
            next.putAll(passSuspensions);
            next.put(pass, published);
            passSuspensions = next;
            return new PassSuspensionSnapshot(pass, true, published.suspensionId(),
                    published.suspendedAt(), published.reason());
        }
    }

    /**
     * Releases one pass's own gate (REQ-01): only the exact active per-pass {@code suspensionId} is
     * accepted, and an id minted for a different pass never matches.
     *
     * <p>The success path removes one map entry and writes nothing else — no breaker call, no reset,
     * no cooldown move, no probe-lease release, no counter, no audit row — so a pass that was
     * {@code OPEN} before the suspension is still {@code OPEN} with the same
     * {@code consecutiveFailures} and probe timing afterwards.</p>
     *
     * <p><strong>INV-GATE-1 asymmetry:</strong> an already registered per-pass gate can be released
     * while the process-wide gate is up — otherwise a pass would be stranded after the global gate is
     * released. The global gate is reported ({@code PROCESS_WIDE_GATE_ACTIVE}) only when there is no
     * local gate to release; <strong>INV-GATE-2</strong> then requires the exact
     * {@code suspensionId} ({@code TOKEN_MISMATCH} otherwise).</p>
     *
     * @throws PassSuspensionConflictException when no per-pass gate is registered for the pass
     *         ({@code PROCESS_WIDE_GATE_ACTIVE} while the global gate is up, otherwise
     *         {@code NOT_SUSPENDED}) or the token does not match ({@code TOKEN_MISMATCH}); every
     *         pass row and both gates are left byte-identical
     */
    public PassSuspensionSnapshot resume(MaintenancePass pass, String suspensionId) {
        Objects.requireNonNull(pass, "pass");
        synchronized (gateLock) {
            Suspension active = passSuspensions.get(pass);
            if (active == null) {
                Suspension global = suspension;
                if (global != null) {
                    throw PassSuspensionConflictException.processWideGateActive(global.suspendedAt());
                }
                throw PassSuspensionConflictException.notSuspended();
            }
            if (!active.suspensionId().equals(suspensionId)) {
                throw PassSuspensionConflictException.tokenMismatch(active.suspendedAt());
            }
            Map<MaintenancePass, Suspension> next = new EnumMap<>(MaintenancePass.class);
            next.putAll(passSuspensions);
            next.remove(pass);
            passSuspensions = next;
            return new PassSuspensionSnapshot(pass, false, active.suspensionId(),
                    active.suspendedAt(), active.reason());
        }
    }

    private PassSnapshot snapshot(MaintenancePass pass) {
        PassState state = states.get(pass);
        CircuitState circuitState = breaker.state(pass.name());
        Instant nextProbeAt = circuitState == CircuitState.OPEN ? breaker.resetAt(pass.name()) : null;
        // One read of the abandoned slot, so the projection can never show an id without overrun.
        Attempt abandoned = state.abandoned.get();
        Suspension ownGate = passSuspensions.get(pass);
        return new PassSnapshot(pass, circuitState, breaker.consecutiveFailures(pass.name()),
                state.lastOutcome, state.lastFailureAt, state.lastSuccessAt, nextProbeAt,
                state.succeeded.get(), state.failed.get(), state.skipped.get(), passTimeoutMs,
                state.timeouts.get(), state.lastTimeoutAt, abandoned != null,
                abandoned == null ? null : abandoned.attemptId(),
                state.overruns.get(), state.resets.get(), state.lastResetAt,
                state.suspended.get(), state.lastSuspendedAt,
                state.detaches.get(), state.lastDetachAt,
                ownGate != null, ownGate == null ? null : ownGate.suspensionId(),
                ownGate == null ? null : ownGate.suspendedAt(),
                ownGate == null ? null : ownGate.reason(),
                state.passSuspended.get(), state.lastPassSuspendedAt);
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
         * The tick arrived while an operator gate — process-wide or per-pass — was active (REQ-01):
         * the body was never invoked, the breaker was never called and only this pass's suspended
         * telemetry moved.
         */
        SUSPENDED
    }

    /** Read-only view of one pass: circuit state plus the guard's telemetry counters. */
    public record PassSnapshot(MaintenancePass pass, CircuitState state, int consecutiveFailures,
            Outcome lastOutcome, Instant lastFailureAt, Instant lastSuccessAt, Instant nextProbeAt,
            long succeeded, long failed, long skipped,
            long timeoutMs, long timeouts, Instant lastTimeoutAt, boolean overrunning,
            /**
             * Identifier of the attempt that is currently this pass's abandoned attempt
             * ({@code passName-sequence}); {@code null} whenever {@link #overrunning()} is false.
             */
            String abandonedAttemptId,
            long overruns,
            /** Successful operator resets of this pass (REQ-06); refusals never move it. */
            long resets,
            /** Guard-clock instant of the last accepted reset, {@code null} until one is accepted. */
            Instant lastResetAt,
            /** Ticks refused by the process-wide operator gate (REQ-01); resets never move it. */
            long suspended,
            /** Guard-clock instant of the last suspended tick, {@code null} until one is refused. */
            Instant lastSuspendedAt,
            /** Accepted {@code POST /passes/{pass}/detach} releases for this pass (REQ-01). */
            long detaches,
            /** Guard-clock instant of the last accepted detach, {@code null} until one is accepted. */
            Instant lastDetachAt,
            /** Whether a per-pass operator gate is currently registered for this pass (REQ-01). */
            boolean passSuspended,
            /** Identifier of that per-pass gate; {@code null} whenever {@link #passSuspended()} is false. */
            String passSuspensionId,
            /** Guard-clock instant that per-pass gate was opened, {@code null} while none is registered. */
            Instant passSuspendedAt,
            /** Operator reason carried by that per-pass gate, {@code null} while none is registered. */
            String passSuspensionReason,
            /** Ticks refused by this pass's own gate; the process-wide gate never moves it. */
            long passSuspendedTicks,
            /** When the last tick was refused by this pass's own gate, {@code null} until one is. */
            Instant lastPassSuspendedAt) {
    }

    /** Read-only view of the process-wide operator gate (REQ-05); never mutates anything. */
    public record SuspensionSnapshot(boolean suspended, String suspensionId, Instant suspendedAt,
            String reason) {
    }

    /** Read-only view of one pass's own operator gate (REQ-01); never mutates anything. */
    public record PassSuspensionSnapshot(MaintenancePass pass, boolean suspended, String suspensionId,
            Instant suspendedAt, String reason) {
    }

    /** Immutable published gate; replace-by-assignment under {@link #gateLock} (REQ-01). */
    private record Suspension(String suspensionId, Instant suspendedAt, String reason) {
    }

    /**
     * Mutable telemetry for one pass. Counters are {@link AtomicLong}s and the timestamp/outcome
     * fields are {@code volatile}, so eight pool lanes can tick concurrently without a guard lock.
     *
     * <p>{@code abandoned} is written by the lane that timed the tick out ({@code null -> Attempt})
     * and cleared by the attempt thread as it dies, by the next tick once the attempt is dead, or by
     * the operator-fenced detach under {@link #detachLock}.</p>
     */
    private static final class PassState {

        private final AtomicLong succeeded = new AtomicLong();
        private final AtomicLong failed = new AtomicLong();
        private final AtomicLong skipped = new AtomicLong();
        private final AtomicLong timeouts = new AtomicLong();
        private final AtomicLong overruns = new AtomicLong();
        private final AtomicLong resets = new AtomicLong();
        private final AtomicLong suspended = new AtomicLong();
        private final AtomicLong passSuspended = new AtomicLong();
        private final AtomicLong detaches = new AtomicLong();
        private volatile Instant lastFailureAt;
        private volatile Instant lastSuccessAt;
        private volatile Instant lastTimeoutAt;
        private volatile Instant lastResetAt;
        private volatile Instant lastSuspendedAt;
        private volatile Instant lastPassSuspendedAt;
        private volatile Instant lastDetachAt;
        private volatile Outcome lastOutcome = Outcome.NONE;
        /** Compare-and-clear slot: only the exact published attempt can be detached or cleared. */
        private final AtomicReference<Attempt> abandoned = new AtomicReference<>();
        /** Serialises detaches of this pass; never taken by {@link #run} on the fast path. */
        private final Object detachLock = new Object();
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

        private final String attemptId;
        private final PassState state;
        private final Runnable body;
        private final AtomicInteger liveAttempts;
        /** Guards the attempt slot against a double release by {@code finally} + detach (REQ-03). */
        private final AtomicBoolean slotReleased = new AtomicBoolean();
        private volatile Throwable failure;

        private Attempt(String name, String attemptId, PassState state, Runnable body,
                        AtomicInteger liveAttempts) {
            super(name);
            this.attemptId = attemptId;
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
                // A no-op once the slot holds another attempt or was already detached (REQ-03).
                state.abandoned.compareAndSet(this, null);
                releaseSlot();
            }
        }

        /** Stable guard-generated identity of this physical attempt ({@code passName-sequence}). */
        private String attemptId() {
            return attemptId;
        }

        /**
         * Exactly one attempt-slot release per physical attempt, whichever of {@code run()}'s
         * {@code finally} and {@code detachAbandoned} arrives first; the other call is a no-op.
         */
        private void releaseSlot() {
            if (slotReleased.compareAndSet(false, true)) {
                liveAttempts.decrementAndGet();
            }
        }

        private Throwable failure() {
            return failure;
        }
    }
}
