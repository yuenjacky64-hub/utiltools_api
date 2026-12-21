package com.example.utiltools.scheduling;

import com.example.utiltools.common.GlobalExceptionHandler;
import com.example.utiltools.resilience.AuditEntry;
import com.example.utiltools.resilience.CircuitState;
import com.example.utiltools.resilience.CircuitTrigger;
import com.example.utiltools.resilience.PassResetConflictException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * DOD-01..DOD-07: the operator-fenced reset of a quarantined maintenance pass (REQ-01..REQ-07).
 *
 * <p>The accepted transition is proven end to end (three failed ticks -> {@code OPEN} -> reset ->
 * {@code CLOSED}, one {@code OPERATOR_RESET} audit row, the next tick's body runs), and every
 * refusal — closed pass, stale failure count, {@code HALF_OPEN} probe, live abandoned attempt — is
 * proven to leave state, counters, timestamps and the audit trail byte-identical. The controller
 * assertions cover the 200/400/409 contract, and the concurrency scenario proves exactly one
 * winner per quarantined pass.</p>
 */
@DisplayName("Operator reset of quarantined maintenance passes (MaintenancePassResetTest)")
final class MaintenancePassResetTest {

    private static final Instant START = Instant.parse("2026-01-01T00:00:00Z");
    private static final String COOLDOWN_PROBE_AT = "2026-01-01T00:01:00Z";
    private static final MaintenancePass PASS = MaintenancePass.CONTACT_REAP_SCHEDULED;

    private MaintenanceTaskScheduler taskScheduler;
    private MaintenancePassGuard guard;
    private MutableClock clock;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        MaintenanceSchedulingProperties properties = MaintenanceSchedulingProperties.defaults();
        taskScheduler = new MaintenanceTaskScheduler(properties);
        taskScheduler.initialize();
        clock = new MutableClock(START);
        guard = new MaintenancePassGuard(properties, clock);
        mockMvc = buildMockMvc(new SchedulerStatusController(taskScheduler, properties, guard));
    }

    @AfterEach
    void tearDown() {
        taskScheduler.shutdown();
    }

    @Test
    @DisplayName("a reset of a pass quarantined by three failed ticks clears it and lets the next tick run")
    void shouldResetQuarantinedPassAndLetNextTickRun() {
        quarantineThreeTimes(guard, PASS);
        MaintenancePassGuard.PassSnapshot quarantined = row(guard, PASS);
        assertThat(quarantined.state()).isEqualTo(CircuitState.OPEN);
        assertThat(quarantined.consecutiveFailures()).isEqualTo(3);
        assertThat(quarantined.nextProbeAt()).isEqualTo(Instant.parse(COOLDOWN_PROBE_AT));
        assertThat(quarantined.resets()).isZero();
        assertThat(quarantined.lastResetAt()).isNull();
        int auditBefore = guard.auditSize();

        MaintenancePassGuard.PassSnapshot reset = guard.reset(PASS, CircuitState.OPEN, 3);

        assertThat(reset.state()).isEqualTo(CircuitState.CLOSED);
        assertThat(reset.consecutiveFailures()).isZero();
        assertThat(reset.nextProbeAt()).isNull();
        assertThat(reset.resets()).isEqualTo(1L);
        assertThat(reset.lastResetAt()).isEqualTo(START);
        assertThat(reset.failed()).isEqualTo(3L);
        assertThat(guard.auditSize()).isEqualTo(auditBefore + 1);
        AuditEntry newest = guard.recentTransitions(1).get(0);
        assertThat(newest.trigger()).isEqualTo(CircuitTrigger.OPERATOR_RESET);
        assertThat(newest.from()).isEqualTo(CircuitState.OPEN);
        assertThat(newest.to()).isEqualTo(CircuitState.CLOSED);
        assertThat(newest.fingerprint()).isEqualTo(PASS.name());

        AtomicBoolean bodyRan = new AtomicBoolean();
        guard.run(PASS, () -> bodyRan.set(true));
        assertThat(bodyRan).isTrue();
        assertThat(row(guard, PASS).succeeded()).isEqualTo(1L);
        assertThat(row(guard, PASS).resets()).isEqualTo(1L);
    }

    @Test
    @DisplayName("every non-matching reset is refused and leaves state, counters, timestamps and audit untouched")
    void shouldRefuseEveryNonMatchingResetWithoutMutatingState() throws Exception {
        closedRefusalScenario();
        staleCountRefusalScenario();
        probeInFlightRefusalScenario();
        abandonedAttemptRefusalScenario();
    }

    @Test
    @DisplayName("a CLOSED pass cannot be reset and nothing is mutated")
    void shouldRefuseResetOfClosedPass() {
        closedRefusalScenario();
    }

    @Test
    @DisplayName("a stale consecutive-failure count cannot reset an OPEN pass")
    void shouldRefuseResetWithStaleFailureCount() {
        staleCountRefusalScenario();
    }

    @Test
    @DisplayName("a pass with a live HALF_OPEN probe lease cannot be reset")
    void shouldRefuseResetWhileProbeIsInFlight() throws Exception {
        probeInFlightRefusalScenario();
    }

    @Test
    @DisplayName("a pass whose timed-out attempt is still alive cannot be reset until that attempt dies")
    void shouldRefuseResetWhileAbandonedAttemptLives() throws Exception {
        abandonedAttemptRefusalScenario();
    }

    @Test
    @DisplayName("a refused reset keeps a bounded message that never carries the attempt body's text")
    void shouldKeepBoundedConflictMessageWithoutAttemptText() {
        String secret = "boom-secret-attempt-body-text";
        for (int tick = 0; tick < 3; tick++) {
            try {
                guard.run(PASS, () -> {
                    throw new IllegalStateException(secret);
                });
            } catch (IllegalStateException expected) {
                // the guard rethrows the body failure after counting it
            }
        }
        int auditBefore = guard.auditSize();
        MaintenancePassGuard.PassSnapshot before = row(guard, PASS);

        assertThatThrownBy(() -> guard.reset(PASS, CircuitState.OPEN, 7))
                .isInstanceOf(PassResetConflictException.class)
                .hasMessageNotContaining(secret)
                .satisfies(thrown -> {
                    PassResetConflictException conflict = (PassResetConflictException) thrown;
                    assertThat(conflict.getMessage().length())
                            .isLessThanOrEqualTo(PassResetConflictException.MAX_MESSAGE_LENGTH);
                    assertThat(conflict.getMessage())
                            .contains(PASS.name())
                            .contains("expected 7 consecutive failures but found 3");
                    assertThat(conflict.reason())
                            .isEqualTo(PassResetConflictException.Reason.FAILURE_COUNT_MISMATCH);
                });
        assertThat(guard.auditSize()).isEqualTo(auditBefore);
        assertThat(row(guard, PASS)).isEqualTo(before);
    }

    @Test
    @DisplayName("GET /passes exposes resets and lastResetAt: zero before, one plus a timestamp after")
    void shouldExposeResetsAndLastResetAt() throws Exception {
        mockMvc.perform(get("/api/v1/utils/maintenance/passes"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.passes[" + PASS.ordinal() + "].resets").value(0))
                .andExpect(jsonPath("$.data.passes[" + PASS.ordinal() + "].lastResetAt").doesNotExist());

        quarantineThreeTimes(guard, PASS);
        mockMvc.perform(post("/api/v1/utils/maintenance/passes/" + PASS.name() + "/reset")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedState\":\"OPEN\",\"expectedConsecutiveFailures\":3}"))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/v1/utils/maintenance/passes"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.passes[" + PASS.ordinal() + "].resets").value(1))
                .andExpect(jsonPath("$.data.passes[" + PASS.ordinal() + "].lastResetAt")
                        .value(START.toString()))
                .andExpect(jsonPath("$.data.passes[" + PASS.ordinal() + "].state")
                        .value(CircuitState.CLOSED.name()));
    }

    /** DOD-02 (1/4): a pass that never failed is {@code CLOSED}, so a reset is a pure refusal. */
    private void closedRefusalScenario() {
        freshGuard();
        guard.run(PASS, () -> {
            // one clean tick registers the fingerprint as CLOSED
        });
        assertRefusedWithoutMutation(CircuitState.OPEN, 0, PassResetConflictException.Reason.NOT_OPEN);
    }

    /** DOD-02 (2/4): a stale expected failure count cannot clear an {@code OPEN} pass. */
    private void staleCountRefusalScenario() {
        freshGuard();
        quarantineThreeTimes(guard, PASS);
        assertRefusedWithoutMutation(CircuitState.OPEN, 2,
                PassResetConflictException.Reason.FAILURE_COUNT_MISMATCH);
    }

    /** DOD-02 (3/4): a {@code HALF_OPEN} pass with a live probe lease is refused without mutation. */
    private void probeInFlightRefusalScenario() throws Exception {
        freshGuard();
        quarantineThreeTimes(guard, PASS);
        clock.advance(Duration.ofSeconds(120));

        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch entered = new CountDownLatch(1);
        Thread probe = new Thread(() -> {
            try {
                guard.run(PASS, () -> {
                    entered.countDown();
                    awaitQuietly(release);
                });
            } catch (RuntimeException ignored) {
                // a probe outcome is not the subject of this assertion
            }
        }, "probe-" + PASS.name());
        probe.start();
        try {
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
            awaitState(guard, PASS, CircuitState.HALF_OPEN);
            MaintenancePassGuard.PassSnapshot before = row(guard, PASS);
            int auditBefore = guard.auditSize();

            assertThatThrownBy(() -> guard.reset(PASS, CircuitState.OPEN, before.consecutiveFailures()))
                    .isInstanceOf(PassResetConflictException.class)
                    .extracting(thrown -> ((PassResetConflictException) thrown).reason())
                    .isEqualTo(PassResetConflictException.Reason.PROBE_LEASE_LIVE);

            assertThat(row(guard, PASS)).isEqualTo(before);
            assertThat(row(guard, PASS).resets()).isZero();
            assertThat(row(guard, PASS).lastResetAt()).isNull();
            assertThat(guard.auditSize()).isEqualTo(auditBefore);
        } finally {
            release.countDown();
            probe.join(TimeUnit.SECONDS.toMillis(10));
        }
    }

    /** DOD-02 (4/4): a timed-out attempt that is still running blocks the reset until it dies. */
    private void abandonedAttemptRefusalScenario() throws Exception {
        MaintenanceSchedulingProperties timing =
                new MaintenanceSchedulingProperties(8, "maintenance-", 5, 3, 1, 60_000L, 10_000L, 120L);
        MaintenancePassGuard timedGuard = new MaintenancePassGuard(timing, clock);
        CountDownLatch release = new CountDownLatch(1);
        try {
            failOnce(timedGuard, PASS);
            failOnce(timedGuard, PASS);

            try {
                try {
                    timedGuard.run(PASS, () -> {
                        while (true) {
                            try {
                                release.await();
                                return;
                            } catch (InterruptedException ignored) {
                                // a body that ignores interruption stays alive past the deadline
                            }
                        }
                    });
                } catch (PassTimeoutException expected) {
                    // the deadline fired and the attempt was recorded as abandoned
                }

                MaintenancePassGuard.PassSnapshot before = row(timedGuard, PASS);
                assertThat(before.overrunning()).isTrue();
                assertThat(before.state()).isEqualTo(CircuitState.OPEN);
                int auditBefore = timedGuard.auditSize();

                assertThatThrownBy(() -> timedGuard.reset(PASS, CircuitState.OPEN, 3))
                        .isInstanceOf(PassResetConflictException.class)
                        .extracting(thrown -> ((PassResetConflictException) thrown).reason())
                        .isEqualTo(PassResetConflictException.Reason.ATTEMPT_ALIVE);
                assertThat(row(timedGuard, PASS)).isEqualTo(before);
                assertThat(timedGuard.auditSize()).isEqualTo(auditBefore);
            } finally {
                release.countDown();
            }

            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (row(timedGuard, PASS).overrunning() && System.nanoTime() < deadline) {
                Thread.sleep(20L);
            }
            assertThat(row(timedGuard, PASS).overrunning()).isFalse();

            MaintenancePassGuard.PassSnapshot reset =
                    timedGuard.reset(PASS, CircuitState.OPEN, 3);
            assertThat(reset.state()).isEqualTo(CircuitState.CLOSED);
            assertThat(reset.consecutiveFailures()).isZero();
            assertThat(reset.resets()).isEqualTo(1L);
        } finally {
            release.countDown();
        }
    }

    @Test
    @DisplayName("detaching the wedged attempt of an OPEN pass lets the fenced reset and the next tick through")
    void shouldResetQuarantinedPassAfterDetach() throws Exception {
        MaintenanceSchedulingProperties timing =
                new MaintenanceSchedulingProperties(8, "maintenance-", 5, 3, 1, 60_000L, 10_000L, 120L);
        MaintenancePassGuard timedGuard = new MaintenancePassGuard(timing, clock);
        MockMvc timed = buildMockMvc(new SchedulerStatusController(taskScheduler, timing, timedGuard));
        CountDownLatch release = new CountDownLatch(1);
        try {
            failOnce(timedGuard, PASS);
            failOnce(timedGuard, PASS);
            try {
                timedGuard.run(PASS, () -> {
                    while (true) {
                        try {
                            release.await();
                            return;
                        } catch (InterruptedException ignored) {
                            // a body that ignores interruption stays alive past the deadline
                        }
                    }
                });
            } catch (PassTimeoutException expected) {
                // the deadline fired and the attempt was recorded as abandoned
            }

            MaintenancePassGuard.PassSnapshot abandoned = row(timedGuard, PASS);
            assertThat(abandoned.state()).isEqualTo(CircuitState.OPEN);
            assertThat(abandoned.consecutiveFailures()).isEqualTo(3);
            assertThat(abandoned.overrunning()).isTrue();
            String token = abandoned.abandonedAttemptId();
            assertThat(token).isNotNull();

            // the operator fences off the wedged attempt: only the guard telemetry moves
            timed.perform(post("/api/v1/utils/maintenance/passes/" + PASS.name() + "/detach")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"expectedAttemptId\":\"" + token + "\","
                                    + "\"reason\":\"wedged reaper body\"}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.pass").value(PASS.name()))
                    .andExpect(jsonPath("$.data.abandonedAttemptId").doesNotExist())
                    .andExpect(jsonPath("$.data.overrunning").value(false))
                    .andExpect(jsonPath("$.data.detaches").value(1))
                    .andExpect(jsonPath("$.data.state").value(CircuitState.OPEN.name()))
                    .andExpect(jsonPath("$.data.failed").value(3));

            MaintenancePassGuard.PassSnapshot detached = row(timedGuard, PASS);
            assertThat(detached.state()).isEqualTo(CircuitState.OPEN);
            assertThat(detached.consecutiveFailures()).isEqualTo(3);
            assertThat(detached.failed()).isEqualTo(3L);
            assertThat(detached.lastDetachAt()).isEqualTo(START);
            assertThat(timedGuard.liveAttemptThreads())
                    .as("detach released the wedged attempt's slot exactly once")
                    .isZero();
            int auditBefore = timedGuard.auditSize();

            // the OPEN pass now accepts the fenced reset even though the detached thread is alive
            timed.perform(post("/api/v1/utils/maintenance/passes/" + PASS.name() + "/reset")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"expectedState\":\"OPEN\",\"expectedConsecutiveFailures\":3}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.state").value(CircuitState.CLOSED.name()))
                    .andExpect(jsonPath("$.data.consecutiveFailures").value(0))
                    .andExpect(jsonPath("$.data.resets").value(1))
                    .andExpect(jsonPath("$.data.failed").value(3))
                    .andExpect(jsonPath("$.data.detaches").value(1));
            assertThat(timedGuard.auditSize()).isEqualTo(auditBefore + 1);
            assertThat(timedGuard.recentTransitions(1).get(0).trigger())
                    .isEqualTo(CircuitTrigger.OPERATOR_RESET);

            // and the next tick executes its body
            AtomicBoolean bodyRan = new AtomicBoolean();
            timedGuard.run(PASS, () -> bodyRan.set(true));
            assertThat(bodyRan).isTrue();
            assertThat(row(timedGuard, PASS).succeeded()).isEqualTo(1L);
        } finally {
            release.countDown();
        }

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (timedGuard.liveAttemptThreads() > 0 && System.nanoTime() < deadline) {
            Thread.sleep(20L);
        }
        // the detached thread's exit neither double-decrements nor disturbs the new attempt
        assertThat(timedGuard.liveAttemptThreads()).isZero();
        assertThat(row(timedGuard, PASS).succeeded()).isEqualTo(1L);
        assertThat(row(timedGuard, PASS).abandonedAttemptId()).isNull();
        assertThat(row(timedGuard, PASS).state()).isEqualTo(CircuitState.CLOSED);
    }

    @Test
    @DisplayName("POST /passes/{pass}/reset returns 200 and the updated pass row on success")
    void shouldReturnUpdatedPassRowOnReset() throws Exception {
        quarantineThreeTimes(guard, PASS);

        mockMvc.perform(post("/api/v1/utils/maintenance/passes/" + PASS.name() + "/reset")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedState\":\"OPEN\",\"expectedConsecutiveFailures\":3}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.pass").value(PASS.name()))
                .andExpect(jsonPath("$.data.state").value(CircuitState.CLOSED.name()))
                .andExpect(jsonPath("$.data.consecutiveFailures").value(0))
                .andExpect(jsonPath("$.data.resets").value(1))
                .andExpect(jsonPath("$.data.lastResetAt").value(START.toString()))
                .andExpect(jsonPath("$.data.nextProbeAt").doesNotExist());

        mockMvc.perform(get("/api/v1/utils/maintenance/passes"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.passes[" + PASS.ordinal() + "].resets").value(1))
                .andExpect(jsonPath("$.data.passes[" + PASS.ordinal() + "].state")
                        .value(CircuitState.CLOSED.name()))
                .andExpect(jsonPath("$.data.recentTransitions[0].trigger")
                        .value(CircuitTrigger.OPERATOR_RESET.name()));
    }

    @Test
    @DisplayName("POST /passes/{pass}/reset returns 400 for an invalid body or path value")
    void shouldRejectMalformedResetRequest() throws Exception {
        String path = "/api/v1/utils/maintenance/passes/" + PASS.name() + "/reset";

        mockMvc.perform(post(path).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedState\":\"CLOSED\",\"expectedConsecutiveFailures\":3}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));

        mockMvc.perform(post(path).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedState\":\"OPEN\",\"expectedConsecutiveFailures\":0}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));

        mockMvc.perform(post(path).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedState\":\"OPEN\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));

        mockMvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content("{not json"))
                .andExpect(status().isBadRequest());

        mockMvc.perform(post("/api/v1/utils/maintenance/passes/NOT_A_PASS/reset")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedState\":\"OPEN\",\"expectedConsecutiveFailures\":3}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"));

        // no refused request mutated the pass or the audit trail
        assertThat(row(guard, PASS).state()).isEqualTo(CircuitState.CLOSED);
        assertThat(row(guard, PASS).resets()).isZero();
        assertThat(guard.auditSize()).isZero();
    }

    @Test
    @DisplayName("POST /passes/{pass}/reset rejects an unknown or case-mismatched expectedState with VALIDATION_ERROR")
    void shouldRejectUnknownAndCaseMismatchedExpectedStateWithoutMutation() throws Exception {
        quarantineThreeTimes(guard, PASS);
        MaintenancePassGuard.PassSnapshot before = row(guard, PASS);
        int auditBefore = guard.auditSize();
        String path = "/api/v1/utils/maintenance/passes/" + PASS.name() + "/reset";

        for (String token : new String[]{"MELTED", "open", "Open", "OPEN ", " OPEN", " OPEN ", "", "   "}) {
            mockMvc.perform(post(path).contentType(MediaType.APPLICATION_JSON)
                            .content("{\"expectedState\":\"" + token + "\",\"expectedConsecutiveFailures\":3}"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.success").value(false))
                    .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                    .andExpect(jsonPath("$.details", org.hamcrest.Matchers.hasItem(
                            org.hamcrest.Matchers.containsString("expectedState must be OPEN"))));
        }

        for (String missing : new String[]{
                "{\"expectedConsecutiveFailures\":3}",
                "{\"expectedState\":null,\"expectedConsecutiveFailures\":3}"}) {
            mockMvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content(missing))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.success").value(false))
                    .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                    .andExpect(jsonPath("$.details", org.hamcrest.Matchers.hasItem(
                            org.hamcrest.Matchers.containsString("expectedState must be OPEN"))));
        }

        // the quarantined pass is untouched: still OPEN at three failures, never reset, no audit row
        assertThat(row(guard, PASS)).isEqualTo(before);
        assertThat(row(guard, PASS).state()).isEqualTo(CircuitState.OPEN);
        assertThat(row(guard, PASS).consecutiveFailures()).isEqualTo(3);
        assertThat(row(guard, PASS).resets()).isZero();
        assertThat(row(guard, PASS).lastResetAt()).isNull();
        assertThat(guard.auditSize()).isEqualTo(auditBefore);
    }

    @Test
    @DisplayName("POST /passes/{pass}/reset returns 409 PASS_RESET_CONFLICT for a stale expectation")
    void shouldReturn409ForStaleExpectation() throws Exception {
        quarantineThreeTimes(guard, PASS);
        int auditBefore = guard.auditSize();

        mockMvc.perform(post("/api/v1/utils/maintenance/passes/" + PASS.name() + "/reset")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedState\":\"OPEN\",\"expectedConsecutiveFailures\":5}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("PASS_RESET_CONFLICT"))
                .andExpect(jsonPath("$.details.pass").value(PASS.name()))
                .andExpect(jsonPath("$.details.actualState").value(CircuitState.OPEN.name()))
                .andExpect(jsonPath("$.details.actualConsecutiveFailures").value(3))
                .andExpect(jsonPath("$.details.expectedConsecutiveFailures").value(5))
                .andExpect(jsonPath("$.details.reason").value("FAILURE_COUNT_MISMATCH"));

        assertThat(row(guard, PASS).state()).isEqualTo(CircuitState.OPEN);
        assertThat(row(guard, PASS).consecutiveFailures()).isEqualTo(3);
        assertThat(row(guard, PASS).resets()).isZero();
        assertThat(guard.auditSize()).isEqualTo(auditBefore);

        // a CLOSED pass is a NOT_OPEN conflict as well
        guard.run(MaintenancePass.AUDIT_JOURNAL_REAP, () -> {
            // one clean tick registers the fingerprint as CLOSED
        });
        mockMvc.perform(post("/api/v1/utils/maintenance/passes/"
                        + MaintenancePass.AUDIT_JOURNAL_REAP.name() + "/reset")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedState\":\"OPEN\",\"expectedConsecutiveFailures\":1}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("PASS_RESET_CONFLICT"))
                .andExpect(jsonPath("$.details.reason").value("NOT_OPEN"));
    }

    @Test
    @DisplayName("concurrent resets are single-winner: one clears the pass, the rest are 409 without audit")
    void shouldAllowExactlyOneWinnerUnderConcurrentResets() throws Exception {
        quarantineThreeTimes(guard, PASS);
        int auditBefore = guard.auditSize();
        int threads = 8;
        CyclicBarrier barrier = new CyclicBarrier(threads);
        List<PassResetConflictException> conflicts = new CopyOnWriteArrayList<>();
        AtomicInteger accepted = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            for (int i = 0; i < threads; i++) {
                pool.execute(() -> {
                    try {
                        barrier.await(10, TimeUnit.SECONDS);
                        guard.reset(PASS, CircuitState.OPEN, 3);
                        accepted.incrementAndGet();
                    } catch (PassResetConflictException refused) {
                        conflicts.add(refused);
                    } catch (Exception unexpected) {
                        throw new IllegalStateException(unexpected);
                    }
                });
            }
        } finally {
            pool.shutdown();
        }
        assertThat(pool.awaitTermination(20, TimeUnit.SECONDS)).isTrue();

        assertThat(accepted.get()).isEqualTo(1);
        assertThat(conflicts).hasSize(threads - 1);
        MaintenancePassGuard.PassSnapshot after = row(guard, PASS);
        assertThat(after.state()).isEqualTo(CircuitState.CLOSED);
        assertThat(after.resets()).isEqualTo(1L);
        assertThat(guard.auditSize()).isEqualTo(auditBefore + 1);
        assertThat(guard.recentTransitions(1).get(0).trigger())
                .isEqualTo(CircuitTrigger.OPERATOR_RESET);
        assertThat(guard.recentTransitions(MaintenancePassGuard.MAX_RECENT_TRANSITIONS).stream()
                .filter(entry -> entry.trigger() == CircuitTrigger.OPERATOR_RESET)
                .count()).isEqualTo(1L);
    }

    /** Fresh guard plus matching clock and MVC so each refusal scenario starts from a clean state. */
    private void freshGuard() {
        MaintenanceSchedulingProperties properties = MaintenanceSchedulingProperties.defaults();
        clock = new MutableClock(START);
        guard = new MaintenancePassGuard(properties, clock);
        mockMvc = buildMockMvc(new SchedulerStatusController(taskScheduler, properties, guard));
    }

    /** Resets {@code expected} against the given live guard and asserts a pure refusal. */
    private void assertRefusedWithoutMutation(CircuitState expectedState, int expectedFailures,
                                              PassResetConflictException.Reason reason) {
        MaintenancePassGuard.PassSnapshot before = row(guard, PASS);
        int auditBefore = guard.auditSize();

        assertThatThrownBy(() -> guard.reset(PASS, expectedState, expectedFailures))
                .isInstanceOf(PassResetConflictException.class)
                .extracting(thrown -> ((PassResetConflictException) thrown).reason())
                .isEqualTo(reason);

        assertThat(row(guard, PASS)).isEqualTo(before);
        assertThat(row(guard, PASS).resets()).isZero();
        assertThat(row(guard, PASS).lastResetAt()).isNull();
        assertThat(guard.auditSize()).isEqualTo(auditBefore);
    }

    /** Three failing ticks move the pass to {@code OPEN} with three consecutive failures. */
    private static void quarantineThreeTimes(MaintenancePassGuard target, MaintenancePass pass) {
        for (int tick = 0; tick < 3; tick++) {
            failOnce(target, pass);
        }
    }

    private static void failOnce(MaintenancePassGuard target, MaintenancePass pass) {
        try {
            target.run(pass, () -> {
                throw new IllegalStateException("pass body failed");
            });
        } catch (IllegalStateException expected) {
            // rethrown unchanged by the guard, which has already counted the failure
        }
    }

    private static MaintenancePassGuard.PassSnapshot row(MaintenancePassGuard target,
                                                        MaintenancePass pass) {
        return target.snapshot().stream()
                .filter(snapshot -> snapshot.pass() == pass)
                .findFirst()
                .orElseThrow();
    }

    private static void awaitState(MaintenancePassGuard target, MaintenancePass pass,
                                   CircuitState expected) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (row(target, pass).state() != expected && System.nanoTime() < deadline) {
            Thread.sleep(10L);
        }
        assertThat(row(target, pass).state()).isEqualTo(expected);
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /** Standalone MVC with the application's ISO-8601 rendering and the real exception handler. */
    private MockMvc buildMockMvc(SchedulerStatusController controller) {
        ObjectMapper mapper = JsonMapper.builder()
                .addModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                .build();
        return MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper))
                .build();
    }

    /** Deterministic clock shared with the guard under test. */
    private static final class MutableClock extends Clock {

        private Instant now;

        private MutableClock(Instant start) {
            this.now = start;
        }

        private void advance(Duration duration) {
            now = now.plus(duration);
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
