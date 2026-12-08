package com.example.utiltools.scheduling;

import com.example.utiltools.resilience.CircuitState;
import com.example.utiltools.resilience.CircuitTrigger;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * DOD-01..DOD-04, DOD-09, DOD-10: the per-pass quarantine around the eight scheduled passes.
 *
 * <p>Every test drives the guard through a {@link MutableClock}, so the failed transition, the
 * cooldown and the {@code HALF_OPEN} probe are asserted without sleeping. The guard is built from
 * the documented defaults (3 failures, 1 success, 60s cooldown, 10s probe lease) through a real
 * {@link MaintenanceSchedulingProperties} instance, so the property wiring is covered too.</p>
 */
@DisplayName("Maintenance pass quarantine (MaintenancePassGuardTest)")
final class MaintenancePassGuardTest {

    private static final MaintenancePass PASS = MaintenancePass.AUDIT_JOURNAL_REAP;
    private static final MaintenancePass OTHER = MaintenancePass.JOBS_EVICT_EXPIRED_JOBS;
    private static final Instant START = Instant.parse("2026-01-01T00:00:00Z");
    private static final long COOLDOWN_MS = 60_000L;

    private MutableClock clock;
    private MaintenancePassGuard guard;
    private ExecutorService workers;

    @BeforeEach
    void setUp() {
        clock = new MutableClock(START);
        guard = new MaintenancePassGuard(MaintenanceSchedulingProperties.defaults(), clock);
        workers = Executors.newFixedThreadPool(4);
    }

    @AfterEach
    void tearDown() {
        workers.shutdownNow();
    }

    @Test
    @DisplayName("three consecutive failures move the pass to OPEN; the fourth tick is skipped")
    void shouldQuarantineAfterThreeConsecutiveFailures() {
        AtomicInteger bodyInvocations = new AtomicInteger();

        for (int tick = 0; tick < 3; tick++) {
            assertThatThrownBy(() -> guard.run(PASS, () -> {
                bodyInvocations.incrementAndGet();
                throw new IllegalStateException("reaper blew up");
            })).isInstanceOf(IllegalStateException.class);
        }

        MaintenancePassGuard.PassSnapshot open = row(PASS);
        assertThat(bodyInvocations.get()).isEqualTo(3);
        assertThat(open.state()).isEqualTo(CircuitState.OPEN);
        assertThat(open.consecutiveFailures()).isEqualTo(3);
        assertThat(open.failed()).isEqualTo(3);
        assertThat(open.lastOutcome()).isEqualTo(MaintenancePassGuard.Outcome.FAILED);
        assertThat(open.lastFailureAt()).isEqualTo(START);
        assertThat(open.nextProbeAt()).isEqualTo(START.plusMillis(COOLDOWN_MS));

        // DOD-01: while OPEN the tick is counted as skipped and the body is not invoked.
        guard.run(PASS, bodyInvocations::incrementAndGet);

        MaintenancePassGuard.PassSnapshot skipped = row(PASS);
        assertThat(bodyInvocations.get()).isEqualTo(3);
        assertThat(skipped.skipped()).isEqualTo(1);
        assertThat(skipped.lastOutcome()).isEqualTo(MaintenancePassGuard.Outcome.SKIPPED);
        assertThat(skipped.state()).isEqualTo(CircuitState.OPEN);
    }

    @Test
    @DisplayName("cooldown elapsed admits one HALF_OPEN probe; a failing probe reopens with a fresh cooldown")
    void shouldReopenWithFreshCooldownWhenProbeFails() {
        quarantine(PASS);

        clock.advanceMillis(COOLDOWN_MS);
        assertThatThrownBy(() -> guard.run(PASS, () -> {
            throw new IllegalStateException("probe still failing");
        })).isInstanceOf(IllegalStateException.class);

        MaintenancePassGuard.PassSnapshot reopened = row(PASS);
        assertThat(reopened.state()).isEqualTo(CircuitState.OPEN);
        assertThat(reopened.failed()).isEqualTo(4);
        assertThat(reopened.nextProbeAt()).isEqualTo(START.plusMillis(2 * COOLDOWN_MS));

        // No clock advance: the pass is OPEN again, so the next tick is skipped, not probed.
        AtomicInteger probeInvocations = new AtomicInteger();
        guard.run(PASS, probeInvocations::incrementAndGet);
        assertThat(probeInvocations.get()).isZero();
        assertThat(row(PASS).skipped()).isEqualTo(1);
    }

