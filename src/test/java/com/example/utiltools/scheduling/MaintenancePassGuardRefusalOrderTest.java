package com.example.utiltools.scheduling;

import com.example.utiltools.common.ApiResponse;
import com.example.utiltools.common.GlobalExceptionHandler;
import com.example.utiltools.resilience.CircuitState;
import com.example.utiltools.resilience.PassResetConflictException;
import com.example.utiltools.scheduling.MaintenancePassGuard.PassSnapshot;
import com.example.utiltools.scheduling.MaintenancePassGuard.PassSuspensionSnapshot;
import com.example.utiltools.scheduling.MaintenancePassGuard.SuspensionSnapshot;
import com.example.utiltools.scheduling.PassSuspensionConflictException.Kind;
import java.lang.reflect.Field;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.InstanceOfAssertFactories.MAP;

/**
 * The executed half of the {@code MaintenancePassGuard} gate invariants documented as
 * {@code INV-GATE-1..5} in its JavaDoc (REQ-02): every refusal branch, in the documented
 * <em>order</em>, with the state it promises not to move.
 *
 * <p>Where {@code MaintenancePassSuspensionTest} proves the per-pass routes end to end, this class
 * drives the guard API directly so each refusal can be observed with the other causes still armed:
 * the process-wide gate reported before a live abandoned attempt ({@code INV-GATE-1}), the attempt
 * slot before the local gate ({@code INV-GATE-2}), the reason validated before either of them
 * ({@code INV-GATE-3}), the slot released exactly once ({@code INV-GATE-4}), and a slot that is no
 * longer live refused rather than detached ({@code INV-GATE-5}).</p>
 *
 * <p>Every refusal assertion is a two-part claim: the bounded kind and gate instant the caller sees,
 * and the 409 {@code PASS_SUSPENSION_CONFLICT} / {@code PASS_RESET_CONFLICT} mapping the handler
 * produces — then a byte-identical guard snapshot, gate projection, audit-trail size and
 * {@code liveAttemptThreads()} reading compared with the state captured <em>before</em> the call
 * (DOD-06).</p>
 */
@DisplayName("Maintenance pass guard refusal order and post-conditions (MaintenancePassGuardRefusalOrderTest)")
final class MaintenancePassGuardRefusalOrderTest {

    private static final MaintenancePass PASS = MaintenancePass.AUDIT_JOURNAL_REAP;
    private static final MaintenancePass OTHER = MaintenancePass.JOBS_EVICT_EXPIRED_JOBS;
    private static final Instant START = Instant.parse("2026-01-01T00:00:00Z");
    /** Short enough to abandon an attempt quickly, long enough that a fast body always finishes. */
    private static final long TIMEOUT_MS = 120L;
    private static final int FAILURE_THRESHOLD = 3;

    private final MutableClock clock = new MutableClock(START);
    /** Every latch is released by {@link #tearDown()} so a failing assertion cannot leak a thread. */
    private final List<CountDownLatch> latches = new CopyOnWriteArrayList<>();
    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    private MaintenancePassGuard guard;

    @BeforeEach
    void setUp() {
        guard = new MaintenancePassGuard(properties(FAILURE_THRESHOLD), clock);
    }

