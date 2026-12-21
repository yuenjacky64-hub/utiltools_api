package com.example.utiltools.resilience;

import com.example.utiltools.common.GlobalExceptionHandler;
import com.example.utiltools.json.service.JsonService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * {@code POST /api/v1/utils/resilience/reset}: one operator-named, quarantined fingerprint is
 * closed only when the caller proves it observed {@code OPEN} with the exact failure count; every
 * other request is refused before any state, counter, deadline, probe generation or audit row
 * changes (REQ-01..REQ-08).
 *
 * <p>The {@code @WebMvcTest} context — and therefore the breaker bean and its machine map — is
 * cached and shared with the sibling resilience test classes, so every method here quarantines its
 * own dedicated fingerprint instead of borrowing a name another test may already have tripped.</p>
 */
@WebMvcTest(ResilienceController.class)
@Import({ResilienceConfig.class, GlobalExceptionHandler.class, JsonService.class})
class FingerprintResetControllerTest {

    private static final String RESET = "/api/v1/utils/resilience/reset";
    private static final String STATE = "/api/v1/utils/resilience";

    private static final String CLOSE_TARGET = "op-reset-close";
    private static final String GUARDED_TARGET = "op-reset-guarded";
    private static final String MISMATCH_TARGET = "op-reset-mismatch";
    private static final String CLOSED_TARGET = "op-reset-closed";
    private static final String UNSEEN_TARGET = "op-reset-never-seen";
    private static final String PROBE_TARGET = "op-reset-probe";
    private static final String VALIDATION_TARGET = "op-reset-validation";
    private static final String CONCURRENT_TARGET = "op-reset-concurrent";
    private static final String ISOLATED_A = "op-reset-iso-a";
    private static final String ISOLATED_B = "op-reset-iso-b";
    private static final String PURITY_TARGET = "op-reset-purity";
    private static final String TOKEN_TARGET = "op-reset-token";

    private static final String OPEN_AT_FIVE =
            "{\"expectedState\": \"OPEN\", \"expectedConsecutiveFailures\": 5}";

    private static String body(int expectedFailures) {
        return "{\"expectedState\": \"OPEN\", \"expectedConsecutiveFailures\": " + expectedFailures + "}";
    }