    @Test
    @DisplayName("a succeeding probe closes the pass, resets consecutiveFailures and counts the success")
    void shouldCloseAndResetCountersWhenProbeSucceeds() {
        quarantine(PASS);

        clock.advanceMillis(COOLDOWN_MS);
        AtomicInteger probeInvocations = new AtomicInteger();
        guard.run(PASS, probeInvocations::incrementAndGet);

        MaintenancePassGuard.PassSnapshot closed = row(PASS);
        assertThat(probeInvocations.get()).isEqualTo(1);
        assertThat(closed.state()).isEqualTo(CircuitState.CLOSED);
        assertThat(closed.consecutiveFailures()).isZero();
        assertThat(closed.succeeded()).isEqualTo(1);
        assertThat(closed.failed()).isEqualTo(3);
        assertThat(closed.lastOutcome()).isEqualTo(MaintenancePassGuard.Outcome.SUCCEEDED);
        assertThat(closed.lastSuccessAt()).isEqualTo(START.plusMillis(COOLDOWN_MS));
        assertThat(closed.nextProbeAt()).isNull();
    }

    @Test
    @DisplayName("CLOSED -> OPEN records exactly one QUARANTINE row and the audit trail stays bounded")
    void shouldRecordQuarantineInBoundedAuditTrail() {
        quarantine(PASS);

        assertThat(guard.recentTransitions(MaintenancePassGuard.MAX_RECENT_TRANSITIONS)).filteredOn(
                entry -> entry.trigger() == CircuitTrigger.QUARANTINE
                        && PASS.name().equals(entry.fingerprint()))
                .hasSize(1);

        // More than AUDIT_CAPACITY transitions: the trail must stay bounded (INV-4).
        for (int cycle = 0; cycle <= MaintenancePassGuard.AUDIT_CAPACITY; cycle++) {
            clock.advanceMillis(COOLDOWN_MS);
            assertThatThrownBy(() -> guard.run(PASS, () -> {
                throw new IllegalStateException("never recovers");
            })).isInstanceOf(IllegalStateException.class);
        }

        assertThat(guard.auditCapacity()).isEqualTo(MaintenancePassGuard.AUDIT_CAPACITY);
        assertThat(guard.auditSize()).isLessThanOrEqualTo(guard.auditCapacity());
        assertThat(guard.recentTransitions(Integer.MAX_VALUE))
                .hasSize(MaintenancePassGuard.MAX_RECENT_TRANSITIONS);
    }

    @Test
    @DisplayName("each pass keeps its own fingerprint, so quarantining one leaves the other seven CLOSED")
    void shouldKeepOneFingerprintPerPass() {
        quarantine(PASS);

        assertThat(guard.snapshot()).hasSize(MaintenancePass.values().length);
        assertThat(guard.snapshot()).extracting(MaintenancePassGuard.PassSnapshot::pass)
                .containsExactly(MaintenancePass.values());
        assertThat(guard.snapshot())
                .filteredOn(row -> row.state() == CircuitState.OPEN)
                .extracting(MaintenancePassGuard.PassSnapshot::pass)
                .containsExactly(PASS);
        assertThat(guard.snapshot())
                .filteredOn(row -> row.pass() != PASS)
                .allSatisfy(row -> assertThat(row.state()).isEqualTo(CircuitState.CLOSED));
    }