    @AfterEach
    void tearDown() throws Exception {
        for (CountDownLatch latch : latches) {
            latch.countDown();
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (guard.liveAttemptThreads() > 0 && System.nanoTime() < deadline) {
            Thread.sleep(20L);
        }
    }

    @Test
    @DisplayName("INV-GATE-1: the process-wide gate is reported before the pass's own gate")
    void shouldRefusePerPassSuspendWithProcessWideGateActiveFirst() {
        PassSuspensionSnapshot passGate = guard.suspend(PASS, "incident: reaper runaway");
        SuspensionSnapshot global = guard.suspend("deploy freeze");

        // Both causes are armed; the global gate is the one the caller must be told about, and it
        // carries the instant the governing gate was opened.
        PassSuspensionConflictException thrown = assertRefused(
                () -> guard.suspend(PASS, "too late"), Kind.PROCESS_WIDE_GATE_ACTIVE,
                global.suspendedAt());
        assertThat(thrown).hasMessageContaining("the process-wide gate is active");

        // The already-registered per-pass gate is still exactly the one from before the refusal.
        assertThat(guard.passSuspension(PASS).suspensionId()).isEqualTo(passGate.suspensionId());
        assertThat(guard.passSuspension(PASS).suspendedAt()).isEqualTo(START);
        assertThat(guard.passSuspension(PASS).reason()).isEqualTo("incident: reaper runaway");
        assertThat(guard.suspension().suspensionId()).isEqualTo(global.suspensionId());
        assertThat(guard.liveAttemptThreads()).isZero();
    }

    @Test
    @DisplayName("INV-GATE-2: a pass whose timed-out attempt is still alive cannot be gated")
    void shouldRefusePerPassSuspendWhenTheAbandonedAttemptIsAlive() {
        Abandoned abandoned = abandonAttempt();
        PassSnapshot before = row();
        assertThat(before.overrunning()).isTrue();
        assertThat(before.state()).isEqualTo(CircuitState.CLOSED);
        assertThat(before.consecutiveFailures()).isEqualTo(1);

        PassSuspensionConflictException thrown = assertRefused(
                () -> guard.suspend(PASS, "wedged"), Kind.PASS_ATTEMPT_ALIVE, null);
        assertThat(thrown).hasMessageContaining("detach it before suspending");

        // A refusal that carries no gate instant never opens a gate either.
        PassSuspensionSnapshot own = guard.passSuspension(PASS);
        assertThat(own.suspended()).isFalse();
        assertThat(own.suspensionId()).isNull();
        assertThat(own.suspendedAt()).isNull();
        assertThat(row().abandonedAttemptId())
                .as("the refusal left the live slot published under the same token")
                .isEqualTo(abandoned.attemptId());
    }

    @Test
    @DisplayName("INV-GATE-1/2: the refusal the caller sees follows the documented order")
    void shouldReportProcessWideGateActiveBeforeAttemptAliveAndAlreadySuspended() {
        Abandoned abandoned = abandonAttempt();

        // Row 4 over row 5: the process-wide gate governs all eight passes, so it is reported first.
        SuspensionSnapshot global = guard.suspend("deploy freeze");
        assertRefused(() -> guard.suspend(PASS, "too late"), Kind.PROCESS_WIDE_GATE_ACTIVE,
                global.suspendedAt());

        // Row 7 over row 8: a pass with no local gate has nothing to release, and the global gate is
        // the reason, not the absence of one.
        assertRefused(() -> guard.resume(OTHER, "any-token"), Kind.PROCESS_WIDE_GATE_ACTIVE,
                global.suspendedAt());

        guard.resume(global.suspensionId());

        // Row 5: with the global gate gone the live abandoned attempt is what refuses, and the
        // exception carries no gate instant because no gate is involved.
        assertRefused(() -> guard.suspend(PASS, "wedged"), Kind.PASS_ATTEMPT_ALIVE, null);

        // Row 8: no local gate, no global gate — nothing to resume.
        assertRefused(() -> guard.resume(OTHER, "any-token"), Kind.NOT_SUSPENDED, null);

        // Detaching frees the slot, so the same suspend now falls through to row 6 rather than row 5.
        PassSnapshot detached = guard.detachAbandoned(PASS, abandoned.attemptId(), "release the wedged attempt");
        assertThat(detached.overrunning()).isFalse();

        PassSuspensionSnapshot gate = guard.suspend(PASS, "incident: reaper runaway");
        assertThat(gate.suspended()).isTrue();
        assertRefused(() -> guard.suspend(PASS, "duplicate"), Kind.PASS_ALREADY_SUSPENDED,
                gate.suspendedAt());
        assertRefused(() -> guard.resume(PASS, "not-the-token"), Kind.TOKEN_MISMATCH,
                gate.suspendedAt());
        assertThat(guard.passSuspension(PASS).suspended())
                .as("every refusal above left the per-pass gate open")
                .isTrue();
    }

    @Test
    @DisplayName("INV-GATE-3: the reason is validated before any gate or slot is consulted")
    void shouldValidateReasonBeforeAnyGateOrSlotCheck() {
        SuspensionSnapshot global = guard.suspend("deploy freeze");
        GuardState before = GuardState.of(guard);

        // With the process-wide gate up a valid reason would be refused as PROCESS_WIDE_GATE_ACTIVE,
        // so an IllegalArgumentException here proves the reason check comes first.
        for (String reason : List.of("", "   ", "line\nbreak", "tab\there",
                "x".repeat(MaintenancePassGuard.MAX_REASON_LENGTH + 1))) {
            assertThatThrownBy(() -> guard.suspend(PASS, reason))
                    .as("reason %s", quote(reason))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("reason must be 1..200 printable characters");
        }
        assertThatThrownBy(() -> guard.suspend(PASS, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("reason must be 1..200 printable characters");
        assertThatThrownBy(() -> guard.suspend((String) null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(GuardState.of(guard))
                .as("a rejected reason writes nothing at all")
                .isEqualTo(before);
        assertThat(guard.suspension().suspensionId()).isEqualTo(global.suspensionId());
        assertThat(guard.passSuspension(PASS).suspended()).isFalse();

        // The detach reason is validated before the slot is read, so a blank reason is refused even
        // when there is nothing to detach (INV-GATE-3).
        for (String reason : List.of("", "  ", "cr\rlf")) {
            assertThatThrownBy(() -> guard.detachAbandoned(PASS, "attempt-1", reason))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("reason must be 1..200 printable characters");
        }
        assertThat(GuardState.of(guard))
                .as("a rejected detach reason leaves the slot and every counter alone")
                .isEqualTo(before);
    }

    @Test
    @DisplayName("INV-GATE-1 asymmetry: a per-pass gate is releasable while the process-wide gate is up")
    void shouldReleaseOnlyTheNamedPassAndKeepTheProcessWideGateIndependent() {
        PassSuspensionSnapshot passGate = guard.suspend(PASS, "incident: reaper runaway");
        PassSuspensionSnapshot otherGate = guard.suspend(OTHER, "sibling incident");
        guard.run(PASS, () -> {
            throw new IllegalStateException("a suspended tick must never reach the body");
        });
        PassSnapshot gated = row();
        assertThat(gated.lastOutcome()).isEqualTo(MaintenancePassGuard.Outcome.SUSPENDED);
        assertThat(gated.passSuspendedTicks()).isEqualTo(1L);
        List<PassSnapshot> othersBefore = others();

        SuspensionSnapshot global = guard.suspend("deploy freeze");
        PassSuspensionSnapshot released = guard.resume(PASS, passGate.suspensionId());

        assertThat(released.suspended()).isFalse();
        assertThat(released.suspensionId())
                .as("the released gate is echoed back for the audit trail")
                .isEqualTo(passGate.suspensionId());
        assertThat(guard.passSuspension(PASS).suspended()).isFalse();
        assertThat(guard.suspension().suspended())
                .as("releasing one pass never releases the process-wide gate")
                .isTrue();
        assertThat(guard.suspension().suspensionId()).isEqualTo(global.suspensionId());
        assertThat(guard.passSuspension(OTHER).suspensionId()).isEqualTo(otherGate.suspensionId());
        assertThat(others())
                .as("the other seven rows are untouched by the whole cycle")
                .isEqualTo(othersBefore);

        // The released pass keeps everything but its gate: resume reopens, it never resets.
        PassSnapshot after = row();
        assertThat(after.state()).isEqualTo(gated.state());
        assertThat(after.consecutiveFailures()).isEqualTo(gated.consecutiveFailures());
        assertThat(after.resets()).isZero();
        assertThat(after.succeeded()).isEqualTo(gated.succeeded());
        assertThat(after.failed()).isEqualTo(gated.failed());
        assertThat(after.skipped()).isEqualTo(gated.skipped());
        assertThat(after.passSuspendedTicks()).isEqualTo(1L);
        assertThat(after.suspended()).isZero();
        assertThat(guard.liveAttemptThreads()).isZero();
    }

    @Test
    @DisplayName("INV-GATE-4: the attempt slot is released exactly once, use-after-detach included")
    void shouldReleaseTheAttemptSlotOnceAcrossDetachAndALateExit() {
        Abandoned abandoned = abandonAttempt();
        PassSnapshot before = row();
        assertThat(before.overrunning()).isTrue();
        assertThat(before.abandonedAttemptId()).isEqualTo(abandoned.attemptId());
        int auditBefore = guard.auditSize();

        PassSnapshot detached = guard.detachAbandoned(PASS, abandoned.attemptId(), "release the wedged attempt");
        assertThat(detached.overrunning()).isFalse();
        assertThat(detached.abandonedAttemptId()).isNull();
        assertThat(detached.detaches()).isEqualTo(1L);
        assertThat(detached.lastDetachAt()).isEqualTo(START);
        assertThat(detached.state())
                .as("detach is not a circuit transition")
                .isEqualTo(before.state());
        assertThat(detached.consecutiveFailures()).isEqualTo(before.consecutiveFailures());
        assertThat(detached.resets()).isZero();
        assertThat(guard.auditSize())
                .as("the operator's audited step stays the following reset")
                .isEqualTo(auditBefore);
        assertThat(guard.liveAttemptThreads())
                .as("the detach released this attempt's slot unit")
                .isZero();

        // The wedged body finally wakes up: its own late exit must not release the unit a second time.
        releaseAttempt(abandoned);
        assertThat(guard.liveAttemptThreads()).isZero();
        assertThat(row()).isEqualTo(detached);
        assertResetRefused(() -> guard.detachAbandoned(PASS, abandoned.attemptId(), "replayed token"),
                PassResetConflictException.Reason.NO_ABANDONED_ATTEMPT);
        assertThat(guard.liveAttemptThreads()).isZero();
    }

    @Test
    @DisplayName("INV-GATE-5: a live slot refuses the reset and the next tick recovers the pass")
    void shouldRefuseResetOnALiveAbandonedSlotAndLetTheNextTickClearIt() {
        failOnce();
        failOnce();
        Abandoned abandoned = abandonAttempt();

        PassSnapshot open = row();
        assertThat(open.state())
                .as("the timed-out tick is the third consecutive failure")
                .isEqualTo(CircuitState.OPEN);
        assertThat(open.consecutiveFailures()).isEqualTo(FAILURE_THRESHOLD);
        assertThat(open.overrunning()).isTrue();
        int auditBefore = guard.auditSize();

        assertResetRefused(() -> guard.reset(PASS, CircuitState.OPEN, FAILURE_THRESHOLD),
                PassResetConflictException.Reason.ATTEMPT_ALIVE);
        assertThat(guard.auditSize()).isEqualTo(auditBefore);

        // Once the body exits, the attempt releases its own slot: a dead slot is not detachable and
        // is no longer a reason to refuse the reset.
        releaseAttempt(abandoned);
        awaitTrue(() -> !row().overrunning(), "the exited attempt released its own slot");
        assertThat(guard.liveAttemptThreads()).isZero();
        assertResetRefused(() -> guard.detachAbandoned(PASS, abandoned.attemptId(), "too late"),
                PassResetConflictException.Reason.NO_ABANDONED_ATTEMPT);

        // The next tick is admitted again (skipped by the open circuit) and runs no body.
        AtomicInteger ticks = new AtomicInteger();
        guard.run(PASS, ticks::incrementAndGet);
        assertThat(row().lastOutcome()).isEqualTo(MaintenancePassGuard.Outcome.SKIPPED);
        assertThat(row().skipped()).isEqualTo(1L);
        assertThat(ticks).as("a skipped tick never invokes the body").hasValue(0);

        PassSnapshot reset = guard.reset(PASS, CircuitState.OPEN, FAILURE_THRESHOLD);
        assertThat(reset.state()).isEqualTo(CircuitState.CLOSED);
        assertThat(reset.consecutiveFailures()).isZero();
        assertThat(reset.resets()).isEqualTo(1L);
        assertThat(reset.lastResetAt()).isEqualTo(START);
    }

    @Test
    @DisplayName("INV-GATE-5: a dead slot refuses reset and detach and the next tick reclaims it")
    void shouldRefuseADeadSlotAndLetTheNextTickReclaimIt() {
        failOnce();
        failOnce();
        Abandoned abandoned = abandonAttempt();
        AtomicReference<Object> slot = abandonedSlot();
        Object attempt = slot.get();
        assertThat(attempt).as("the timed-out tick published its attempt").isNotNull();

        // The wedged body wakes up: the attempt thread clears its own slot as it dies (INV-GATE-5),
        // so "terminated attempt still published" is a state no public call can reach.
        releaseAttempt(abandoned);
        awaitTrue(() -> !row().overrunning(), "the exited attempt cleared its own slot");
        assertThat(slot.get()).isNull();

        // Republish the terminated attempt: exactly the residue a lane leaves when it dies between
        // publishing the slot and its own dead-slot compare-and-clear (the publication window).
        slot.set(attempt);
        PassSnapshot dead = row();
        assertThat(abandoned.thread().isAlive()).isFalse();
        assertThat(dead.overrunning()).isTrue();
        assertThat(dead.abandonedAttemptId()).isEqualTo(abandoned.attemptId());
        assertThat(dead.state()).isEqualTo(CircuitState.OPEN);
        int auditBefore = guard.auditSize();

        // The slot check is unconditional, so a slot whose attempt already exited still refuses...
        assertResetRefused(() -> guard.reset(PASS, CircuitState.OPEN, FAILURE_THRESHOLD),
                PassResetConflictException.Reason.ATTEMPT_ALIVE);
        assertThat(row()).isEqualTo(dead);
        assertThat(guard.auditSize()).isEqualTo(auditBefore);

        // ...and the liveness test precedes the token compare, so detach refuses it instead of
        // releasing a unit the attempt's own death already released (no double release).
        assertResetRefused(
                () -> guard.detachAbandoned(PASS, abandoned.attemptId(), "reclaim the dead slot"),
                PassResetConflictException.Reason.NO_ABANDONED_ATTEMPT);
        assertThat(row()).isEqualTo(dead);
        assertThat(guard.liveAttemptThreads()).isZero();

        // Only the next tick's compare-and-clear reclaims it: operators wait one tick, never detach.
        AtomicInteger ticks = new AtomicInteger();
        guard.run(PASS, ticks::incrementAndGet);
        assertThat(row().abandonedAttemptId()).isNull();
        assertThat(row().overrunning()).isFalse();
        assertThat(row().lastOutcome()).isEqualTo(MaintenancePassGuard.Outcome.SKIPPED);
        assertThat(ticks).as("a skipped tick never invokes the body").hasValue(0);

        PassSnapshot reset = guard.reset(PASS, CircuitState.OPEN, FAILURE_THRESHOLD);
        assertThat(reset.state()).isEqualTo(CircuitState.CLOSED);
        assertThat(reset.consecutiveFailures()).isZero();
        assertThat(reset.resets()).isEqualTo(1L);
    }

    @Test
    @DisplayName("INV-GATE-2: duplicate, stale and foreign-token refusals keep the 409 contract intact")
    void shouldKeepGatesAndCountersFrozenOnEverySiblingRefusal() {
        PassSuspensionSnapshot gate = guard.suspend(PASS, "incident: reaper runaway");
        assertRefused(() -> guard.suspend(PASS, "duplicate"), Kind.PASS_ALREADY_SUSPENDED,
                gate.suspendedAt());
        assertRefused(() -> guard.resume(PASS, "foreign-token"), Kind.TOKEN_MISMATCH,
                gate.suspendedAt());
        assertRefused(() -> guard.resume(OTHER, gate.suspensionId()), Kind.NOT_SUSPENDED, null);

        // The process-wide gate keeps the same two refusals for its own token.
        SuspensionSnapshot global = guard.suspend("deploy freeze");
        assertRefused(() -> guard.suspend("deploy freeze"), Kind.ALREADY_SUSPENDED,
                global.suspendedAt());
        assertRefused(() -> guard.resume("foreign-token"), Kind.TOKEN_MISMATCH,
                global.suspendedAt());
        assertThat(guard.suspension().suspensionId()).isEqualTo(global.suspensionId());
        assertThat(guard.suspension().reason()).isEqualTo("deploy freeze");
        guard.resume(global.suspensionId());
        assertThat(guard.resume(PASS, gate.suspensionId()).suspended()).isFalse();

        // A live slot with a token minted elsewhere is refused as a mismatch, not as a detach.
        Abandoned abandoned = abandonAttempt();
        assertThat(row().abandonedAttemptId()).isEqualTo(abandoned.attemptId());
        assertResetRefused(() -> guard.detachAbandoned(PASS, "JOBS_EVICT_EXPIRED_JOBS-1", "clear it"),
                PassResetConflictException.Reason.ATTEMPT_ID_MISMATCH);
        assertThat(row().overrunning())
                .as("a mismatched token detaches nothing")
                .isTrue();
        assertThat(row().detaches()).isZero();
        assertThat(guard.liveAttemptThreads()).isEqualTo(1);
    }

    // ---------------------------------------------------------------- refusal helpers

    /**
     * One refusal, four claims: the bounded kind, the gate instant, the 409 mapping the handler
     * produces from it, and that the guard is byte-identical to the state captured before the call.
     */
    private PassSuspensionConflictException assertRefused(Runnable call, Kind kind, Instant suspendedAt) {
        GuardState before = GuardState.of(guard);
        PassSuspensionConflictException thrown = refusal(call);
        assertThat(thrown.kind()).isEqualTo(kind);
        assertThat(thrown.suspendedAt()).isEqualTo(suspendedAt);
        assertThat(GuardState.of(guard))
                .as("a refused gate move writes nothing at all")
                .isEqualTo(before);

        ResponseEntity<ApiResponse<Void>> mapped = handler.handlePassSuspensionConflict(thrown);
        assertThat(mapped.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        ApiResponse<Void> body = mapped.getBody();
        assertThat(body).isNotNull();
        assertThat(body.success()).isFalse();
        assertThat(body.error()).isEqualTo(PassSuspensionConflictException.ERROR_CODE);
        assertThat(body.message()).isEqualTo(thrown.getMessage());
        assertThat(body.details()).asInstanceOf(MAP)
                .containsEntry("kind", kind.name())
                .containsEntry("suspendedAt", suspendedAt);
        return thrown;
    }

    /** The same four claims for the reset/detach family, which answers {@code 409 PASS_RESET_CONFLICT}. */
    private PassResetConflictException assertResetRefused(Runnable call, PassResetConflictException.Reason reason) {
        GuardState before = GuardState.of(guard);
        PassResetConflictException thrown = resetRefusal(call);
        assertThat(thrown.reason()).isEqualTo(reason);
        assertThat(GuardState.of(guard))
                .as("a refused reset or detach writes nothing at all")
                .isEqualTo(before);

        ResponseEntity<ApiResponse<Void>> mapped = handler.handlePassResetConflict(thrown);
        assertThat(mapped.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        ApiResponse<Void> body = mapped.getBody();
        assertThat(body).isNotNull();
        assertThat(body.success()).isFalse();
        assertThat(body.error()).isEqualTo("PASS_RESET_CONFLICT");
        assertThat(body.details()).asInstanceOf(MAP).containsEntry("reason", reason.name());
        return thrown;
    }

    /** Runs {@code call} and returns the suspension refusal it must throw. */
    private static PassSuspensionConflictException refusal(Runnable call) {
        try {
            call.run();
        } catch (PassSuspensionConflictException thrown) {
            return thrown;
        }
        throw new AssertionError("expected a PASS_SUSPENSION_CONFLICT refusal");
    }

    /** Runs {@code call} and returns the reset/detach refusal it must throw. */
    private static PassResetConflictException resetRefusal(Runnable call) {
        try {
            call.run();
        } catch (PassResetConflictException thrown) {
            return thrown;
        }
        throw new AssertionError("expected a PASS_RESET_CONFLICT refusal");
    }

    /**
     * Everything a refusal must leave untouched: all eight pass rows, both gate projections, the
     * bounded audit trail's size and the live attempt-thread count (DOD-06).
     */
    private record GuardState(List<PassSnapshot> rows, String globalGate, String passGates,
            int auditSize, int liveAttempts) {

        static GuardState of(MaintenancePassGuard guard) {
            List<String> gates = new ArrayList<>();
            for (MaintenancePass pass : MaintenancePass.values()) {
                gates.add(guard.passSuspension(pass).toString());
            }
            return new GuardState(guard.snapshot(), guard.suspension().toString(),
                    String.join("\n", gates), guard.auditSize(), guard.liveAttemptThreads());
        }
    }

    // ---------------------------------------------------------------- fixture helpers

    private MaintenanceSchedulingProperties properties(int failureThreshold) {
        return new MaintenanceSchedulingProperties(8, "maintenance-", 5, failureThreshold, 1,
                60_000L, 10_000L, TIMEOUT_MS);
    }

    private PassSnapshot row() {
        return snapshotOf(PASS);
    }

    private List<PassSnapshot> others() {
        List<PassSnapshot> rows = new ArrayList<>();
        for (PassSnapshot snapshot : guard.snapshot()) {
            if (snapshot.pass() != PASS) {
                rows.add(snapshot);
            }
        }
        return rows;
    }

    private PassSnapshot snapshotOf(MaintenancePass pass) {
        return guard.snapshot().stream()
                .filter(snapshot -> snapshot.pass() == pass)
                .findFirst()
                .orElseThrow(() -> new AssertionError("pass " + pass + " is missing from the snapshot"));
    }

    private void failOnce() {
        assertThatThrownBy(() -> guard.run(PASS, () -> {
            throw new IllegalStateException("boom");
        })).isInstanceOf(IllegalStateException.class);
    }

    /** Drives one tick past {@code pass-timeout-ms} so this pass keeps a live abandoned attempt. */
    private Abandoned abandonAttempt() {
        CountDownLatch stuck = latch();
        AtomicReference<Thread> attemptThread = new AtomicReference<>();
        try {
            guard.run(PASS, () -> {
                attemptThread.set(Thread.currentThread());
                while (true) {
                    try {
                        stuck.await();
                        return;
                    } catch (InterruptedException ignored) {
                        // a wedged body ignores interruption, like a stuck socket read
                    }
                }
            });
            throw new AssertionError("a body past pass-timeout-ms must be rethrown as a timeout");
        } catch (PassTimeoutException expected) {
            // the abandoned attempt is still alive: exactly the state PASS_ATTEMPT_ALIVE describes
        }
        awaitTrue(() -> guard.snapshot().stream()
                        .anyMatch(snapshot -> snapshot.pass() == PASS && snapshot.overrunning()),
                "the pass recorded an abandoned attempt");
        return new Abandoned(row().abandonedAttemptId(), attemptThread.get(), stuck);
    }

    private void releaseAttempt(Abandoned abandoned) {
        abandoned.stuck().countDown();
        awaitTrue(() -> !abandoned.thread().isAlive(), "the abandoned attempt thread exited");
    }

    private CountDownLatch latch() {
        CountDownLatch latch = new CountDownLatch(1);
        latches.add(latch);
        return latch;
    }

    /**
     * The private {@code AtomicReference} slot that publishes this pass's abandoned attempt.
     *
     * <p>Reached reflectively on purpose: the publication window {@code INV-GATE-5} defends is not
     * reachable through the public API (the attempt thread clears the slot as it dies), so the dead
     * slot is reproduced by republishing a <em>terminated</em> attempt — the exact residue a lane
     * leaves when it dies between the publication and its own dead-slot compare-and-clear.</p>
     */
    @SuppressWarnings("unchecked")
    private AtomicReference<Object> abandonedSlot() {
        try {
            Field states = MaintenancePassGuard.class.getDeclaredField("states");
            states.setAccessible(true);
            Object state = ((Map<MaintenancePass, Object>) states.get(guard)).get(PASS);
            Field slot = state.getClass().getDeclaredField("abandoned");
            slot.setAccessible(true);
            return (AtomicReference<Object>) slot.get(state);
        } catch (ReflectiveOperationException missing) {
            throw new AssertionError(
                    "MaintenancePassGuard no longer holds a per-pass abandoned slot", missing);
        }
    }

    private static String quote(String reason) {
        return reason.length() > 12 ? "\"" + reason.substring(0, 12) + "...\"" : "\"" + reason + "\"";
    }

    /**
     * Bounded 10 s sleep-poll: the guard's exit paths are lock-free writes the test cannot hook, so the
     * observable transition is waited for rather than joined. Every use is followed by a deterministic
     * assertion on the state the poll was waiting for, and the poll fails loudly instead of hanging.
     */
    private static void awaitTrue(BooleanSupplier condition, String what) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(10L);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError("interrupted while waiting for " + what, interrupted);
            }
        }
        throw new AssertionError("timed out waiting until " + what);
    }

    /** The abandoned attempt a pass is still carrying: its token, its thread and its release latch. */
    private record Abandoned(String attemptId, Thread thread, CountDownLatch stuck) {
    }

    /** Mutable clock so every gate instant and {@code lastDetachAt} is deterministic. */
    private static final class MutableClock extends Clock {

        private volatile Instant now;

        private MutableClock(Instant start) {
            this.now = start;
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
