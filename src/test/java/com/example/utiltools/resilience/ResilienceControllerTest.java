package com.example.utiltools.resilience;

import com.example.utiltools.common.GlobalExceptionHandler;
import com.example.utiltools.json.service.JsonService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.hamcrest.Matchers.nullValue;

@WebMvcTest(ResilienceController.class)
@Import({ResilienceConfig.class, GlobalExceptionHandler.class, JsonService.class})
class ResilienceControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private CircuitBreaker circuitBreaker;

    @BeforeEach
    void setUp() {
        tripBreaker();
    }

    @Test
    @DisplayName("GET /api/v1/utils/resilience returns the live state with the audit trail")
    void shouldReturnCircuitStateWithAuditTrail() throws Exception {
        mockMvc.perform(get("/api/v1/utils/resilience"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.name").value("json-query"))
                .andExpect(jsonPath("$.data.state").value("OPEN"))
                .andExpect(jsonPath("$.data.consecutiveFailures").isNumber())
                .andExpect(jsonPath("$.data.consecutiveSuccesses").value(0))
                .andExpect(jsonPath("$.data.resetAt").exists())
                .andExpect(jsonPath("$.data.auditCapacity").value(1024))
                .andExpect(jsonPath("$.data.audit").isArray())
                .andExpect(jsonPath("$.data.audit[0].trigger").exists())
                .andExpect(jsonPath("$.data.audit[0].breaker").value("json-query"));
    }

    @Test
    @DisplayName("POST /api/v1/utils/resilience/probe drives the failed transition back to OPEN")
    void shouldDriveProbeAndReturnNewState() throws Exception {
        String body = """
                {
                    "json": "{\\"a\\": 1}",
                    "jsonPath": "invalid$$path["
                }
                """;

        mockMvc.perform(post("/api/v1/utils/resilience/probe")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.state").value("OPEN"))
                .andExpect(jsonPath("$.data.probeSucceeded").value(false))
                .andExpect(jsonPath("$.data.error").exists())
                .andExpect(jsonPath("$.data.resetAt").exists());

        mockMvc.perform(get("/api/v1/utils/resilience"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.state").value("OPEN"))
                .andExpect(jsonPath("$.data.audit[0].trigger").value("PROBE_FAILED"));
    }

    @Test
    @DisplayName("GET /api/v1/utils/resilience exposes the probe claim and its lease deadline")
    void shouldExposeProbeLeaseStateAndDeadline() throws Exception {
        assertThat(circuitBreaker.probeInFlight()).isFalse();
        assertThat(circuitBreaker.probeLeaseExpiresAt()).isNull();

        mockMvc.perform(get("/api/v1/utils/resilience"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.state").value("OPEN"))
                .andExpect(jsonPath("$.data.probeInFlight").value(false))
                .andExpect(jsonPath("$.data.probeLeaseExpiresAt").value(nullValue()));
    }

    private void tripBreaker() {
        for (int i = 0; i < 10 && circuitBreaker.state() != CircuitState.OPEN; i++) {
            try {
                circuitBreaker.execute(() -> {
                    throw new IllegalStateException("forced failure");
                });
            } catch (RuntimeException expected) {
                // expected: the delegate's own exception is rethrown (or the breaker fast-fails)
            }
        }
    }

    /**
     * Capacity pressure is exercised on the shared bean: every tracked machine is quarantined, so a
     * new fingerprint is refused rather than evicting one. The operator reset of the default
     * fingerprint stays a single {@code OPERATOR_RESET} row while that pressure is live.
     */
    @Test
    @DisplayName("GET /api/v1/utils/resilience exposes capacity pressure and reset stays a single row")
    void shouldExposeCapacityPressureAndKeepOperatorResetSingle() throws Exception {
        int bound = circuitBreaker.maxFingerprints();

        // The context (and therefore the machine map) is shared with the other tests of this class,
        // so keep admitting fingerprints until the bound is reached *and* every machine is
        // quarantined: while a CLOSED leftover remains, admission evicts it instead of growing.
        for (int i = 0; i < bound * 2; i++) {
            if (circuitBreaker.fingerprintStates().size() == bound
                    && circuitBreaker.fingerprintStates().stream()
                            .allMatch(CircuitBreaker.FingerprintStateView::quarantined)) {
                break;
            }
            tripFingerprint("cap-" + i);
        }
        assertThat(circuitBreaker.fingerprintStates())
                .hasSize(bound)
                .allMatch(CircuitBreaker.FingerprintStateView::quarantined);

        long rejectedBefore = circuitBreaker.rejectedAdmissions();
        long evictedBefore = circuitBreaker.evictedClosed();
        assertThatThrownBy(() -> circuitBreaker.execute("cap-overflow", () -> "reached"))
                .isInstanceOf(CircuitBreakerOpenException.class);
        long rejectedAfter = rejectedBefore + 1;
        assertThat(circuitBreaker.rejectedAdmissions()).isEqualTo(rejectedAfter);
        assertThat(circuitBreaker.evictedClosed()).isEqualTo(evictedBefore);

        mockMvc.perform(get("/api/v1/utils/resilience"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.maxFingerprints").value(bound))
                .andExpect(jsonPath("$.data.evictedClosed").value(evictedBefore))
                .andExpect(jsonPath("$.data.rejectedAdmissions").value(rejectedAfter))
                .andExpect(jsonPath("$.data.fingerprints.length()").value(bound));

        tripBreaker(); // order-independent: the default machine is OPEN for the operator reset
        int openFailures = circuitBreaker.consecutiveFailures();
        assertThat(openFailures).isPositive();
        long defaultResetsBefore = defaultOperatorResets();
        String body = """
                {
                    "expectedState": "OPEN",
                    "expectedConsecutiveFailures": %d
                }
                """.formatted(openFailures);

        mockMvc.perform(post("/api/v1/utils/resilience/reset")
                        .header("X-Client-Fingerprint", Fingerprints.DEFAULT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.fingerprint").value(Fingerprints.DEFAULT))
                .andExpect(jsonPath("$.data.transition.trigger").value("OPERATOR_RESET"));

        // The audit ring is shared with the other tests of this context, so count the operator
        // resets of the fingerprint this request named: the POST must book exactly one row.
        assertThat(defaultOperatorResets()).isEqualTo(defaultResetsBefore + 1);
        assertThat(circuitBreaker.rejectedAdmissions()).isEqualTo(rejectedAfter);

        // Leave the shared machine map evictable again: the quarantine proved above is done with,
        // so reset the fingerprints this test opened back to CLOSED.
        for (CircuitBreaker.FingerprintStateView view : circuitBreaker.fingerprintStates()) {
            if (view.fingerprint().startsWith("cap-") && view.state() == CircuitState.OPEN
                    && !view.probeInFlight()) {
                circuitBreaker.reset(view.fingerprint(), CircuitState.OPEN,
                        view.consecutiveFailures());
            }
        }
    }

    /** Counts the {@code OPERATOR_RESET} rows booked for the default fingerprint. */
    private long defaultOperatorResets() {
        return circuitBreaker.auditTrail()
                .recent(circuitBreaker.auditTrail().capacity()).stream()
                .filter(entry -> entry.trigger() == CircuitTrigger.OPERATOR_RESET)
                .filter(entry -> Fingerprints.DEFAULT.equals(entry.fingerprint()))
                .count();
    }

    private void tripFingerprint(String fingerprint) {
        for (int i = 0; i < 10 && circuitBreaker.state(fingerprint) != CircuitState.OPEN; i++) {
            try {
                circuitBreaker.execute(fingerprint, () -> {
                    throw new IllegalStateException("forced failure");
                });
            } catch (RuntimeException expected) {
                // expected: the delegate's own exception is rethrown (or the breaker fast-fails)
            }
        }
    }
}