    @Test
    @DisplayName("a refused tick is skipped without invoking the body, a failure is rethrown, counters stay exact")
    void shouldCountSkipAndRethrowBodyFailure() throws Exception {
        // refused tick: no body invocation, one skip
        quarantine(PASS);
        AtomicInteger refusedInvocations = new AtomicInteger();
        guard.run(PASS, refusedInvocations::incrementAndGet);
        assertThat(refusedInvocations.get()).isZero();
        assertThat(row(PASS).skipped()).isEqualTo(1);

        // concurrent successful ticks on a CLOSED pass keep succeeded exact
        MaintenancePass concurrent = MaintenancePass.CONTACT_RETRY_SCHEDULED;
        int threads = 4;
        int perThread = 25;
        CountDownLatch startLine = new CountDownLatch(1);
        for (int thread = 0; thread < threads; thread++) {
            workers.execute(() -> {
                try {
                    startLine.await();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                }
                for (int tick = 0; tick < perThread; tick++) {
                    guard.run(concurrent, () -> {
                    });
                }
            });
        }
        startLine.countDown();
        workers.shutdown();
        assertThat(workers.awaitTermination(10, TimeUnit.SECONDS)).isTrue();

        MaintenancePassGuard.PassSnapshot counted = row(concurrent);
        assertThat(counted.succeeded()).isEqualTo((long) threads * perThread);
        assertThat(counted.succeeded() + counted.failed() + counted.skipped())
                .isEqualTo((long) threads * perThread);
        assertThat(counted.state()).isEqualTo(CircuitState.CLOSED);
    }

    @Test
    @DisplayName("a tick refused by the gate after a prior success records SUSPENDED and runs no body")
    void shouldRecordSuspendedOutcomeWithoutRunningBodyAfterPriorSuccess() {
        AtomicInteger executed = new AtomicInteger();
        guard.run(PASS, executed::incrementAndGet);
        MaintenancePassGuard.PassSnapshot succeeded = row(PASS);
        assertThat(succeeded.succeeded()).isEqualTo(1);

        MaintenancePassGuard.SuspensionSnapshot gate = guard.suspend("incident: reaper runaway");
        assertThat(gate.suspended()).isTrue();
        assertThat(gate.suspensionId()).isNotBlank();
        assertThat(gate.suspendedAt()).isEqualTo(clock.instant());
        assertThat(gate.reason()).isEqualTo("incident: reaper runaway");

        clock.advanceMillis(5_000L);
        guard.run(PASS, executed::incrementAndGet);

        MaintenancePassGuard.PassSnapshot suspended = row(PASS);
        assertThat(executed.get()).isEqualTo(1);
        assertThat(suspended.suspended()).isEqualTo(1);
        assertThat(suspended.lastSuspendedAt()).isEqualTo(START.plusMillis(5_000L));
        assertThat(suspended.lastOutcome()).isEqualTo(MaintenancePassGuard.Outcome.SUSPENDED);
        assertThat(suspended.succeeded()).isEqualTo(succeeded.succeeded());
        assertThat(suspended.failed()).isZero();
        assertThat(suspended.skipped()).isZero();
        assertThat(suspended.state()).isEqualTo(CircuitState.CLOSED);
        // the gate is not a circuit transition: no probe lease and no audit row
        assertThat(suspended.nextProbeAt()).isNull();
        assertThat(guard.auditSize()).isZero();
    }

    @Test
    @DisplayName("a tick refused by the gate after a prior failure keeps failed unchanged")
    void shouldRecordSuspendedOutcomeAfterPriorFailureWithCountersUnchanged() {
        MaintenancePass failing = MaintenancePass.CONTACT_RETRY_SCHEDULED;
        assertThatThrownBy(() -> guard.run(failing, () -> {
            throw new IllegalStateException("retry blew up");
        })).isInstanceOf(IllegalStateException.class);
        MaintenancePassGuard.PassSnapshot failed = row(failing);
        assertThat(failed.failed()).isEqualTo(1);
        assertThat(failed.consecutiveFailures()).isEqualTo(1);

        guard.suspend("deploy: rolling restart");
        AtomicInteger executed = new AtomicInteger();
        guard.run(failing, executed::incrementAndGet);

        MaintenancePassGuard.PassSnapshot suspended = row(failing);
        assertThat(executed.get()).isZero();
        assertThat(suspended.lastOutcome()).isEqualTo(MaintenancePassGuard.Outcome.SUSPENDED);
        assertThat(suspended.suspended()).isEqualTo(1);
        assertThat(suspended.failed()).isEqualTo(failed.failed());
        assertThat(suspended.succeeded()).isEqualTo(failed.succeeded());
        assertThat(suspended.skipped()).isEqualTo(failed.skipped());
        // the breaker's own failure counter is untouched by the gate
        assertThat(suspended.consecutiveFailures()).isEqualTo(failed.consecutiveFailures());
        assertThat(suspended.state()).isEqualTo(failed.state());
    }