    private static String filter(String fingerprint) {
        return "$.data.fingerprints[?(@.fingerprint=='" + fingerprint + "')]";
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private CircuitBreaker circuitBreaker;

    /**
     * Trips one fingerprint to {@code OPEN} through the public guarded-call surface. A fingerprint
     * this class never touched before starts {@code CLOSED}, so it opens on the fifth failure.
     */
    private void trip(String fingerprint) {
        for (int i = 0; i < 10 && circuitBreaker.state(fingerprint) != CircuitState.OPEN; i++) {
            try {
                circuitBreaker.execute(fingerprint, () -> {
                    throw new IllegalStateException("forced failure");
                });
            } catch (RuntimeException expected) {
                // expected: the delegate's own exception is rethrown (or the breaker fast-fails)
            }
        }
        assertThat(circuitBreaker.state(fingerprint)).isEqualTo(CircuitState.OPEN);
    }

    /** Raw body of {@code GET /api/v1/utils/resilience}: the purity probe. */
    private String stateBody() throws Exception {
        return mockMvc.perform(get(STATE).param("limit", "1024"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
    }

    /** Parsed {@code data} block of {@code GET /api/v1/utils/resilience}: the purity snapshot. */
    private String snapshot() throws Exception {
        return String.valueOf((Object) com.jayway.jsonpath.JsonPath.read(stateBody(), "$.data"));
    }

    /** The single {@code data.fingerprints} entry for {@code fingerprint}, as reported by {@code GET}. */
    private Object fingerprintEntry(String body, String fingerprint) {
        return com.jayway.jsonpath.JsonPath.read(body,
                "$.data.fingerprints[?(@.fingerprint=='" + fingerprint + "')]");
    }

    @Test
    @DisplayName("POST reset closes the OPEN fingerprint and returns the OPERATOR_RESET row it wrote")
    void shouldCloseAQuarantinedFingerprintAndReturnTheTransition() throws Exception {
        trip(CLOSE_TARGET);

        mockMvc.perform(post(RESET)
                        .header(Fingerprints.HEADER, CLOSE_TARGET)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(OPEN_AT_FIVE))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.fingerprint").value(CLOSE_TARGET))
                .andExpect(jsonPath("$.data.state").value("CLOSED"))
                .andExpect(jsonPath("$.data.consecutiveFailures").value(0))
                .andExpect(jsonPath("$.data.consecutiveSuccesses").value(0))
                .andExpect(jsonPath("$.data.resetAt").value(nullValue()))
                .andExpect(jsonPath("$.data.probeInFlight").value(false))
                .andExpect(jsonPath("$.data.probeLeaseExpiresAt").value(nullValue()))
                .andExpect(jsonPath("$.data.transition.fingerprint").value(CLOSE_TARGET))
                .andExpect(jsonPath("$.data.transition.trigger").value("OPERATOR_RESET"))
                .andExpect(jsonPath("$.data.transition.from").value("OPEN"))
                .andExpect(jsonPath("$.data.transition.to").value("CLOSED"))
                .andExpect(jsonPath("$.data.transition.breaker").value("json-query"))
                .andExpect(jsonPath("$.data.transition.seq").isNumber());
    }

    @Test
    @DisplayName("After a successful reset the fingerprint is CLOSED, not quarantined and guarded calls run the delegate")
    void shouldReopenTheFingerprintForGuardedCallsAfterReset() throws Exception {
        trip(GUARDED_TARGET);
        mockMvc.perform(get(STATE)).andExpect(jsonPath(filter(GUARDED_TARGET) + ".quarantined").value(contains(true)));

        mockMvc.perform(post(RESET)
                        .header(Fingerprints.HEADER, GUARDED_TARGET)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(OPEN_AT_FIVE))
                .andExpect(status().isOk());

        mockMvc.perform(get(STATE))
                .andExpect(status().isOk())
                .andExpect(jsonPath(filter(GUARDED_TARGET) + ".state").value(contains("CLOSED")))
                .andExpect(jsonPath(filter(GUARDED_TARGET) + ".quarantined").value(contains(false)))
                .andExpect(jsonPath(filter(GUARDED_TARGET) + ".consecutiveFailures").value(contains(0)))
                .andExpect(jsonPath(filter(GUARDED_TARGET) + ".resetAt").value(contains(nullValue())))
                .andExpect(jsonPath(filter(GUARDED_TARGET) + ".probeInFlight").value(contains(false)))
                .andExpect(jsonPath("$.data.audit[0].trigger").value("OPERATOR_RESET"))
                .andExpect(jsonPath("$.data.audit[0].fingerprint").value(GUARDED_TARGET));

        AtomicBoolean delegateRan = new AtomicBoolean(false);
        assertThat(circuitBreaker.execute(GUARDED_TARGET, () -> {
            delegateRan.set(true);
            return "ok";
        })).isEqualTo("ok");
        assertThat(delegateRan).isTrue();
    }

    @Test
    @DisplayName("A stale failure count is a 409 COUNT_MISMATCH that changes nothing")
    void shouldRefuseAFailureCountMismatchWithoutTouchingState() throws Exception {
        trip(MISMATCH_TARGET);
        String before = snapshot();

        mockMvc.perform(post(RESET)
                        .header(Fingerprints.HEADER, MISMATCH_TARGET)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(4)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("PASS_RESET_CONFLICT"))
                .andExpect(jsonPath("$.details.reason").value("COUNT_MISMATCH"))
                .andExpect(jsonPath("$.details.pass").value(MISMATCH_TARGET))
                .andExpect(jsonPath("$.details.actualState").value("OPEN"))
                .andExpect(jsonPath("$.details.actualConsecutiveFailures").value(5))
                .andExpect(jsonPath("$.details.expectedConsecutiveFailures").value(4));

        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    @DisplayName("CLOSED, unknown and malformed targets are refused purely")
    void shouldRefuseNotOpenUnknownAndMalformedTargetsPurely() throws Exception {
        trip(PURITY_TARGET);
        // Creates the CLOSED machine without tripping it: state reads as CLOSED, never registered.
        circuitBreaker.execute(CLOSED_TARGET, () -> "ok");
        String before = snapshot();

        mockMvc.perform(post(RESET)
                        .header(Fingerprints.HEADER, CLOSED_TARGET)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(OPEN_AT_FIVE))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("PASS_RESET_CONFLICT"))
                .andExpect(jsonPath("$.details.reason").value("STATE_MISMATCH"))
                .andExpect(jsonPath("$.details.actualState").value("CLOSED"))
                .andExpect(jsonPath("$.details.pass").value(CLOSED_TARGET));

        mockMvc.perform(post(RESET)
                        .header(Fingerprints.HEADER, UNSEEN_TARGET)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(OPEN_AT_FIVE))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("PASS_RESET_CONFLICT"))
                .andExpect(jsonPath("$.details.reason").value("UNKNOWN_PASS"))
                .andExpect(jsonPath("$.details.pass").value(UNSEEN_TARGET))
                .andExpect(jsonPath("$.details.actualState").value(nullValue()));

        for (String malformed : new String[]{"   ", "bad key", "fp-a!", "x".repeat(65), ""}) {
            mockMvc.perform(post(RESET)
                            .header(Fingerprints.HEADER, malformed)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(OPEN_AT_FIVE))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.success").value(false))
                    .andExpect(jsonPath("$.error").value("BAD_REQUEST"));
        }

        mockMvc.perform(post(RESET)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(OPEN_AT_FIVE))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"));

        // No refusal created, evicted or reordered a machine, and no audit row was written.
        assertThat(snapshot()).isEqualTo(before);
        mockMvc.perform(get(STATE))
                .andExpect(jsonPath(filter(UNSEEN_TARGET), org.hamcrest.Matchers.hasSize(0)));
    }

    @Test
    @DisplayName("An unknown, case-mismatched, padded, blank or missing expectedState is a 400 VALIDATION_ERROR")
    void shouldRejectUnknownAndMalformedExpectedStateTokens() throws Exception {
        trip(TOKEN_TARGET);
        String before = snapshot();

        for (String token : new String[]{"MELTED", "open", "Open", "OPEN ", " OPEN", " OPEN ", "", "   "}) {
            mockMvc.perform(post(RESET)
                            .header(Fingerprints.HEADER, TOKEN_TARGET)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"expectedState\": \"" + token + "\", \"expectedConsecutiveFailures\": 5}"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.success").value(false))
                    .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                    .andExpect(jsonPath("$.details", hasItem(containsString("expectedState must be OPEN"))));
        }

        for (String missing : new String[]{
                "{\"expectedConsecutiveFailures\": 5}",
                "{\"expectedState\": null, \"expectedConsecutiveFailures\": 5}"}) {
            mockMvc.perform(post(RESET)
                            .header(Fingerprints.HEADER, TOKEN_TARGET)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(missing))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.success").value(false))
                    .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                    .andExpect(jsonPath("$.details", hasItem(containsString("expectedState must be OPEN"))));
        }

        // Every refusal happened before the machine was touched: still OPEN at five failures, no reset.
        assertThat(snapshot()).isEqualTo(before);
        mockMvc.perform(get(STATE))
                .andExpect(jsonPath(filter(TOKEN_TARGET) + ".state").value(contains("OPEN")))
                .andExpect(jsonPath(filter(TOKEN_TARGET) + ".consecutiveFailures").value(contains(5)))
                .andExpect(jsonPath(filter(TOKEN_TARGET) + ".quarantined").value(contains(true)));
    }

    @Test
    @DisplayName("A live HALF_OPEN probe lease refuses the reset without changing the machine")
    void shouldRefuseALiveProbeLease() throws Exception {
        trip(PROBE_TARGET);
        List<String> refusalSnapshots = new ArrayList<>();

        // The probe admits the machine into HALF_OPEN and holds a live lease for the delegate's
        // duration, so the reset issued from inside the delegate meets an in-flight probe.
        circuitBreaker.probe(PROBE_TARGET, () -> {
            try {
                String before = snapshot();
                mockMvc.perform(post(RESET)
                                .header(Fingerprints.HEADER, PROBE_TARGET)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(OPEN_AT_FIVE))
                        .andExpect(status().isConflict())
                        .andExpect(jsonPath("$.error").value("PASS_RESET_CONFLICT"))
                        .andExpect(jsonPath("$.details.reason").value("LIVE_PROBE"))
                        .andExpect(jsonPath("$.details.pass").value(PROBE_TARGET))
                        .andExpect(jsonPath("$.details.actualState").value("HALF_OPEN"));
                refusalSnapshots.add(before);
                refusalSnapshots.add(snapshot());
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
            return "probe";
        });

        assertThat(refusalSnapshots).hasSize(2);
        assertThat(refusalSnapshots.get(1)).isEqualTo(refusalSnapshots.get(0));
        // The refused reset left the machine in HALF_OPEN; one success is below the two-success
        // threshold, so the probe's own outcome did not close it either.
        assertThat(circuitBreaker.state(PROBE_TARGET)).isEqualTo(CircuitState.HALF_OPEN);
        assertThat(circuitBreaker.consecutiveFailures(PROBE_TARGET)).isEqualTo(0);
    }

    @Test
    @DisplayName("A non-OPEN expectation, a missing count and a zero count are 400 VALIDATION_ERROR")
    void shouldRejectANonOpenExpectationAndAMissingOrZeroFailureCount() throws Exception {
        String before = snapshot();

        mockMvc.perform(post(RESET)
                        .header(Fingerprints.HEADER, VALIDATION_TARGET)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedState\": \"HALF_OPEN\", \"expectedConsecutiveFailures\": 5}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));

        mockMvc.perform(post(RESET)
                        .header(Fingerprints.HEADER, VALIDATION_TARGET)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedState\": \"OPEN\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));

        mockMvc.perform(post(RESET)
                        .header(Fingerprints.HEADER, VALIDATION_TARGET)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(0)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));

        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    @DisplayName("Exactly one of two concurrent resets wins and exactly one OPERATOR_RESET row is written")
    void shouldLetExactlyOneOfTwoConcurrentResetPostsWin() throws Exception {
        trip(CONCURRENT_TARGET);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            Callable<Integer> reset = () -> {
                start.await(5, TimeUnit.SECONDS);
                return mockMvc.perform(post(RESET)
                                .header(Fingerprints.HEADER, CONCURRENT_TARGET)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(OPEN_AT_FIVE))
                        .andReturn().getResponse().getStatus();
            };
            Future<Integer> first = workers.submit(reset);
            Future<Integer> second = workers.submit(reset);
            start.countDown();
            assertThat(List.of(first.get(20, TimeUnit.SECONDS), second.get(20, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(200, 409);
        } finally {
            workers.shutdownNow();
        }

        MvcResult trail = mockMvc.perform(get(STATE).param("limit", "1024"))
                .andExpect(status().isOk())
                .andReturn();
        List<String> triggers = com.jayway.jsonpath.JsonPath.read(
                trail.getResponse().getContentAsString(), "$.data.audit[*].trigger");
        List<String> fingerprints = com.jayway.jsonpath.JsonPath.read(
                trail.getResponse().getContentAsString(), "$.data.audit[*].fingerprint");
        int operatorResetRows = 0;
        for (int i = 0; i < triggers.size(); i++) {
            if ("OPERATOR_RESET".equals(triggers.get(i)) && CONCURRENT_TARGET.equals(fingerprints.get(i))) {
                operatorResetRows++;
            }
        }
        assertThat(operatorResetRows).isEqualTo(1);
        mockMvc.perform(get(STATE))
                .andExpect(jsonPath(filter(CONCURRENT_TARGET) + ".state").value(contains("CLOSED")));
    }

    @Test
    @DisplayName("Resetting one fingerprint leaves the others alone and resets default only when named")
    void shouldKeepOtherFingerprintsAndDefaultUntouched() throws Exception {
        trip(ISOLATED_A);
        trip(ISOLATED_B);
        String before = stateBody();

        mockMvc.perform(post(RESET)
                        .header(Fingerprints.HEADER, ISOLATED_A)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(OPEN_AT_FIVE))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.transition.fingerprint").value(ISOLATED_A));

        String after = stateBody();
        // The other quarantined key and the default machine keep their own state, counters,
        // deadlines and audit rows; this reset wrote no row naming them.
        assertThat(fingerprintEntry(after, ISOLATED_B)).isEqualTo(fingerprintEntry(before, ISOLATED_B));
        assertThat(fingerprintEntry(after, Fingerprints.DEFAULT))
                .isEqualTo(fingerprintEntry(before, Fingerprints.DEFAULT));
        mockMvc.perform(get(STATE))
                .andExpect(jsonPath(filter(ISOLATED_A) + ".state").value(contains("CLOSED")))
                .andExpect(jsonPath(filter(ISOLATED_B) + ".state").value(contains("OPEN")))
                .andExpect(jsonPath(filter(ISOLATED_B) + ".consecutiveFailures").value(contains(5)))
                .andExpect(jsonPath(filter(ISOLATED_B) + ".quarantined").value(contains(true)));

        // Naming default explicitly is the only way it is ever touched. Its live failure count is
        // read back so the expectation matches whatever the shared context left behind.
        trip(Fingerprints.DEFAULT);
        int defaultFailures = circuitBreaker.consecutiveFailures(Fingerprints.DEFAULT);
        mockMvc.perform(post(RESET)
                        .header(Fingerprints.HEADER, Fingerprints.DEFAULT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(defaultFailures)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.fingerprint").value(Fingerprints.DEFAULT))
                .andExpect(jsonPath("$.data.state").value("CLOSED"))
                .andExpect(jsonPath("$.data.consecutiveFailures").value(0))
                .andExpect(jsonPath("$.data.transition.fingerprint").value(Fingerprints.DEFAULT))
                .andExpect(jsonPath("$.data.transition.trigger").value("OPERATOR_RESET"))
                .andExpect(jsonPath("$.data.transition.from").value("OPEN"))
                .andExpect(jsonPath("$.data.transition.to").value("CLOSED"));
        mockMvc.perform(get(STATE))
                .andExpect(jsonPath(filter(Fingerprints.DEFAULT) + ".state").value(contains("CLOSED")))
                .andExpect(jsonPath(filter(Fingerprints.DEFAULT) + ".quarantined").value(contains(false)));
    }
}
