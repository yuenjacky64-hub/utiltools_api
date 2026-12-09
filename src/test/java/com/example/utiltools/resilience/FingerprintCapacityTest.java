package com.example.utiltools.resilience;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Quarantine-safe capacity behaviour of the per-fingerprint {@link CircuitBreaker}: a full map never
 * evicts an {@code OPEN} / {@code HALF_OPEN} machine, capacity exhaustion is an explicit bounded
 * refusal, read-only lookups do not steer the LRU victim, and a {@code CLOSED} victim is still
 * preferred once one exists.
 */
class FingerprintCapacityTest {

    private static final Instant START = Instant.parse("2026-01-01T00:00:00Z");
    private static final Duration COOLDOWN = Duration.ofSeconds(30);
    private static final Duration PROBE_LEASE = Duration.ofSeconds(10);
    private static final int FAILURE_THRESHOLD = 2;
    private static final int BOUND = 2;
    private static final String A = "A";
    private static final String B = "B";
    private static final String C = "C";

    private FingerprintCircuitBreakerTest.TestClock clock;
    private AuditTrail auditTrail;
    private CircuitBreaker breaker;

    @BeforeEach
    void setUp() {
        clock = new FingerprintCircuitBreakerTest.TestClock(START);
        auditTrail = new AuditTrail(64, clock);
        breaker = new CircuitBreaker("json-query",
                new CircuitBreakerConfig(FAILURE_THRESHOLD, 1, COOLDOWN, PROBE_LEASE),
                auditTrail, clock, BOUND);
    }

    // ---- DOD-01 / REQ-01 / REQ-02 --------------------------------------------------------

    @Test
    @DisplayName("A full map of quarantined machines refuses a new fingerprint instead of evicting one")
    void shouldRefuseNewFingerprintWhenEveryMachineIsQuarantined() {
        trip(A);
        trip(B);
        List<CircuitBreaker.FingerprintStateView> before = breaker.fingerprintStates();
        int rowsBefore = auditTrail.size();
        AtomicInteger invocations = new AtomicInteger();

        assertThatThrownBy(() -> breaker.execute(C, () -> {
            invocations.incrementAndGet();
            return "reached";
        })).isInstanceOf(CircuitBreakerOpenException.class)
                .satisfies(thrown -> {
                    CircuitBreakerOpenException refusal = (CircuitBreakerOpenException) thrown;
                    assertThat(refusal.state()).isEqualTo(CircuitState.CLOSED);
                    assertThat(refusal.resetAt()).isNull();
                    assertThat(refusal.reason()).contains("maxFingerprints=" + BOUND);
                });

        assertThat(invocations).hasValue(0);
        assertThat(breaker.fingerprintStates()).isEqualTo(before);
        assertThat(breaker.fingerprintStates()).hasSize(breaker.maxFingerprints());
        assertThat(breaker.fingerprintStates())
                .extracting(CircuitBreaker.FingerprintStateView::fingerprint)
                .containsExactly(A, B);
        assertThat(breaker.state(A)).isEqualTo(CircuitState.OPEN);
        assertThat(breaker.state(B)).isEqualTo(CircuitState.OPEN);
        assertThat(breaker.consecutiveFailures(A)).isEqualTo(FAILURE_THRESHOLD);
        assertThat(breaker.resetAt(A)).isEqualTo(START.plus(COOLDOWN));

        assertThat(auditTrail.size()).isEqualTo(rowsBefore + 1);
        assertThat(countRows(CircuitTrigger.CAPACITY_EXHAUSTED)).isEqualTo(1);
        assertThat(countRows(CircuitTrigger.CAPACITY_EXHAUSTED, C)).isEqualTo(1);
        assertThat(breaker.rejectedAdmissions()).isEqualTo(1);
        assertThat(breaker.evictedClosed()).isZero();
    }

    // ---- DOD-02 / REQ-06 ----------------------------------------------------------------

    @Test
    @DisplayName("Sustained pressure keeps the machine map and the audit trail bounded and fails closed each time")
    void shouldKeepMachineMapAndAuditTrailBoundedUnderSustainedPressure() {
        trip(A);
        trip(B);
        List<CircuitBreaker.FingerprintStateView> quarantined = breaker.fingerprintStates();
        long quarantineRows = countRows(CircuitTrigger.QUARANTINE);
        AtomicInteger invocations = new AtomicInteger();

        int attempts = 50;
        for (int i = 0; i < attempts; i++) {
            String fingerprint = "new-" + i;
            assertThatThrownBy(() -> breaker.execute(fingerprint, () -> {
                invocations.incrementAndGet();
                return "reached";
            })).isInstanceOf(CircuitBreakerOpenException.class);
        }

        assertThat(invocations).hasValue(0);
        assertThat(breaker.fingerprintStates()).hasSize(BOUND);
        assertThat(breaker.fingerprintStates()).isEqualTo(quarantined);
        assertThat(breaker.maxFingerprints()).isEqualTo(BOUND);
        assertThat(breaker.rejectedAdmissions()).isEqualTo(attempts);
        assertThat(breaker.evictedClosed()).isZero();
        assertThat(auditTrail.size()).isLessThanOrEqualTo(auditTrail.capacity());
        assertThat(countRows(CircuitTrigger.CAPACITY_EXHAUSTED)).isEqualTo(attempts);
        assertThat(countRows(CircuitTrigger.QUARANTINE)).isEqualTo(quarantineRows);
        assertThat(breaker.state(A)).isEqualTo(CircuitState.OPEN);
        assertThat(breaker.state(B)).isEqualTo(CircuitState.OPEN);
    }