    @Test
    @DisplayName("resuming with the current token lets the next tick execute")
    void shouldExecuteNextTickAfterResumeWithCurrentToken() {
        guard.suspend("incident");
        AtomicInteger executed = new AtomicInteger();
        guard.run(PASS, executed::incrementAndGet);
        assertThat(executed.get()).isZero();

        MaintenancePassGuard.SuspensionSnapshot released =
                guard.resume(guard.suspension().suspensionId());
        assertThat(released.suspended()).isFalse();
        assertThat(guard.suspension().suspended()).isFalse();

        clock.advanceMillis(1_000L);
        guard.run(PASS, executed::incrementAndGet);
        assertThat(executed.get()).isEqualTo(1);
        assertThat(row(PASS).succeeded()).isEqualTo(1);
        assertThat(row(PASS).lastOutcome()).isEqualTo(MaintenancePassGuard.Outcome.SUCCEEDED);
        // the refused tick is still reported: resume resets no counter
        assertThat(row(PASS).suspended()).isEqualTo(1);
    }

    @Test
    @DisplayName("a stale resume token leaves the gate suspended and executes nothing")
    void shouldStaySuspendedAndExecuteNothingForStaleResumeToken() {
        MaintenancePassGuard.SuspensionSnapshot gate = guard.suspend("incident");
        MaintenancePassGuard.PassSnapshot before = row(PASS);

        assertThatThrownBy(() -> guard.resume("stale-token"))
                .isInstanceOf(PassSuspensionConflictException.class);
        // no normalisation: a case or whitespace variant is not the token either
        assertThatThrownBy(() -> guard.resume(gate.suspensionId().toUpperCase(java.util.Locale.ROOT)))
                .isInstanceOf(PassSuspensionConflictException.class);
        assertThatThrownBy(() -> guard.resume(" " + gate.suspensionId()))
                .isInstanceOf(PassSuspensionConflictException.class);
        assertThat(guard.suspension()).isEqualTo(gate);

        AtomicInteger executed = new AtomicInteger();
        guard.run(PASS, executed::incrementAndGet);
        assertThat(executed.get()).isZero();

        MaintenancePassGuard.PassSnapshot after = row(PASS);
        assertThat(after.suspended()).isEqualTo(before.suspended() + 1);
        assertThat(after.succeeded()).isEqualTo(before.succeeded());
        assertThat(after.failed()).isEqualTo(before.failed());
        assertThat(after.skipped()).isEqualTo(before.skipped());
        assertThat(after.state()).isEqualTo(before.state());
        assertThat(guard.auditSize()).isZero();
    }

    @Test
    @DisplayName("an OPEN pass keeps its state, failures and probe timing across suspend/resume")
    void shouldKeepOpenPassStateAndFailuresAcrossSuspendAndResume() {
        quarantine(PASS);
        MaintenancePassGuard.PassSnapshot open = row(PASS);
        assertThat(open.state()).isEqualTo(CircuitState.OPEN);
        assertThat(open.nextProbeAt()).isNotNull();

        MaintenancePassGuard.SuspensionSnapshot gate = guard.suspend("incident");
        MaintenancePassGuard.PassSnapshot duringSuspension = row(PASS);
        assertThat(duringSuspension.state()).isEqualTo(CircuitState.OPEN);
        assertThat(duringSuspension.consecutiveFailures()).isEqualTo(open.consecutiveFailures());
        assertThat(duringSuspension.nextProbeAt()).isEqualTo(open.nextProbeAt());

        guard.resume(gate.suspensionId());

        MaintenancePassGuard.PassSnapshot afterResume = row(PASS);
        assertThat(afterResume.state()).isEqualTo(CircuitState.OPEN);
        assertThat(afterResume.consecutiveFailures()).isEqualTo(open.consecutiveFailures());
        assertThat(afterResume.nextProbeAt()).isEqualTo(open.nextProbeAt());
        assertThat(afterResume.succeeded()).isEqualTo(open.succeeded());
        assertThat(afterResume.failed()).isEqualTo(open.failed());
        assertThat(afterResume.skipped()).isEqualTo(open.skipped());
        assertThat(afterResume.suspended()).isZero();

        // resume granted no probe: the still-cooling tick is refused by the breaker, not the gate
        guard.run(PASS, () -> {
        });
        assertThat(row(PASS).skipped()).isEqualTo(open.skipped() + 1);
        assertThat(row(PASS).lastOutcome()).isEqualTo(MaintenancePassGuard.Outcome.SKIPPED);
    }

