package com.example.utiltools.bulkhead;

import java.lang.reflect.Field;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import com.example.utiltools.ratelimit.ClientKeyResolver;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Per-client quarantine machine: threshold, fast-fail, cooldown probe, generation fencing, the bounded
 * registry and the validated configuration surface.
 *
 * <p>Determinism comes from a mutable {@link Clock} (the repo's per-package precedent), so cooldown
 * arithmetic and {@code Retry-After} never depend on wall-clock time. The bounded wait is deliberately
 * short (50-600 ms) and every loss is provoked the same way: the only permit is held by an unrelated
 * client, so the attempt under test enters a wait lane and loses it.</p>
 */
@DisplayName("RequestBulkhead quarantine")
class RequestBulkheadQuarantineTest {

    private static final Instant BASE = Instant.parse("2026-01-01T00:00:00Z");
    private static final String CLIENT = "client-Z";

    /** Fixed-start, manually advanced clock so cooldown and {@code Retry-After} are deterministic. */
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

    private static BulkheadProperties quarantineProperties(boolean fairness, boolean enabled,
                                                            int threshold, long cooldownMs,
                                                            int maxTracked, int logCapacity) {
        return new BulkheadProperties(true, 1, 50L, fairness, enabled, threshold, cooldownMs,
                maxTracked, logCapacity);
    }

    private static BulkheadProperties quarantineProperties(boolean fairness, int threshold,
                                                            long cooldownMs, int maxTracked) {
        return quarantineProperties(fairness, true, threshold, cooldownMs, maxTracked, 128);
    }

    private static BulkheadProperties quarantineProperties(long maxWaitMs, int threshold,
                                                           long cooldownMs, int printLogCapacity) {
        return new BulkheadProperties(true, 1, maxWaitMs, true, true, threshold, cooldownMs, 1_024,
                printLogCapacity);
    }

    private static void awaitTrue(String what, java.util.function.BooleanSupplier condition) {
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

    private static RequestBulkhead.Permit holdSinglePermit(RequestBulkhead bulkhead) {
        Optional<RequestBulkhead.Permit> permit = bulkhead.tryAdmit("holder");
        assertThat(permit).as("holder must get the single permit").isPresent();
        return permit.orElseThrow();
    }

    /** One attempt that enters a wait lane and loses its bounded wait, so it counts as a timeout. */
    private static RequestBulkhead.Admission loseWait(RequestBulkhead bulkhead, String key) {
        RequestBulkhead.Admission admission = bulkhead.admit(key);
        assertThat(admission.outcome()).as("a lost wait reports FULL").isEqualTo(
                RequestBulkhead.Admission.Outcome.FULL);
        return admission;
    }

    private static Object quarantineEntry(RequestBulkhead bulkhead, String key) throws Exception {
        Field map = RequestBulkhead.class.getDeclaredField("quarantine");
        map.setAccessible(true);
        Object entry = ((Map<?, ?>) map.get(bulkhead)).get(key);
        assertThat(entry).as("quarantine entry for %s", key).isNotNull();
        return entry;
    }

    private static long longField(Object entry, String name) throws Exception {
        Field field = entry.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.getLong(entry);
    }

    private static Object objectField(Object entry, String name) throws Exception {
        Field field = entry.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(entry);
    }

    private static void setField(Object entry, String name, Object value) throws Exception {
        Field field = entry.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(entry, value);
    }

    private static void setLongField(Object entry, String name, long value) throws Exception {
        Field field = entry.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.setLong(entry, value);
    }

    @Test
    @DisplayName("consecutive lost waits open quarantine and an OPEN attempt fails fast without a lane")
    void consecutiveTimeoutsOpenQuarantineAndOpenFailsFast() {
        MutableClock clock = new MutableClock(BASE);
        RequestBulkhead bulkhead = new RequestBulkhead(quarantineProperties(50L, 3, 30_000L, 128),
                clock);
        RequestBulkhead.Permit holder = holdSinglePermit(bulkhead);

        loseWait(bulkhead, CLIENT);
        assertThat(bulkhead.snapshot().quarantinedClients()).isZero();
        loseWait(bulkhead, CLIENT);
        assertThat(bulkhead.snapshot().quarantinedClients()).isZero();
        loseWait(bulkhead, CLIENT);

        RequestBulkhead.Snapshot opened = bulkhead.snapshot();
        assertThat(opened.quarantinedClients()).isEqualTo(1);
        assertThat(opened.halfOpenClients()).isZero();
        assertThat(opened.trackedClients()).isEqualTo(1);
        assertThat(opened.rejectedTotal()).isEqualTo(3L);
        assertThat(opened.active()).isEqualTo(1);

        BulkheadQuarantineListResponse listing = bulkhead.quarantineListing();
        assertThat(listing.threshold()).isEqualTo(3);
        assertThat(listing.cooldownMs()).isEqualTo(30_000L);
        assertThat(listing.entries()).hasSize(1);
        BulkheadQuarantineEntry entry = listing.entries().get(0);
        assertThat(entry.state()).isEqualTo(BulkheadQuarantineState.OPEN);
        assertThat(entry.consecutiveFailures()).isEqualTo(3);
        assertThat(entry.openedAt()).isEqualTo(BASE);
        assertThat(entry.nextProbeAt()).isEqualTo(BASE.plusMillis(30_000L));
        assertThat(entry.halfOpen()).isFalse();
        assertThat(entry.quarantineId()).isNotBlank().isNotEqualTo(CLIENT);
        assertThat(listing.transitions()).hasSize(1);
        BulkheadQuarantineTransition row = listing.transitions().get(0);
        assertThat(row.fromState()).isEqualTo(BulkheadQuarantineState.CLOSED);
        assertThat(row.toState()).isEqualTo(BulkheadQuarantineState.OPEN);
        assertThat(row.trigger()).isEqualTo(BulkheadQuarantineTrigger.TIMEOUT_THRESHOLD);
        assertThat(row.quarantineId()).isEqualTo(entry.quarantineId());
        assertThat(row.consecutiveFailures()).isEqualTo(3);
        assertThat(row.at()).isEqualTo(BASE);

        // Fourth attempt: fast-fail before any lane insert or permit acquisition.
        long start = System.nanoTime();
        RequestBulkhead.Admission refused = bulkhead.admit(CLIENT);
        Duration took = Duration.ofNanos(System.nanoTime() - start);
        assertThat(refused.outcome())
                .isEqualTo(RequestBulkhead.Admission.Outcome.CLIENT_QUARANTINED);
        assertThat(refused.permit()).isNull();
        assertThat(refused.quarantineId()).isEqualTo(entry.quarantineId());
        assertThat(refused.retryAfterSeconds()).isEqualTo(30L);
        assertThat(refused.threshold()).isEqualTo(3);
        assertThat(took).isLessThan(Duration.ofMillis(250));

        RequestBulkhead.Snapshot afterRefusal = bulkhead.snapshot();
        assertThat(afterRefusal.waiting()).isZero();
        assertThat(afterRefusal.waitingClients()).isZero();
        assertThat(afterRefusal.active()).isEqualTo(1);
        assertThat(afterRefusal.rejectedTotal()).isEqualTo(4L);
        assertThat(afterRefusal.admittedTotal()).isEqualTo(1L);

        holder.release();
        assertThat(bulkhead.snapshot().active()).isZero();
    }

    @Test
    @DisplayName("cooldown admits exactly one HALF_OPEN probe and a granted probe closes quarantine")
    void cooldownAdmitsExactlyOneProbeAndGrantCloses() throws Exception {
        MutableClock clock = new MutableClock(BASE);
        RequestBulkhead bulkhead =
                new RequestBulkhead(quarantineProperties(150L, 1, 30_000L, 128), clock);
        RequestBulkhead.Permit holder = holdSinglePermit(bulkhead);

        loseWait(bulkhead, CLIENT);
        BulkheadQuarantineEntry open = bulkhead.quarantineListing().entries().get(0);
        assertThat(open.state()).isEqualTo(BulkheadQuarantineState.OPEN);

        assertThat(bulkhead.admit(CLIENT).outcome())
                .as("still inside the cooldown")
                .isEqualTo(RequestBulkhead.Admission.Outcome.CLIENT_QUARANTINED);

        clock.advance(Duration.ofMillis(30_000L));

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<RequestBulkhead.Admission> probe = pool.submit(() -> bulkhead.admit(CLIENT));
            awaitTrue("the half-open probe to be admitted into the lane",
                    () -> bulkhead.snapshot().halfOpenClients() == 1);

            BulkheadQuarantineListResponse halfOpen = bulkhead.quarantineListing();
            assertThat(halfOpen.entries()).hasSize(1);
            assertThat(halfOpen.entries().get(0).state())
                    .isEqualTo(BulkheadQuarantineState.HALF_OPEN);
            assertThat(halfOpen.entries().get(0).halfOpen()).isTrue();

            // A second attempt while the single probe is live is refused, never queued.
            long start = System.nanoTime();
            RequestBulkhead.Admission second = bulkhead.admit(CLIENT);
            Duration took = Duration.ofNanos(System.nanoTime() - start);
            assertThat(second.outcome())
                    .isEqualTo(RequestBulkhead.Admission.Outcome.CLIENT_QUARANTINED);
            assertThat(second.retryAfterSeconds()).isGreaterThanOrEqualTo(1L);
            assertThat(took).isLessThan(Duration.ofMillis(250));
            // The refused attempt added no lane and no waiter: the live probe is the only waiter.
            assertThat(bulkhead.snapshot().waiting()).isEqualTo(1);
            assertThat(bulkhead.snapshot().waitingClients()).isEqualTo(1);

            holder.release();

            RequestBulkhead.Admission admitted = probe.get(5, TimeUnit.SECONDS);
            assertThat(admitted.outcome()).isEqualTo(RequestBulkhead.Admission.Outcome.ADMITTED);
            admitted.permit().release();
        } finally {
            pool.shutdownNow();
        }

        BulkheadQuarantineListResponse closed = bulkhead.quarantineListing();
        assertThat(closed.entries()).isEmpty();
        assertThat(closed.quarantinedClients()).isZero();
        assertThat(closed.halfOpenClients()).isZero();
        assertThat(closed.trackedClients()).isEqualTo(1);
        assertThat(closed.transitions()).hasSize(3);
        assertThat(closed.transitions().get(0).trigger())
                .isEqualTo(BulkheadQuarantineTrigger.PROBE_SUCCEEDED);
        assertThat(closed.transitions().get(1).trigger())
                .isEqualTo(BulkheadQuarantineTrigger.PROBE_GRANTED);
        assertThat(closed.transitions().get(2).trigger())
                .isEqualTo(BulkheadQuarantineTrigger.TIMEOUT_THRESHOLD);

        Object entry = quarantineEntry(bulkhead, CLIENT);
        assertThat(longField(entry, "consecutiveFailures")).isZero();
        assertThat(objectField(entry, "state")).isEqualTo(BulkheadQuarantineState.CLOSED);
        assertThat(objectField(entry, "quarantineId")).isNull();
        assertThat(bulkhead.snapshot().active()).isZero();
    }

    @Test
    @DisplayName("a timed-out HALF_OPEN probe reopens quarantine with a fresh cooldown")
    void probeTimeoutReopensQuarantine() {
        MutableClock clock = new MutableClock(BASE);
        RequestBulkhead bulkhead =
                new RequestBulkhead(quarantineProperties(150L, 1, 30_000L, 128), clock);
        RequestBulkhead.Permit holder = holdSinglePermit(bulkhead);

        loseWait(bulkhead, CLIENT);
        String quarantineId = bulkhead.quarantineListing().entries().get(0).quarantineId();

        Instant probeAt = BASE.plusMillis(30_000L);
        clock.advance(Duration.ofMillis(30_000L));

        // The probe enters the lane but the permit stays held, so the probe loses its bounded wait.
        loseWait(bulkhead, CLIENT);

        BulkheadQuarantineListResponse reopened = bulkhead.quarantineListing();
        assertThat(reopened.entries()).hasSize(1);
        BulkheadQuarantineEntry entry = reopened.entries().get(0);
        assertThat(entry.state()).isEqualTo(BulkheadQuarantineState.OPEN);
        assertThat(entry.halfOpen()).isFalse();
        assertThat(entry.quarantineId()).isEqualTo(quarantineId);
        assertThat(entry.consecutiveFailures()).isEqualTo(2);
        assertThat(entry.nextProbeAt()).isEqualTo(probeAt.plusMillis(30_000L));
        assertThat(entry.openedAt()).isEqualTo(probeAt);
        assertThat(reopened.transitions()).hasSize(3);
        assertThat(reopened.transitions().get(0).trigger())
                .isEqualTo(BulkheadQuarantineTrigger.PROBE_TIMED_OUT);
        assertThat(reopened.transitions().get(0).fromState())
                .isEqualTo(BulkheadQuarantineState.HALF_OPEN);
        assertThat(reopened.transitions().get(0).toState())
                .isEqualTo(BulkheadQuarantineState.OPEN);
        assertThat(reopened.transitions().get(1).trigger())
                .isEqualTo(BulkheadQuarantineTrigger.PROBE_GRANTED);

        // The fresh cooldown restarts: the very next attempt is refused again.
        RequestBulkhead.Admission refused = bulkhead.admit(CLIENT);
        assertThat(refused.outcome())
                .isEqualTo(RequestBulkhead.Admission.Outcome.CLIENT_QUARANTINED);
        assertThat(refused.retryAfterSeconds()).isEqualTo(30L);
        assertThat(bulkhead.snapshot().waiting()).isZero();

        holder.release();
    }

    @Test
    @DisplayName("a probe completion carrying a retired generation is ignored")
    void staleProbeCompletionIsIgnored() throws Exception {
        MutableClock clock = new MutableClock(BASE);
        RequestBulkhead bulkhead =
                new RequestBulkhead(quarantineProperties(600L, 1, 30_000L, 128), clock);
        RequestBulkhead.Permit holder = holdSinglePermit(bulkhead);

        loseWait(bulkhead, CLIENT);
        String quarantineId = bulkhead.quarantineListing().entries().get(0).quarantineId();
        clock.advance(Duration.ofMillis(30_000L));

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<RequestBulkhead.Admission> probe = pool.submit(() -> bulkhead.admit(CLIENT));
            awaitTrue("the half-open probe to be admitted into the lane",
                    () -> bulkhead.snapshot().halfOpenClients() == 1);
            int rowsAtProbe = bulkhead.quarantineListing().transitions().size();
            assertThat(rowsAtProbe).isEqualTo(2);
            assertThat(bulkhead.quarantineListing().transitions().get(0).trigger())
                    .isEqualTo(BulkheadQuarantineTrigger.PROBE_GRANTED);

            Object entry = quarantineEntry(bulkhead, CLIENT);
            long generation = longField(entry, "halfOpenGeneration");
            assertThat(generation).isPositive();

            // A live probe makes an operator reset a 409, so the retirement a reset performs is
            // applied directly here: CLOSED, counter 0, id retired, generation bumped. This is exactly
            // the state the generation fence defends against.
            setField(entry, "state", BulkheadQuarantineState.CLOSED);
            setField(entry, "consecutiveFailures", 0);
            setField(entry, "quarantineId", null);
            setField(entry, "openedAt", null);
            setField(entry, "nextProbeAt", null);
            setLongField(entry, "halfOpenGeneration", 0L);
            setLongField(entry, "probeGeneration", longField(entry, "probeGeneration") + 1L);
            long retiredGeneration = generation;

            holder.release();

            RequestBulkhead.Admission admitted = probe.get(5, TimeUnit.SECONDS);
            assertThat(admitted.outcome())
                    .as("the stale probe still receives its permit")
                    .isEqualTo(RequestBulkhead.Admission.Outcome.ADMITTED);
            admitted.permit().release();

            assertThat(longField(entry, "probeGeneration"))
                    .isEqualTo(retiredGeneration + 1L);
            assertThat(longField(entry, "consecutiveFailures")).isZero();
            assertThat(objectField(entry, "state")).isEqualTo(BulkheadQuarantineState.CLOSED);
            assertThat(objectField(entry, "quarantineId")).isNull();
            // The retired generation appended no transition row: no PROBE_SUCCEEDED was recorded.
            assertThat(bulkhead.quarantineListing().transitions()).hasSize(rowsAtProbe);
            assertThat(bulkhead.quarantineListing().transitions()).noneSatisfy(row ->
                    assertThat(row.trigger())
                            .isEqualTo(BulkheadQuarantineTrigger.PROBE_SUCCEEDED));
            assertThat(bulkhead.quarantineListing().entries()).isEmpty();
            assertThat(bulkhead.quarantineListing().operatorResetCount()).isZero();
            assertThat(bulkhead.snapshot().active()).isZero();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("a stale reset is refused and mutates nothing")
    void staleResetMutatesNothing() throws Exception {
        MutableClock clock = new MutableClock(BASE);
        RequestBulkhead bulkhead =
                new RequestBulkhead(quarantineProperties(50L, 1, 30_000L, 128), clock);
        RequestBulkhead.Permit holder = holdSinglePermit(bulkhead);

        loseWait(bulkhead, CLIENT);
        BulkheadQuarantineEntry entry = bulkhead.quarantineListing().entries().get(0);
        String quarantineId = entry.quarantineId();
        Object internal = quarantineEntry(bulkhead, CLIENT);
        long generationBefore = longField(internal, "probeGeneration");
        int rowsBefore = bulkhead.quarantineListing().transitions().size();

        assertThatThrownBy(() -> bulkhead.resetQuarantine(quarantineId,
                BulkheadQuarantineState.HALF_OPEN, 1))
                .isInstanceOf(BulkheadQuarantineConflictException.class)
                .hasMessageContaining("STATE_MISMATCH")
                .satisfies(ex -> assertThat(((BulkheadQuarantineConflictException) ex).reason())
                        .isEqualTo(BulkheadQuarantineConflictException.Reason.STATE_MISMATCH));

        assertThatThrownBy(() -> bulkhead.resetQuarantine(quarantineId,
                BulkheadQuarantineState.OPEN, 5))
                .isInstanceOf(BulkheadQuarantineConflictException.class)
                .hasMessageContaining("COUNT_MISMATCH")
                .satisfies(ex -> assertThat(((BulkheadQuarantineConflictException) ex).reason())
                        .isEqualTo(BulkheadQuarantineConflictException.Reason.COUNT_MISMATCH));

        assertThatThrownBy(() -> bulkhead.resetQuarantine("7f3c-not-a-live-id",
                BulkheadQuarantineState.OPEN, 1))
                .isInstanceOf(BulkheadQuarantineNotFoundException.class);

        BulkheadQuarantineListResponse after = bulkhead.quarantineListing();
        assertThat(after.entries()).hasSize(1);
        assertThat(after.entries().get(0)).isEqualTo(entry);
        assertThat(after.operatorResetCount()).isZero();
        assertThat(after.transitions()).hasSize(rowsBefore);
        assertThat(longField(internal, "probeGeneration")).isEqualTo(generationBefore);
        assertThat(longField(internal, "halfOpenGeneration")).isZero();
        assertThat(bulkhead.snapshot().quarantinedClients()).isEqualTo(1);

        holder.release();
    }

    @Test
    @DisplayName("a fenced reset closes the entry, retires the id and counts once")
    void successfulResetRetiresTheId() {
        MutableClock clock = new MutableClock(BASE);
        RequestBulkhead bulkhead =
                new RequestBulkhead(quarantineProperties(50L, 1, 30_000L, 128), clock);
        RequestBulkhead.Permit holder = holdSinglePermit(bulkhead);

        loseWait(bulkhead, CLIENT);
        String quarantineId = bulkhead.quarantineListing().entries().get(0).quarantineId();

        BulkheadQuarantineResetResponse reset = bulkhead.resetQuarantine(quarantineId,
                BulkheadQuarantineState.OPEN, 1);
        assertThat(reset.quarantineId()).isEqualTo(quarantineId);
        assertThat(reset.previousState()).isEqualTo(BulkheadQuarantineState.OPEN);
        assertThat(reset.state()).isEqualTo(BulkheadQuarantineState.CLOSED);
        assertThat(reset.consecutiveFailures()).isZero();
        assertThat(reset.operatorResetCount()).isEqualTo(1L);
        assertThat(reset.at()).isEqualTo(BASE);

        BulkheadQuarantineListResponse after = bulkhead.quarantineListing();
        assertThat(after.entries()).isEmpty();
        assertThat(after.quarantinedClients()).isZero();
        assertThat(after.operatorResetCount()).isEqualTo(1L);
        assertThat(after.transitions().get(0).trigger())
                .isEqualTo(BulkheadQuarantineTrigger.OPERATOR_RESET);
        assertThat(after.transitions().get(0).fromState())
                .isEqualTo(BulkheadQuarantineState.OPEN);
        assertThat(bulkhead.snapshot().operatorResetCount()).isEqualTo(1L);

        // The id is retired: a replay is a 404, not a second success.
        assertThatThrownBy(() -> bulkhead.resetQuarantine(quarantineId,
                BulkheadQuarantineState.OPEN, 1))
                .isInstanceOf(BulkheadQuarantineNotFoundException.class);

        holder.release();
        Optional<RequestBulkhead.Permit> admitted = bulkhead.tryAdmit(CLIENT);
        assertThat(admitted).isPresent();
        admitted.orElseThrow().release();
        assertThat(bulkhead.snapshot().quarantinedClients()).isZero();
    }

    @Test
    @DisplayName("a registry full of quarantined clients refuses a third registration, never evicts")
    void boundedRegistryRefusesToEvictLiveQuarantine() {
        MutableClock clock = new MutableClock(BASE);
        RequestBulkhead bulkhead = new RequestBulkhead(
                quarantineProperties(true, 1, 30_000L, 2), clock);
        RequestBulkhead.Permit holder = holdSinglePermit(bulkhead);

        loseWait(bulkhead, "client-A");
        loseWait(bulkhead, "client-B");
        BulkheadQuarantineListResponse two = bulkhead.quarantineListing();
        assertThat(two.trackedClients()).isEqualTo(2);
        assertThat(two.quarantinedClients()).isEqualTo(2);
        assertThat(two.entries()).hasSize(2);
        List<String> ids = two.entries().stream().map(BulkheadQuarantineEntry::quarantineId)
                .toList();

        // Third client's loss cannot be tracked: registration is refused, the live entries stay.
        loseWait(bulkhead, "client-C");
        BulkheadQuarantineListResponse three = bulkhead.quarantineListing();
        assertThat(three.trackedClients()).isEqualTo(2);
        assertThat(three.quarantinedClients()).isEqualTo(2);
        assertThat(three.entries().stream().map(BulkheadQuarantineEntry::quarantineId).toList())
                .containsExactlyInAnyOrderElementsOf(ids);
        assertThat(three.entries()).allSatisfy(entry ->
                assertThat(entry.state()).isEqualTo(BulkheadQuarantineState.OPEN));

        // Refusing to track is fail-open on admission: the untracked client is still admitted.
        holder.release();
        Optional<RequestBulkhead.Permit> untracked = bulkhead.tryAdmit("client-C");
        assertThat(untracked).isPresent();
        untracked.orElseThrow().release();
        assertThat(bulkhead.snapshot().quarantinedClients()).isEqualTo(2);
    }

    @Test
    @DisplayName("a CLOSED entry is the only eviction victim in a bounded registry")
    void boundedRegistryEvictsOnlyClosedEntries() {
        MutableClock clock = new MutableClock(BASE);
        RequestBulkhead bulkhead = new RequestBulkhead(
                quarantineProperties(true, 2, 30_000L, 1), clock);
        RequestBulkhead.Permit holder = holdSinglePermit(bulkhead);

        loseWait(bulkhead, "client-A");
        assertThat(bulkhead.quarantineListing().trackedClients()).isEqualTo(1);
        assertThat(bulkhead.quarantineListing().entries()).isEmpty();

        // The registry is full of a CLOSED entry, so client-B's registration evicts it.
        loseWait(bulkhead, "client-B");
        BulkheadQuarantineListResponse after = bulkhead.quarantineListing();
        assertThat(after.trackedClients()).isEqualTo(1);
        assertThat(after.quarantinedClients()).isZero();
        assertThat(after.entries()).isEmpty();
        assertThat(after.transitions()).isEmpty();

        holder.release();
    }

    @Test
    @DisplayName("FULL rejections that never entered a lane do not count towards quarantine")
    void fullRejectionsDoNotIncrement() {
        MutableClock clock = new MutableClock(BASE);
        RequestBulkhead bulkhead = new RequestBulkhead(
                new BulkheadProperties(true, 1, 0L, true, true, 1, 30_000L, 1_024, 128), clock);

        Optional<RequestBulkhead.Permit> holder = bulkhead.tryAdmit("holder");
        assertThat(holder).isPresent();

        for (int i = 0; i < 5; i++) {
            RequestBulkhead.Admission admission = bulkhead.admit(CLIENT);
            assertThat(admission.outcome()).isEqualTo(RequestBulkhead.Admission.Outcome.FULL);
        }

        RequestBulkhead.Snapshot snapshot = bulkhead.snapshot();
        assertThat(snapshot.trackedClients()).isZero();
        assertThat(snapshot.quarantinedClients()).isZero();
        assertThat(bulkhead.quarantineListing().transitions()).isEmpty();

        holder.orElseThrow().release();
        Optional<RequestBulkhead.Permit> admitted = bulkhead.tryAdmit(CLIENT);
        assertThat(admitted).isPresent();
        admitted.orElseThrow().release();
    }

    @Test
    @DisplayName("quarantine-enabled=false disables the whole machine")
    void disabledQuarantineTracksNothing() {
        MutableClock clock = new MutableClock(BASE);
        RequestBulkhead bulkhead = new RequestBulkhead(
                quarantineProperties(true, false, 1, 30_000L, 1_024, 128), clock);
        RequestBulkhead.Permit holder = holdSinglePermit(bulkhead);

        for (int i = 0; i < 5; i++) {
            RequestBulkhead.Admission admission = bulkhead.admit(CLIENT);
            assertThat(admission.outcome()).isEqualTo(RequestBulkhead.Admission.Outcome.FULL);
        }

        RequestBulkhead.Snapshot snapshot = bulkhead.snapshot();
        assertThat(snapshot.trackedClients()).isZero();
        assertThat(snapshot.quarantinedClients()).isZero();
        assertThat(snapshot.halfOpenClients()).isZero();
        assertThat(bulkhead.quarantineListing().entries()).isEmpty();
        assertThat(bulkhead.quarantineListing().transitions()).isEmpty();

        holder.release();
    }

    @Test
    @DisplayName("per-client fairness off never collapses quarantine onto the shared lane key")
    void fairnessOffKeepsQuarantinePerClient() {
        MutableClock clock = new MutableClock(BASE);
        RequestBulkhead bulkhead = new RequestBulkhead(
                quarantineProperties(false, 3, 30_000L, 1_024), clock);
        RequestBulkhead.Permit holder = holdSinglePermit(bulkhead);

        loseWait(bulkhead, "client-A");
        loseWait(bulkhead, "client-A");
        loseWait(bulkhead, "client-A");
        assertThat(bulkhead.quarantineListing().quarantinedClients()).isEqualTo(1);

        // A different client is refused for capacity only, never because of A's quarantine.
        RequestBulkhead.Admission other = bulkhead.admit("client-B");
        assertThat(other.outcome()).isEqualTo(RequestBulkhead.Admission.Outcome.FULL);
        BulkheadQuarantineListResponse listing = bulkhead.quarantineListing();
        assertThat(listing.trackedClients()).isEqualTo(2);
        assertThat(listing.quarantinedClients()).isEqualTo(1);
        assertThat(listing.entries()).hasSize(1);
        assertThat(listing.entries().get(0).consecutiveFailures()).isEqualTo(3);

        RequestBulkhead.Admission quarantined = bulkhead.admit("client-A");
        assertThat(quarantined.outcome())
                .isEqualTo(RequestBulkhead.Admission.Outcome.CLIENT_QUARANTINED);
        assertThat(quarantined.quarantineId())
                .isEqualTo(listing.entries().get(0).quarantineId());

        holder.release();
    }

    @Test
    @DisplayName("unknown and blank keys normalize to the unknown-client key")
    void blankKeyNormalizes() {
        MutableClock clock = new MutableClock(BASE);
        RequestBulkhead bulkhead =
                new RequestBulkhead(quarantineProperties(50L, 1, 30_000L, 128), clock);
        RequestBulkhead.Permit holder = holdSinglePermit(bulkhead);

        loseWait(bulkhead, "   ");
        BulkheadQuarantineListResponse listing = bulkhead.quarantineListing();
        assertThat(listing.entries()).hasSize(1);
        assertThat(bulkhead.admit(null).outcome())
                .isEqualTo(RequestBulkhead.Admission.Outcome.CLIENT_QUARANTINED);
        assertThat(listing.trackedClients()).isEqualTo(1);
        assertThat(quarantineKeyOf(bulkhead)).containsExactly(ClientKeyResolver.UNKNOWN_CLIENT);

        holder.release();
    }

    private static java.util.Set<String> quarantineKeyOf(RequestBulkhead bulkhead) {
        try {
            Field map = RequestBulkhead.class.getDeclaredField("quarantine");
            map.setAccessible(true);
            return java.util.Set.copyOf(((Map<?, ?>) map.get(bulkhead)).keySet().stream()
                    .map(Object::toString)
                    .toList());
        } catch (ReflectiveOperationException ex) {
            throw new AssertionError(ex);
        }
    }

    @Test
    @DisplayName("the quarantine block defaults hold on a bare construction")
    void propertyDefaults() {
        BulkheadProperties properties = new BulkheadProperties(true, 64, 0L);
        assertThat(properties.quarantineEnabled()).isTrue();
        assertThat(properties.quarantineThreshold()).isEqualTo(3);
        assertThat(properties.quarantineCooldownMs()).isEqualTo(30_000L);
        assertThat(properties.quarantineMaxTrackedClients()).isEqualTo(1_024);
        assertThat(properties.quarantineTransitionLogCapacity()).isEqualTo(128);
        assertThat(new BulkheadProperties(true, 64, 0L, false).quarantineThreshold()).isEqualTo(3);
    }

    @Test
    @DisplayName("every out-of-range quarantine property fails with the offending property named")
    void propertyValidation() {
        assertThatThrownBy(() -> new BulkheadProperties(true, 1, 0L, true, true, 0, 30_000L,
                1_024, 128))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("utiltools.bulkhead.quarantine-threshold");
        assertThatThrownBy(() -> new BulkheadProperties(true, 1, 0L, true, true, 101, 30_000L,
                1_024, 128))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("utiltools.bulkhead.quarantine-threshold");
        assertThatThrownBy(() -> new BulkheadProperties(true, 1, 0L, true, true, 3, -1L,
                1_024, 128))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("utiltools.bulkhead.quarantine-cooldown-ms");
        assertThatThrownBy(() -> new BulkheadProperties(true, 1, 0L, true, true, 3, 3_600_001L,
                1_024, 128))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("utiltools.bulkhead.quarantine-cooldown-ms");
        assertThatThrownBy(() -> new BulkheadProperties(true, 1, 0L, true, true, 3, 30_000L,
                0, 128))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("utiltools.bulkhead.quarantine-max-tracked-clients");
        assertThatThrownBy(() -> new BulkheadProperties(true, 1, 0L, true, true, 3, 30_000L,
                100_001, 128))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("utiltools.bulkhead.quarantine-max-tracked-clients");
        assertThatThrownBy(() -> new BulkheadProperties(true, 1, 0L, true, true, 3, 30_000L,
                1_024, 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("utiltools.bulkhead.quarantine-transition-log-capacity");
        assertThatThrownBy(() -> new BulkheadProperties(true, 1, 0L, true, true, 3, 30_000L,
                1_024, 4_097))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("utiltools.bulkhead.quarantine-transition-log-capacity");
    }

    @Test
    @DisplayName("the transition log is bounded to its configured capacity")
    void transitionLogIsBounded() {
        MutableClock clock = new MutableClock(BASE);
        RequestBulkhead bulkhead = new RequestBulkhead(
                new BulkheadProperties(true, 1, 50L, true, true, 1, 30_000L, 1_024, 2), clock);
        RequestBulkhead.Permit holder = holdSinglePermit(bulkhead);

        loseWait(bulkhead, CLIENT);
        clock.advance(Duration.ofMillis(30_000L));
        loseWait(bulkhead, CLIENT);
        clock.advance(Duration.ofMillis(30_000L));
        loseWait(bulkhead, CLIENT);

        List<BulkheadQuarantineTransition> transitions =
                bulkhead.quarantineListing().transitions();
        assertThat(transitions).hasSize(2);
        assertThat(transitions.get(0).trigger())
                .isEqualTo(BulkheadQuarantineTrigger.PROBE_TIMED_OUT);
        assertThat(transitions.get(1).trigger())
                .isEqualTo(BulkheadQuarantineTrigger.PROBE_GRANTED);

        holder.release();
    }

    @Test
    @DisplayName("a waiter timed out by the per-client cap counts as a wait loss and opens quarantine "
            + "without leaking a lane entry or a permit")
    void perClientCapTimeoutAdvancesWaitLossAndOpensQuarantine() {
        MutableClock clock = new MutableClock(BASE);
        // Four global permits but one per client: every lost wait below is caused by the cap alone.
        BulkheadProperties properties = new BulkheadProperties(true, 4, 50L, true, true, 3, 30_000L,
                1_024, 128, 1);
        RequestBulkhead bulkhead = new RequestBulkhead(properties, clock);
        RequestBulkhead.Permit holder = bulkhead.tryAdmit(CLIENT).orElseThrow();

        loseWait(bulkhead, CLIENT);
        assertThat(bulkhead.snapshot().quarantinedClients()).as("one wait loss is below threshold")
                .isZero();
        RequestBulkhead.Snapshot midway = bulkhead.snapshot();
        assertThat(midway.active()).as("the capped wait consumed no permit").isEqualTo(1);
        assertThat(midway.available()).isEqualTo(3);
        assertThat(midway.waiting()).isZero();
        assertThat(midway.waitingClients()).isZero();

        loseWait(bulkhead, CLIENT);
        assertThat(bulkhead.snapshot().quarantinedClients()).isZero();
        loseWait(bulkhead, CLIENT);

        RequestBulkhead.Snapshot opened = bulkhead.snapshot();
        assertThat(opened.quarantinedClients()).isEqualTo(1);
        assertThat(opened.halfOpenClients()).isZero();
        assertThat(opened.rejectedTotal()).isEqualTo(3L);
        assertThat(opened.active()).as("no active permit was leaked").isEqualTo(1);
        assertThat(opened.available()).isEqualTo(3);
        assertThat(opened.waiting()).as("no lane entry was leaked").isZero();
        assertThat(opened.waitingClients()).isZero();
        assertThat(bulkhead.clientActiveCounts()).containsOnlyKeys(CLIENT)
                .containsEntry(CLIENT, 1);

        BulkheadQuarantineListResponse listing = bulkhead.quarantineListing();
        assertThat(listing.entries()).hasSize(1);
        BulkheadQuarantineEntry entry = listing.entries().get(0);
        assertThat(entry.state()).isEqualTo(BulkheadQuarantineState.OPEN);
        assertThat(entry.consecutiveFailures()).isEqualTo(3);
        assertThat(entry.nextProbeAt()).isEqualTo(BASE.plusMillis(30_000L));
        assertThat(entry.quarantineId()).isNotBlank().isNotEqualTo(CLIENT);
        assertThat(listing.transitions()).hasSize(1);
        assertThat(listing.transitions().get(0).trigger())
                .isEqualTo(BulkheadQuarantineTrigger.TIMEOUT_THRESHOLD);

        // The quarantine is keyed by client identity, not by a lane key: another client is unaffected.
        RequestBulkhead.Permit other = bulkhead.tryAdmit("client-Y").orElseThrow();
        assertThat(bulkhead.snapshot().active()).isEqualTo(2);
        other.release();
        holder.release();

        RequestBulkhead.Snapshot drained = bulkhead.snapshot();
        assertThat(drained.active()).isZero();
        assertThat(drained.available()).isEqualTo(4);
        assertThat(drained.waiting()).isZero();
        assertThat(drained.quarantinedClients()).as("quarantine outlives the permit").isEqualTo(1);
        assertThat(bulkhead.clientActiveCounts()).isEmpty();
    }
}