    // ---- DOD-03 / REQ-03 ----------------------------------------------------------------

    @Test
    @DisplayName("Read-only status polling does not change which machine capacity evicts")
    void shouldNotReorderEvictionVictimOnReadOnlyLookups() {
        assertThat(breaker.execute(A, () -> "a")).isEqualTo("a");
        assertThat(breaker.execute(B, () -> "b")).isEqualTo("b");
        // Insertion order is the access order, so A is the least-recently-used (eviction) victim.
        assertThat(breaker.fingerprintStates())
                .extracting(CircuitBreaker.FingerprintStateView::fingerprint)
                .containsExactly(A, B);

        for (String fingerprint : List.of(A, B)) {
            breaker.state(fingerprint);
            breaker.consecutiveFailures(fingerprint);
            breaker.consecutiveSuccesses(fingerprint);
            breaker.resetAt(fingerprint);
            breaker.probeInFlight(fingerprint);
            breaker.probeLeaseExpiresAt(fingerprint);
        }
        breaker.state();
        breaker.fingerprintStates();

        assertThat(breaker.fingerprintStates())
                .extracting(CircuitBreaker.FingerprintStateView::fingerprint)
                .containsExactly(A, B);

        assertThat(breaker.execute(C, () -> "c")).isEqualTo("c");

        // A stayed the LRU victim: the polling above never reordered the access-ordered map.
        assertThat(breaker.fingerprintStates())
                .extracting(CircuitBreaker.FingerprintStateView::fingerprint)
                .containsExactly(B, C);
        assertThat(breaker.evictedClosed()).isEqualTo(1);
        assertThat(breaker.rejectedAdmissions()).isZero();
    }

    // ---- DOD-04 / REQ-05 / REQ-01 --------------------------------------------------------

    @Test
    @DisplayName("Once a CLOSED machine exists it is the only eviction victim, quarantine state survives")
    void shouldEvictOnlyClosedMachineWhenCapacityIsRestored() {
        trip(A);
        trip(B);
        List<CircuitBreaker.FingerprintStateView> quarantined = breaker.fingerprintStates();

        assertThatThrownBy(() -> breaker.execute(C, () -> "refused"))
                .isInstanceOf(CircuitBreakerOpenException.class);
        assertThat(breaker.rejectedAdmissions()).isEqualTo(1);

        AuditEntry reset = breaker.reset(A, CircuitState.OPEN, FAILURE_THRESHOLD);
        assertThat(reset.trigger()).isEqualTo(CircuitTrigger.OPERATOR_RESET);
        assertThat(breaker.state(A)).isEqualTo(CircuitState.CLOSED);

        assertThat(breaker.execute(C, () -> "admitted")).isEqualTo("admitted");

        assertThat(breaker.fingerprintStates())
                .extracting(CircuitBreaker.FingerprintStateView::fingerprint)
                .containsExactly(B, C);
        CircuitBreaker.FingerprintStateView survivingQuarantine = view(B);
        assertThat(survivingQuarantine)
                .isEqualTo(quarantined.stream()
                        .filter(view -> view.fingerprint().equals(B))
                        .findFirst()
                        .orElseThrow());
        assertThat(breaker.evictedClosed()).isEqualTo(1);
        assertThat(breaker.rejectedAdmissions()).isEqualTo(1);
        assertThat(countRows(CircuitTrigger.OPERATOR_RESET, A)).isEqualTo(1);
    }

    // ---- helpers -------------------------------------------------------------------------

    private long countRows(CircuitTrigger trigger) {
        return auditTrail.recent(auditTrail.capacity()).stream()
                .filter(entry -> entry.trigger() == trigger)
                .count();
    }

    private long countRows(CircuitTrigger trigger, String fingerprint) {
        return auditTrail.recent(auditTrail.capacity()).stream()
                .filter(entry -> entry.trigger() == trigger)
                .filter(entry -> entry.fingerprint().equals(fingerprint))
                .count();
    }

    private CircuitBreaker.FingerprintStateView view(String fingerprint) {
        return breaker.fingerprintStates().stream()
                .filter(view -> view.fingerprint().equals(fingerprint))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("no state view for " + fingerprint));
    }

    private void trip(String fingerprint) {
        for (int i = 0; i < FAILURE_THRESHOLD; i++) {
            try {
                breaker.execute(fingerprint, () -> failing(fingerprint));
            } catch (IllegalStateException expected) {
                // expected: the delegate's own exception is rethrown
            }
        }
        assertThat(breaker.state(fingerprint)).isEqualTo(CircuitState.OPEN);
    }

    private String failing(String fingerprint) {
        throw new IllegalStateException("boom " + fingerprint);
    }
}