    @Test
    @DisplayName("a body already running when suspend is applied still finishes and is counted once")
    void shouldLetInFlightBodyFinishAndCountItOnceAcrossSuspend() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger inFlightInvocations = new AtomicInteger();
        Future<?> attempt = workers.submit(() -> guard.run(PASS, () -> {
            inFlightInvocations.incrementAndGet();
            started.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }));
        assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();

        // REQ-04: suspend is an admission fence, not an interrupt
        MaintenancePassGuard.SuspensionSnapshot gate = guard.suspend("deploy: rolling restart");
        release.countDown();
        attempt.get(10, TimeUnit.SECONDS);

        MaintenancePassGuard.PassSnapshot inFlightRow = row(PASS);
        assertThat(inFlightInvocations.get()).isEqualTo(1);
        assertThat(inFlightRow.succeeded()).isEqualTo(1);
        assertThat(inFlightRow.failed()).isZero();
        assertThat(inFlightRow.suspended()).isZero();
        assertThat(inFlightRow.state()).isEqualTo(CircuitState.CLOSED);
        assertThat(inFlightRow.lastOutcome()).isEqualTo(MaintenancePassGuard.Outcome.SUCCEEDED);

        // only the ticks arriving after the gate is active are refused
        AtomicInteger laterTicks = new AtomicInteger();
        guard.run(PASS, laterTicks::incrementAndGet);
        assertThat(laterTicks.get()).isZero();
        assertThat(row(PASS).suspended()).isEqualTo(1);

