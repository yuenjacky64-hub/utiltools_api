package com.example.utiltools.resilience;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * Key-provenance and eviction invariants of the per-fingerprint {@link CircuitBreaker} (REQ-01 /
 * REQ-02): every row the breaker writes is filed under {@link Fingerprints#normalize(String)} output,
 * and capacity pressure is a read-only refusal that never evicts a quarantined machine.
 */
class FingerprintQuarantineInvariantTest {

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

    // ---- DOD-07 / REQ-02 ----------------------------------------------------------------

    @Test
    @DisplayName("A capacity refusal files its single CAPACITY_EXHAUSTED row under the normalised key")
    void capacityRefusalNamesTheNormalizedKey() {
        trip(A);
        trip(B);
        int rowsBefore = auditTrail.size();
        long exhaustedBefore = countRows(CircuitTrigger.CAPACITY_EXHAUSTED);

        for (String raw : List.of(" C ", "D\nE", "x".repeat(65))) {
            String normalized = Fingerprints.normalize(raw);
            int rowsBeforeAttempt = auditTrail.size();
            long exhaustedBeforeAttempt = countRows(CircuitTrigger.CAPACITY_EXHAUSTED);

            assertThatThrownBy(() -> breaker.execute(raw, () -> "reached"))
                    .isInstanceOf(CircuitBreakerOpenException.class);

            assertThat(auditTrail.size()).isEqualTo(rowsBeforeAttempt + 1);
            assertThat(countRows(CircuitTrigger.CAPACITY_EXHAUSTED))
                    .isEqualTo(exhaustedBeforeAttempt + 1);

            AuditEntry row = newestRow();
            assertThat(row.trigger()).isEqualTo(CircuitTrigger.CAPACITY_EXHAUSTED);
            assertThat(row.from()).isEqualTo(CircuitState.CLOSED);
            assertThat(row.to()).isEqualTo(CircuitState.CLOSED);
            assertThat(row.reason())
                    .isEqualTo("fingerprint capacity exhausted: maxFingerprints=" + BOUND);
            // The row names the normalised key, never the raw header value.
            assertThat(row.fingerprint()).isEqualTo(normalized);
            assertThat(Fingerprints.normalize(row.fingerprint())).isEqualTo(row.fingerprint());
            assertThat(row.fingerprint()).isNotEqualTo(raw);
        }

        // Three refusals: three rows, three rejected admissions, no eviction and no new machine.
        assertThat(auditTrail.size()).isEqualTo(rowsBefore + 3);
        assertThat(countRows(CircuitTrigger.CAPACITY_EXHAUSTED)).isEqualTo(exhaustedBefore + 3);
        assertThat(breaker.rejectedAdmissions()).isEqualTo(3);
        assertThat(breaker.evictedClosed()).isZero();
        assertThat(breaker.fingerprintStates()).hasSize(BOUND);
        assertThat(breaker.fingerprintStates())
                .extracting(CircuitBreaker.FingerprintStateView::fingerprint)
                .containsExactly(A, B);
        assertThat(auditTrail.recent(auditTrail.capacity()))
                .allSatisfy(entry -> assertThat(Fingerprints.normalize(entry.fingerprint()))
                        .isEqualTo(entry.fingerprint()));
    }

    // ---- DOD-08 / REQ-02 ----------------------------------------------------------------

    @Test
    @DisplayName("A tripping fingerprint writes one QUARANTINE row under the normalised key, default writes none")
    void quarantineRowsNameTheNormalizedKey() {
        String raw = "  A";
        trip(raw);

        assertThat(breaker.state(raw)).isEqualTo(CircuitState.OPEN);
        assertThat(breaker.consecutiveFailures(raw))
                .isEqualTo(FAILURE_THRESHOLD);
        assertThat(countRows(CircuitTrigger.QUARANTINE)).isEqualTo(1);
        assertThat(countRows(CircuitTrigger.QUARANTINE, A)).isEqualTo(1);
        assertThat(countRows(CircuitTrigger.QUARANTINE, raw)).isZero();

        AuditEntry quarantineRow = auditTrail.recent(auditTrail.capacity()).stream()
                .filter(entry -> entry.trigger() == CircuitTrigger.QUARANTINE)
                .findFirst()
                .orElseThrow();
        assertThat(quarantineRow.fingerprint()).isEqualTo(Fingerprints.normalize(raw));
        assertThat(Fingerprints.normalize(quarantineRow.fingerprint()))
                .isEqualTo(quarantineRow.fingerprint());

        // The legacy single-machine key is not a split-off fingerprint, so it writes no isolation row.
        trip(Fingerprints.DEFAULT);

        assertThat(breaker.state(Fingerprints.DEFAULT)).isEqualTo(CircuitState.OPEN);
        assertThat(countRows(CircuitTrigger.QUARANTINE)).isEqualTo(1);
        assertThat(countRows(CircuitTrigger.QUARANTINE, Fingerprints.DEFAULT)).isZero();

        // Every row the breaker wrote carries a key that normalisation would not change.
        assertThat(auditTrail.recent(auditTrail.capacity()))
                .isNotEmpty()
                .allSatisfy(entry -> assertThat(Fingerprints.normalize(entry.fingerprint()))
                        .isEqualTo(entry.fingerprint()));
    }

    // ---- DOD-09 / REQ-01 ----------------------------------------------------------------

    @Test
    @DisplayName("Capacity evicts only the LRU CLOSED machine and refuses once every machine is quarantined")
    void capacityNeverEvictsAQuarantinedMachine() {
        // A is quarantined first, so it is the least-recently-used machine when C arrives; B is the
        // most recently used and CLOSED, which makes it the only admissible eviction victim.
        trip(A);
        assertThat(breaker.execute(B, () -> "b")).isEqualTo("b");

        CircuitBreaker.FingerprintStateView quarantinedA = view(A);
        CircuitBreaker.FingerprintStateView liveB = view(B);
        assertThat(quarantinedA.state()).isEqualTo(CircuitState.OPEN);
        assertThat(liveB.state()).isEqualTo(CircuitState.CLOSED);
        assertThat(breaker.fingerprintStates())
                .extracting(CircuitBreaker.FingerprintStateView::fingerprint)
                .containsExactly(A, B);

        assertThat(breaker.execute(C, () -> "c")).isEqualTo("c");

        assertThat(breaker.fingerprintStates())
                .extracting(CircuitBreaker.FingerprintStateView::fingerprint)
                .containsExactly(A, C);
        assertThat(view(A)).isEqualTo(quarantinedA);
        assertThat(breaker.evictedClosed()).isEqualTo(1);
        assertThat(breaker.rejectedAdmissions()).isZero();

        // Now every tracked machine is quarantined: the next new fingerprint is refused, read-only.
        trip(C);
        List<CircuitBreaker.FingerprintStateView> quarantined = breaker.fingerprintStates();
        assertThat(quarantined)
                .extracting(CircuitBreaker.FingerprintStateView::state)
                .containsExactly(CircuitState.OPEN, CircuitState.OPEN);
        int rowsBefore = auditTrail.size();

        Throwable refusal = catchThrowable(() -> breaker.execute("D", () -> "reached"));
        assertThat(refusal).isInstanceOf(CircuitBreakerOpenException.class);
        assertThat(((CircuitBreakerOpenException) refusal).reason())
                .isEqualTo("fingerprint capacity exhausted: maxFingerprints=" + BOUND);

        assertThat(breaker.fingerprintStates()).isEqualTo(quarantined);
        assertThat(breaker.fingerprintStates()).hasSize(BOUND);
        assertThat(breaker.rejectedAdmissions()).isEqualTo(1);
        assertThat(breaker.evictedClosed()).isEqualTo(1);
        assertThat(auditTrail.size()).isEqualTo(rowsBefore + 1);
        assertThat(newestRow().trigger()).isEqualTo(CircuitTrigger.CAPACITY_EXHAUSTED);
        assertThat(newestRow().fingerprint()).isEqualTo("D");
    }

    // ---- helpers ------------------------------------------------------------------------

    /** {@link AuditTrail#recent(int)} is newest-first, so the head is the most recent row. */
    private AuditEntry newestRow() {
        List<AuditEntry> rows = auditTrail.recent(1);
        assertThat(rows).isNotEmpty();
        return rows.get(0);
    }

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
        String key = Fingerprints.normalize(fingerprint);
        return breaker.fingerprintStates().stream()
                .filter(state -> state.fingerprint().equals(key))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("no state view for " + key));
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
