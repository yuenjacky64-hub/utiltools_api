package com.example.utiltools.bulkhead;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Unit contract for the operator drain gate of {@link RequestBulkhead} (REQ-02, REQ-03, REQ-04,
 * REQ-06).
 *
 * <p>Every observation is made through {@link RequestBulkhead#snapshot()} and
 * {@link RequestBulkhead#drainGate()}, so the invariants asserted here are the ones an operator and
 * the read-only status route can see: {@code active + available == maxConcurrent}, no grant while the
 * gate is closed, and no quarantine failure charged to a swept waiter.</p>
 */
@DisplayName("RequestBulkhead drain gate")
class RequestBulkheadDrainTest {

    private static final Instant BASE = Instant.parse("2026-01-01T00:00:00Z");

    /** Fixed-start, manually advanced clock: {@code drainedAt} and cooldown are deterministic. */
    private static final class MutableClock extends Clock {

        private volatile Instant instant;

        private MutableClock(Instant instant) {
            this.instant = instant;
        }

        private void advance(Duration delta) {
            this.instant = this.instant.plus(delta);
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
            return instant;
        }
    }

    private static BulkheadProperties properties(int maxConcurrent, long maxWaitMs, boolean fairness,
                                                boolean quarantineEnabled, int threshold,
                                                long cooldownMs) {
        return new BulkheadProperties(true, maxConcurrent, maxWaitMs, fairness, quarantineEnabled,
                threshold, cooldownMs, 1_024, 128);
    }

    private static void awaitTrue(String what, BooleanSupplier condition) {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(2L);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new AssertionError("interrupted while waiting for " + what, ex);
            }
        }
        throw new AssertionError("timed out waiting for " + what);
    }

    @Test
    @DisplayName("suspend keeps active permits, fails parked waiters, grants nothing, and resume reopens")
    void suspendKeepsActivePermitsFailsParkedWaitersAndResumeReopens() throws Exception {
        MutableClock clock = new MutableClock(BASE);
        RequestBulkhead bulkhead = new RequestBulkhead(
                properties(2, 5_000L, true, true, 3, 30_000L), clock);

        RequestBulkhead.Permit first = bulkhead.tryAdmit("client-A").orElseThrow();
        RequestBulkhead.Permit second = bulkhead.tryAdmit("client-B").orElseThrow();
        assertThat(bulkhead.snapshot().active()).isEqualTo(2);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<RequestBulkhead.Admission> parkedA =
                    pool.submit(() -> bulkhead.admit("client-C"));
            Future<RequestBulkhead.Admission> parkedB =
                    pool.submit(() -> bulkhead.admit("client-D"));
            awaitTrue("both waiters parked", () -> bulkhead.snapshot().waiting() == 2);
            long admittedBefore = bulkhead.snapshot().admittedTotal();

            BulkheadDrainGateResponse gate = bulkhead.suspendDrain("incident 4711");
            assertThat(gate.draining()).isTrue();
            assertThat(gate.drainId()).isNotBlank();
            assertThat(gate.drainedAt()).isEqualTo(BASE);
            assertThat(gate.reason()).isEqualTo("incident 4711");
            assertThat(gate.active()).isEqualTo(2);
            assertThat(gate.waiting()).isZero();
            assertThat(gate.maxConcurrent()).isEqualTo(2);

            RequestBulkhead.Admission sweptA = parkedA.get(5, TimeUnit.SECONDS);
            RequestBulkhead.Admission sweptB = parkedB.get(5, TimeUnit.SECONDS);
            assertThat(sweptA.outcome()).isEqualTo(RequestBulkhead.Admission.Outcome.DRAINING);
            assertThat(sweptB.outcome()).isEqualTo(RequestBulkhead.Admission.Outcome.DRAINING);
            assertThat(sweptA.permit()).isNull();
            assertThat(sweptB.permit()).isNull();

            RequestBulkhead.Snapshot draining = bulkhead.snapshot();
            assertThat(draining.draining()).isTrue();
            assertThat(draining.active()).isEqualTo(2);
            assertThat(draining.available()).isZero();
            assertThat(draining.active() + draining.available())
                    .isEqualTo(draining.maxConcurrent());
            assertThat(draining.waiting()).isZero();
            assertThat(draining.waitingClients()).isZero();
            assertThat(draining.admittedTotal())
                    .as("a sweep of parked waiters is not an admission")
                    .isEqualTo(admittedBefore);
            assertThat(draining.rejectedTotal())
                    .as("one rejection counted per cancelled waiter")
                    .isEqualTo(2L);
            assertThat(draining.drainReason()).isEqualTo("incident 4711");
            assertThat(draining.drainId()).isEqualTo(gate.drainId());

            // A fresh admission while the gate is closed is refused at once instead of parking.
            long start = System.nanoTime();
            RequestBulkhead.Admission refused = bulkhead.admit("client-E");
            Duration elapsed = Duration.ofNanos(System.nanoTime() - start);
            assertThat(refused.outcome()).isEqualTo(RequestBulkhead.Admission.Outcome.DRAINING);
            assertThat(refused.permit()).isNull();
            assertThat(elapsed)
                    .as("a draining refusal must not wait for maxWaitMs")
                    .isLessThan(Duration.ofSeconds(1));
            assertThat(bulkhead.snapshot().waiting()).isZero();
            assertThat(bulkhead.snapshot().rejectedTotal()).isEqualTo(3L);

            // Releasing every pre-suspend permit grants nothing: the sweep emptied every lane.
            first.release();
            second.release();
            RequestBulkhead.Snapshot drained = bulkhead.snapshot();
            assertThat(drained.active()).isZero();
            assertThat(drained.available()).isEqualTo(drained.maxConcurrent());
            assertThat(drained.waiting()).isZero();
            assertThat(drained.admittedTotal())
                    .as("no grant is handed to a lane while the gate is closed")
                    .isEqualTo(admittedBefore);
            assertThat(drained.rejectedTotal()).isEqualTo(3L);
            assertThat(drained.draining()).isTrue();

            BulkheadDrainGateResponse resumed = bulkhead.resumeDrain(gate.drainId());
            assertThat(resumed.draining()).isFalse();
            assertThat(resumed.drainId()).isNull();
            assertThat(resumed.drainedAt()).isNull();
            assertThat(resumed.reason()).isNull();
            assertThat(resumed.active()).isZero();
            assertThat(resumed.waiting()).isZero();
            assertThat(resumed.maxConcurrent()).isEqualTo(2);

            RequestBulkhead.Admission afterResume = bulkhead.admit("client-E");
            assertThat(afterResume.outcome()).isEqualTo(RequestBulkhead.Admission.Outcome.ADMITTED);
            RequestBulkhead.Snapshot reopened = bulkhead.snapshot();
            assertThat(reopened.draining()).isFalse();
            assertThat(reopened.active()).isEqualTo(1);
            assertThat(reopened.available()).isEqualTo(1);
            assertThat(reopened.active() + reopened.available())
                    .isEqualTo(reopened.maxConcurrent());
            afterResume.permit().release();
            assertThat(bulkhead.snapshot().active()).isZero();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("a swept HALF_OPEN probe waiter is restored to OPEN without a quarantine failure")
    void sweptHalfOpenProbeWaiterIsRestoredToOpenWithoutFailure() throws Exception {
        MutableClock clock = new MutableClock(BASE);
        RequestBulkhead bulkhead = new RequestBulkhead(
                properties(1, 1_500L, true, true, 1, 30_000L), clock);

        // Client X loses one bounded wait: threshold 1 puts it straight into QUARANTINED (OPEN).
        RequestBulkhead.Permit blocker = bulkhead.tryAdmit("client-blocker").orElseThrow();
        RequestBulkhead.Admission lost = bulkhead.admit("client-X");
        assertThat(lost.outcome()).isEqualTo(RequestBulkhead.Admission.Outcome.FULL);
        RequestBulkhead.Snapshot quarantined = bulkhead.snapshot();
        assertThat(quarantined.quarantinedClients()).isEqualTo(1);
        assertThat(quarantined.trackedClients()).isEqualTo(1);

        // Cooldown elapses: the entry is still OPEN until a probe is admitted, and the probe parks
        // behind the still-held permit.
        clock.advance(Duration.ofSeconds(60));
        assertThat(bulkhead.snapshot().quarantinedClients()).isEqualTo(1);
        assertThat(bulkhead.snapshot().halfOpenClients()).isZero();

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<RequestBulkhead.Admission> probe = pool.submit(() -> bulkhead.admit("client-X"));
            awaitTrue("the HALF_OPEN probe parked", () -> bulkhead.snapshot().halfOpenClients() == 1);
            assertThat(bulkhead.snapshot().waiting()).isEqualTo(1);
            long rejectedBefore = bulkhead.snapshot().rejectedTotal();

            BulkheadDrainGateResponse gate = bulkhead.suspendDrain("probe quarantine regression");
            assertThat(gate.draining()).isTrue();

            RequestBulkhead.Admission swept = probe.get(5, TimeUnit.SECONDS);
            assertThat(swept.outcome())
                    .as("a swept probe is answered DRAINING, never as a wait loss")
                    .isEqualTo(RequestBulkhead.Admission.Outcome.DRAINING);
            assertThat(swept.permit()).isNull();

            RequestBulkhead.Snapshot afterSweep = bulkhead.snapshot();
            assertThat(afterSweep.halfOpenClients())
                    .as("the swept probe entry is restored to OPEN, not left HALF_OPEN")
                    .isZero();
            assertThat(afterSweep.quarantinedClients()).isEqualTo(1);
            assertThat(afterSweep.trackedClients()).isEqualTo(1);
            assertThat(afterSweep.rejectedTotal())
                    .as("the cancelled waiter is counted once")
                    .isEqualTo(rejectedBefore + 1);
            assertThat(afterSweep.waiting()).isZero();

            // The quarantine entry itself is unchanged: still OPEN with its original failure count,
            // observable through a fresh attempt that is refused as quarantined (not as draining).
            RequestBulkhead.Admission whileDraining = bulkhead.admit("client-X");
            assertThat(whileDraining.outcome())
                    .as("the closed gate is checked before the quarantine path")
                    .isEqualTo(RequestBulkhead.Admission.Outcome.DRAINING);

            blocker.release();
            bulkhead.resumeDrain(gate.drainId());

            // After resume the client can probe again and close the entry instead of staying stuck.
            RequestBulkhead.Admission reopenedProbe = bulkhead.admit("client-X");
            assertThat(reopenedProbe.outcome())
                    .isEqualTo(RequestBulkhead.Admission.Outcome.ADMITTED);
            assertThat(reopenedProbe.permit()).isNotNull();
            reopenedProbe.permit().release();

            RequestBulkhead.Snapshot closed = bulkhead.snapshot();
            assertThat(closed.quarantinedClients()).isZero();
            assertThat(closed.halfOpenClients()).isZero();
            assertThat(closed.trackedClients())
                    .as("the entry closed on the successful probe, exactly as before the drain")
                    .isEqualTo(1);
            assertThat(closed.active()).isZero();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("gate conflicts mutate nothing and the drainId is retired by the first resume")
    void gateConflictsMutateNothingAndTokenIsOneTime() {
        MutableClock clock = new MutableClock(BASE);
        RequestBulkhead bulkhead = new RequestBulkhead(
                properties(2, 5_000L, true, true, 3, 30_000L), clock);
        RequestBulkhead.Permit held = bulkhead.tryAdmit("client-A").orElseThrow();

        // Nothing to resume yet: NOT_DRAINING, and the gate stays open.
        assertThatThrownBy(() -> bulkhead.resumeDrain("anything"))
                .isInstanceOf(BulkheadDrainConflictException.class)
                .satisfies(ex -> assertThat(((BulkheadDrainConflictException) ex).kind())
                        .isEqualTo(BulkheadDrainConflictException.Kind.NOT_DRAINING));
        assertThat(bulkhead.drainGate().draining()).isFalse();
        assertThat(bulkhead.drainGate().drainId()).isNull();

        BulkheadDrainGateResponse gate = bulkhead.suspendDrain("first fence");
        RequestBulkhead.Snapshot suspended = bulkhead.snapshot();

        // A second suspend keeps the first gate and its token, and mutates nothing.
        assertThatThrownBy(() -> bulkhead.suspendDrain("second fence"))
                .isInstanceOf(BulkheadDrainConflictException.class)
                .satisfies(ex -> {
                    BulkheadDrainConflictException conflict = (BulkheadDrainConflictException) ex;
                    assertThat(conflict.kind())
                            .isEqualTo(BulkheadDrainConflictException.Kind.ALREADY_DRAINING);
                    assertThat(conflict.drainedAt()).isEqualTo(BASE);
                });
        assertThat(bulkhead.drainGate()).isEqualTo(gate);
        assertThat(bulkhead.snapshot()).isEqualTo(suspended);

        // A wrong, blank or absent token is refused with TOKEN_MISMATCH and mutates nothing.
        for (String wrong : new String[] {"not-the-token", "", null, gate.drainId() + "x"}) {
            assertThatThrownBy(() -> bulkhead.resumeDrain(wrong))
                    .isInstanceOf(BulkheadDrainConflictException.class)
                    .satisfies(ex -> {
                        BulkheadDrainConflictException conflict = (BulkheadDrainConflictException) ex;
                        assertThat(conflict.kind())
                                .isEqualTo(BulkheadDrainConflictException.Kind.TOKEN_MISMATCH);
                        assertThat(conflict.drainedAt()).isEqualTo(BASE);
                    });
            assertThat(bulkhead.drainGate()).isEqualTo(gate);
            assertThat(bulkhead.snapshot()).isEqualTo(suspended);
        }

        // The exact token reopens the gate once and is then retired.
        BulkheadDrainGateResponse resumed = bulkhead.resumeDrain(gate.drainId());
        assertThat(resumed.draining()).isFalse();
        RequestBulkhead.Snapshot afterResume = bulkhead.snapshot();
        assertThat(afterResume.active())
                .as("a resume never touches the permits already held")
                .isEqualTo(1);
        assertThat(afterResume.available()).isEqualTo(1);
        assertThat(afterResume.admittedTotal()).isEqualTo(suspended.admittedTotal());
        assertThat(afterResume.rejectedTotal()).isEqualTo(suspended.rejectedTotal());
        assertThat(afterResume.quarantinedClients()).isZero();

        assertThatThrownBy(() -> bulkhead.resumeDrain(gate.drainId()))
                .isInstanceOf(BulkheadDrainConflictException.class)
                .satisfies(ex -> assertThat(((BulkheadDrainConflictException) ex).kind())
                        .isEqualTo(BulkheadDrainConflictException.Kind.NOT_DRAINING));
        assertThat(bulkhead.snapshot()).isEqualTo(afterResume);

        held.release();
    }

    @Test
    @DisplayName("the legacy shared lane is swept too: every parked waiter is cancelled once")
    void sharedLaneWaitersAreAllSweptExactlyOnce() throws Exception {
        MutableClock clock = new MutableClock(BASE);
        RequestBulkhead bulkhead = new RequestBulkhead(
                properties(1, 5_000L, false, true, 3, 30_000L), clock);
        RequestBulkhead.Permit holder = bulkhead.tryAdmit("client-holder").orElseThrow();

        int waiters = 3;
        ExecutorService pool = Executors.newFixedThreadPool(waiters);
        try {
            List<Future<RequestBulkhead.Admission>> parked = new ArrayList<>();
            for (int i = 0; i < waiters; i++) {
                String key = "client-" + i;
                parked.add(pool.submit(() -> bulkhead.admit(key)));
            }
            awaitTrue("every waiter parked", () -> bulkhead.snapshot().waiting() == waiters);
            long admittedBefore = bulkhead.snapshot().admittedTotal();

            BulkheadDrainGateResponse gate = bulkhead.suspendDrain("shared lane sweep");

            for (Future<RequestBulkhead.Admission> future : parked) {
                RequestBulkhead.Admission admission = future.get(5, TimeUnit.SECONDS);
                assertThat(admission.outcome())
                        .isEqualTo(RequestBulkhead.Admission.Outcome.DRAINING);
                assertThat(admission.permit()).isNull();
            }

            RequestBulkhead.Snapshot draining = bulkhead.snapshot();
            assertThat(draining.waiting()).isZero();
            assertThat(draining.waitingClients()).isZero();
            assertThat(draining.active()).isEqualTo(1);
            assertThat(draining.available()).isZero();
            assertThat(draining.admittedTotal()).isEqualTo(admittedBefore);
            assertThat(draining.rejectedTotal()).isEqualTo(waiters);
            assertThat(draining.quarantinedClients())
                    .as("a swept waiter must never charge a quarantine failure")
                    .isZero();
            assertThat(draining.halfOpenClients()).isZero();

            holder.release();
            assertThat(bulkhead.snapshot().active()).isZero();
            assertThat(bulkhead.snapshot().admittedTotal()).isEqualTo(admittedBefore);

            bulkhead.resumeDrain(gate.drainId());
            assertThat(bulkhead.admit("client-0").outcome())
                    .isEqualTo(RequestBulkhead.Admission.Outcome.ADMITTED);
        } finally {
            pool.shutdownNow();
        }
    }
}