        guard.resume(gate.suspensionId());
        guard.run(PASS, laterTicks::incrementAndGet);
        assertThat(laterTicks.get()).isEqualTo(1);
        assertThat(row(PASS).succeeded()).isEqualTo(2);
    }

    /** Drives {@code pass} to OPEN with the default failure threshold of three. */
    private void quarantine(MaintenancePass pass) {
        for (int tick = 0; tick < MaintenanceSchedulingProperties.DEFAULT_PASS_FAILURE_THRESHOLD; tick++) {
            assertThatThrownBy(() -> guard.run(pass, () -> {
                throw new IllegalStateException("pass " + pass + " failed");
            })).isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    @DisplayName("DOD-05: one pass can be suspended on its own without touching any other pass")
    void shouldSuspendOnePassWithoutTouchingOtherPassesOrTheProcessWideGate() {
        AtomicInteger suspendedBody = new AtomicInteger();
        AtomicInteger otherBody = new AtomicInteger();
        MaintenancePassGuard.PassSnapshot otherBefore = row(OTHER);

        MaintenancePassGuard.PassSuspensionSnapshot gate =
                guard.suspend(PASS, "incident: reaper runaway");

        assertThat(gate.pass()).isEqualTo(PASS);
        assertThat(gate.suspended()).isTrue();
        assertThat(gate.suspensionId()).isNotBlank();
        assertThat(gate.suspendedAt()).isEqualTo(START);
        assertThat(gate.reason()).isEqualTo("incident: reaper runaway");
        assertThat(guard.passSuspension(PASS)).isEqualTo(gate);
        assertThat(guard.suspension().suspended())
                .as("the process-wide gate is a separate machine and stays open")
                .isFalse();
        assertThat(row(OTHER))
                .as("a per-pass suspend writes exactly one map entry")
                .isEqualTo(otherBefore);

        guard.run(PASS, suspendedBody::incrementAndGet);
        guard.run(OTHER, otherBody::incrementAndGet);
        assertThat(suspendedBody.get()).isZero();
        assertThat(otherBody.get())
                .as("the sibling pass keeps executing normally")
                .isEqualTo(1);

        MaintenancePassGuard.PassSnapshot suspendedRow = row(PASS);
        assertThat(suspendedRow.lastOutcome()).isEqualTo(MaintenancePassGuard.Outcome.SUSPENDED);
        assertThat(suspendedRow.passSuspended()).isTrue();
        assertThat(suspendedRow.passSuspensionId()).isEqualTo(gate.suspensionId());
        assertThat(suspendedRow.passSuspendedAt()).isEqualTo(START);
        assertThat(suspendedRow.passSuspensionReason()).isEqualTo("incident: reaper runaway");
        assertThat(suspendedRow.passSuspendedTicks()).isEqualTo(1);
        assertThat(suspendedRow.lastPassSuspendedAt()).isEqualTo(START);
        // per-pass refusal moves neither the process-wide counter nor the circuit
        assertThat(suspendedRow.suspended()).isZero();
        assertThat(suspendedRow.state()).isEqualTo(CircuitState.CLOSED);
        assertThat(suspendedRow.consecutiveFailures()).isZero();
        assertThat(suspendedRow.failed()).isZero();
        assertThat(suspendedRow.skipped()).isZero();

        MaintenancePassGuard.PassSnapshot otherRow = row(OTHER);
        assertThat(otherRow.succeeded()).isEqualTo(1);
        assertThat(otherRow.passSuspended()).isFalse();
        assertThat(otherRow.passSuspensionId()).isNull();
        assertThat(otherRow.passSuspendedTicks()).isZero();
        assertThat(otherRow.lastPassSuspendedAt()).isNull();

        // the process-wide gate still works while a per-pass gate is active
        MaintenancePassGuard.SuspensionSnapshot global = guard.suspend("deploy: rolling restart");
        assertThat(global.suspended()).isTrue();
        clock.advanceMillis(1_000L);
        guard.run(PASS, suspendedBody::incrementAndGet);
        guard.run(OTHER, otherBody::incrementAndGet);
        assertThat(suspendedBody.get()).isZero();
        assertThat(otherBody.get())
                .as("the process-wide gate governs every pass, including the suspended one")
                .isEqualTo(1);
        assertThat(row(PASS).passSuspendedTicks()).isEqualTo(1);
        assertThat(row(PASS).suspended()).isEqualTo(1);
        assertThat(row(OTHER).suspended()).isEqualTo(1);
        guard.resume(global.suspensionId());

        clock.advanceMillis(1_000L);
        guard.run(PASS, suspendedBody::incrementAndGet);
        assertThat(suspendedBody.get()).isZero();
        assertThat(row(PASS).passSuspendedTicks()).isEqualTo(2);
    }

    @Test
    @DisplayName("DOD-06: the exact per-pass token resumes that pass and nothing else")
    void shouldResumeOnlyTheNamedPassWithItsExactToken() {
        MaintenancePassGuard.PassSuspensionSnapshot gate = guard.suspend(PASS, "incident");
        guard.suspend(OTHER, "sibling incident");
        AtomicInteger touched = new AtomicInteger();
        guard.run(PASS, touched::incrementAndGet);
        guard.run(OTHER, touched::incrementAndGet);
        MaintenancePassGuard.PassSnapshot otherBefore = row(OTHER);
        int auditBefore = guard.auditSize();

        MaintenancePassGuard.PassSuspensionSnapshot released =
                guard.resume(PASS, gate.suspensionId());

        assertThat(released.pass()).isEqualTo(PASS);
        assertThat(released.suspended()).isFalse();
        assertThat(released.suspensionId())
                .as("the released interval is echoed back")
                .isEqualTo(gate.suspensionId());
        assertThat(released.suspendedAt()).isEqualTo(START);
        assertThat(released.reason()).isEqualTo("incident");
        assertThat(guard.passSuspension(PASS).suspended()).isFalse();
        assertThat(guard.passSuspension(PASS).suspensionId()).isNull();
        assertThat(guard.suspension().suspended()).isFalse();

        MaintenancePassGuard.PassSnapshot resumedRow = row(PASS);
        assertThat(resumedRow.passSuspended()).isFalse();
        assertThat(resumedRow.passSuspensionId()).isNull();
        assertThat(resumedRow.passSuspendedAt()).isNull();
        assertThat(resumedRow.passSuspensionReason()).isNull();
        assertThat(resumedRow.passSuspendedTicks())
                .as("resume resets no counter, it only reopens the gate")
                .isEqualTo(1);
        assertThat(resumedRow.lastPassSuspendedAt()).isEqualTo(START);
        assertThat(resumedRow.state()).isEqualTo(CircuitState.CLOSED);
        assertThat(resumedRow.consecutiveFailures()).isZero();
        assertThat(resumedRow.suspended()).isZero();
        assertThat(guard.auditSize())
                .as("gates never write to the guard's bounded AuditTrail")
                .isEqualTo(auditBefore);

        MaintenancePassGuard.PassSnapshot otherRow = row(OTHER);
        assertThat(otherRow.passSuspended())
                .as("the sibling pass keeps its own gate")
                .isTrue();
        assertThat(otherRow.passSuspensionReason()).isEqualTo("sibling incident");
        assertThat(otherRow.passSuspendedTicks()).isEqualTo(otherBefore.passSuspendedTicks());
        assertThat(guard.passSuspension(OTHER).suspended()).isTrue();

        clock.advanceMillis(1_000L);
        guard.run(PASS, touched::incrementAndGet);
        guard.run(OTHER, touched::incrementAndGet);
        assertThat(touched.get())
                .as("only the resumed pass executes again")
                .isEqualTo(1);
        assertThat(row(PASS).succeeded()).isEqualTo(1);
        assertThat(row(PASS).lastOutcome()).isEqualTo(MaintenancePassGuard.Outcome.SUCCEEDED);
        assertThat(row(OTHER).passSuspendedTicks()).isEqualTo(2);
    }

    @Test
    @DisplayName("DOD-07: a stale or blank per-pass token is a conflict that changes nothing")
    void shouldRefuseBlankOrStalePerPassTokenWithoutMutatingState() {
        MaintenancePassGuard.PassSuspensionSnapshot gate = guard.suspend(PASS, "incident");
        java.util.List<MaintenancePassGuard.PassSnapshot> before = guard.snapshot();
        int auditBefore = guard.auditSize();

        for (String token : new String[] {"stale-token", "",
                gate.suspensionId().toUpperCase(java.util.Locale.ROOT),
                " " + gate.suspensionId()}) {
            assertThatThrownBy(() -> guard.resume(PASS, token))
                    .as("token [%s] is not the active per-pass token", token)
                    .isInstanceOf(PassSuspensionConflictException.class)
                    .satisfies(thrown -> assertThat(
                            ((PassSuspensionConflictException) thrown).kind())
                            .isEqualTo(PassSuspensionConflictException.Kind.TOKEN_MISMATCH));
        }
        // a pass with no gate of its own reports NOT_SUSPENDED, never the sibling's token
        assertThatThrownBy(() -> guard.resume(OTHER, gate.suspensionId()))
                .isInstanceOf(PassSuspensionConflictException.class)
                .satisfies(thrown -> assertThat(
                        ((PassSuspensionConflictException) thrown).kind())
                        .isEqualTo(PassSuspensionConflictException.Kind.NOT_SUSPENDED));

        assertThat(guard.passSuspension(PASS)).isEqualTo(gate);
        assertThat(guard.suspension().suspended()).isFalse();
        assertThat(guard.snapshot())
                .as("every pass row is byte-identical after each refusal")
                .isEqualTo(before);
        assertThat(guard.auditSize()).isEqualTo(auditBefore);
    }

    private MaintenancePassGuard.PassSnapshot row(MaintenancePass pass) {
        return guard.snapshot().stream()
                .filter(row -> row.pass() == pass)
                .findFirst()
                .orElseThrow();
    }

    /** Deterministic clock: only the test moves time. */
    private static final class MutableClock extends Clock {

        private Instant now;

        private MutableClock(Instant start) {
            this.now = start;
        }

        private void advanceMillis(long millis) {
            now = now.plusMillis(millis);
        }

        @Override
        public Instant instant() {
            return now;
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
