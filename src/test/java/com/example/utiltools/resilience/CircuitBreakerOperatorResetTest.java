package com.example.utiltools.resilience;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Breaker-level contract of the operator reset (REQ-02, REQ-04, REQ-05, REQ-07): the returned row
 * is the row that was written, the probe generation moves so earlier probe outcomes are orphaned,
 * and a malformed key is refused instead of being laundered into {@code default}.
 */
class CircuitBreakerOperatorResetTest {

    private static final Instant START = Instant.parse("2026-01-01T00:00:00Z");
    private static final Duration COOLDOWN = Duration.ofSeconds(30);
    private static final String A = "fp-a";
    private static final String B = "fp-b";

    private TestClock clock;
    private AuditTrail auditTrail;
    private CircuitBreaker breaker;

    @BeforeEach
    void setUp() {
        clock = new TestClock(START);
        auditTrail = new AuditTrail(64, clock);
        breaker = new CircuitBreaker("json-query",
                new CircuitBreakerConfig(3, 2, COOLDOWN, Duration.ofSeconds(10)), auditTrail, clock);
    }

    private void trip(String fingerprint) {
        for (int i = 0; i < 10 && breaker.state(fingerprint) != CircuitState.OPEN; i++) {
            try {
                breaker.execute(fingerprint, () -> {
                    throw new IllegalStateException("forced failure");
                });
            } catch (RuntimeException expected) {
                // expected: the delegate's exception, or a fast-fail once the machine is OPEN
            }
        }
        assertThat(breaker.state(fingerprint)).isEqualTo(CircuitState.OPEN);
    }

    @Test
    @DisplayName("reset returns the row it wrote and refuses null/blank/malformed keys without touching default")
    void shouldReturnTheWrittenRowAndRejectAMalformedKey() {
        trip(A);

        AuditEntry transition = breaker.reset(A, CircuitState.OPEN, 3);

        List<AuditEntry> trail = auditTrail.recent(1);
        assertThat(trail).hasSize(1);
        assertThat(transition).isEqualTo(trail.get(0));
        assertThat(transition.fingerprint()).isEqualTo(A);
        assertThat(transition.from()).isEqualTo(CircuitState.OPEN);
        assertThat(transition.to()).isEqualTo(CircuitState.CLOSED);
        assertThat(transition.trigger()).isEqualTo(CircuitTrigger.OPERATOR_RESET);
        assertThat(breaker.state(A)).isEqualTo(CircuitState.CLOSED);
        assertThat(breaker.consecutiveFailures(A)).isZero();
        assertThat(breaker.consecutiveSuccesses(A)).isZero();
        assertThat(breaker.resetAt(A)).isNull();
        assertThat(breaker.probeInFlight(A)).isFalse();
        assertThat(breaker.probeLeaseExpiresAt(A)).isNull();

        // The reset bumped the probe generation, so an earlier probe outcome is orphaned: the next
        // HALF_OPEN claim is generation 2, not generation 1.
        trip(A);
        clock.advance(COOLDOWN.plusSeconds(1));
        assertThat(breaker.admit(A).generation()).isEqualTo(2L);

        List<CircuitBreaker.FingerprintStateView> before = breaker.fingerprintStates();
        int auditSizeBefore = auditTrail.size();
        long sequenceBefore = auditTrail.recent(1).get(0).seq();

        for (String malformed : new String[]{null, "", "   ", "bad key", "fp-a;drop", "x".repeat(65)}) {
            assertThatThrownBy(() -> breaker.reset(malformed, CircuitState.OPEN, 3))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(Fingerprints.HEADER);
        }

        assertThat(breaker.fingerprintStates()).isEqualTo(before);
        assertThat(auditTrail.size()).isEqualTo(auditSizeBefore);
        assertThat(auditTrail.recent(1).get(0).seq()).isEqualTo(sequenceBefore);
        // The default machine was neither reset nor created by those refusals.
        assertThat(breaker.state()).isEqualTo(CircuitState.CLOSED);
        assertThat(breaker.fingerprintStates()).noneMatch(view -> Fingerprints.DEFAULT.equals(view.fingerprint()));
    }

    @Test
    @DisplayName("a refusal is a pure read: state, counters, deadlines and audit rows are unchanged")
    void shouldLeaveEverythingUntouchedWhenItRefuses() {
        trip(A);
        trip(B);
        clock.advance(Duration.ofSeconds(5));
        List<CircuitBreaker.FingerprintStateView> before = breaker.fingerprintStates();
        int auditSizeBefore = auditTrail.size();
        long sequenceBefore = auditTrail.recent(1).get(0).seq();

        assertThatThrownBy(() -> breaker.reset(A, CircuitState.OPEN, 4))
                .isInstanceOf(FingerprintResetConflictException.class)
                .extracting(e -> ((FingerprintResetConflictException) e).reason())
                .isEqualTo(FingerprintResetConflictException.Reason.COUNT_MISMATCH);
        assertThatThrownBy(() -> breaker.reset(B, CircuitState.CLOSED, 3))
                .isInstanceOf(FingerprintResetConflictException.class)
                .extracting(e -> ((FingerprintResetConflictException) e).reason())
                .isEqualTo(FingerprintResetConflictException.Reason.STATE_MISMATCH);
        assertThatThrownBy(() -> breaker.reset("never-seen", CircuitState.OPEN, 3))
                .isInstanceOf(FingerprintResetConflictException.class)
                .extracting(e -> ((FingerprintResetConflictException) e).reason())
                .isEqualTo(FingerprintResetConflictException.Reason.UNKNOWN_PASS);

        assertThat(breaker.fingerprintStates()).isEqualTo(before);
        assertThat(auditTrail.size()).isEqualTo(auditSizeBefore);
        assertThat(auditTrail.recent(1).get(0).seq()).isEqualTo(sequenceBefore);
    }

    @Test
    @DisplayName("a live HALF_OPEN probe lease refuses the reset and keeps the lease")
    void shouldRefuseWhileAProbeLeaseIsLive() {
        trip(A);
        clock.advance(COOLDOWN.plusSeconds(1));
        CircuitBreaker.Admission admission = breaker.admit(A);
        assertThat(admission.generation()).isPositive();
        Instant lease = breaker.probeLeaseExpiresAt(A);
        assertThat(lease).isNotNull();

        assertThatThrownBy(() -> breaker.reset(A, CircuitState.OPEN, 3))
                .isInstanceOf(FingerprintResetConflictException.class)
                .extracting(e -> ((FingerprintResetConflictException) e).reason())
                .isEqualTo(FingerprintResetConflictException.Reason.LIVE_PROBE);

        assertThat(breaker.state(A)).isEqualTo(CircuitState.HALF_OPEN);
        assertThat(breaker.consecutiveFailures(A)).isEqualTo(3);
        assertThat(breaker.probeLeaseExpiresAt(A)).isEqualTo(lease);
    }

    private static final class TestClock extends Clock {

        private Instant now;

        private TestClock(Instant start) {
            this.now = start;
        }

        private void advance(Duration duration) {
            now = now.plus(duration);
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
