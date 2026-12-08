package com.example.utiltools.scheduling;

import com.example.utiltools.common.GlobalExceptionHandler;
import com.example.utiltools.resilience.CircuitState;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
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
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * DOD-01 / DOD-02 / DOD-04 / DOD-08: the per-pass operator gate routes (REQ-01, REQ-02).
 *
 * <p>{@code POST /maintenance/passes/{pass}/suspend} mints its own {@code suspensionId} for exactly
 * one pass and {@code POST /maintenance/passes/{pass}/resume} releases only that pass when the exact
 * token is echoed. Every refusal is a {@code 400} ({@code VALIDATION_ERROR} for a malformed body,
 * {@code BAD_REQUEST} for an unknown pass) or a {@code 409 PASS_SUSPENSION_CONFLICT} with a bounded
 * {@code details.kind}, and leaves the gate map plus every {@code GET /passes} row byte-identical.</p>
 *
 * <p>The stack is the same standalone {@link MockMvc} as {@code SchedulerStatusControllerTest}: the
 * real controller, the real {@code GlobalExceptionHandler} and a {@code JavaTimeModule} converter,
 * against a guard on a {@link MutableClock} so {@code suspendedAt} is deterministic.</p>
 */
@DisplayName("Per-pass maintenance suspension routes (MaintenancePassSuspensionTest)")
final class MaintenancePassSuspensionTest {

    private static final String PASSES = "/api/v1/utils/maintenance/passes";
    private static final MaintenancePass PASS = MaintenancePass.AUDIT_JOURNAL_REAP;
    private static final MaintenancePass OTHER = MaintenancePass.JOBS_EVICT_EXPIRED_JOBS;
    private static final String SUSPEND_PATH = PASSES + "/" + PASS.name() + "/suspend";
    private static final String RESUME_PATH = PASSES + "/" + PASS.name() + "/resume";
    private static final Instant START = Instant.parse("2026-01-01T00:00:00Z");
    private static final String START_TEXT = "2026-01-01T00:00:00Z";
    private static final long TIMEOUT_MS = 120L;

    private final MutableClock clock = new MutableClock(START);
    /** Every latch is released by {@link #tearDown()} so a failing assertion cannot leak a thread. */
    private final List<CountDownLatch> latches = new CopyOnWriteArrayList<>();

    private MaintenanceTaskScheduler taskScheduler;
    private MaintenancePassGuard guard;
    private ObjectMapper mapper;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        MaintenanceSchedulingProperties properties = new MaintenanceSchedulingProperties(
                8, "maintenance-", 5, 5, 1, 60_000L, 10_000L, TIMEOUT_MS);
        taskScheduler = new MaintenanceTaskScheduler(properties);
        taskScheduler.initialize();
        guard = new MaintenancePassGuard(properties, clock);
        mapper = JsonMapper.builder()
                .addModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                .build();
        mockMvc = MockMvcBuilders
                .standaloneSetup(new SchedulerStatusController(taskScheduler, properties, guard))
                .setControllerAdvice(new GlobalExceptionHandler())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper))
                .build();
    }

    @AfterEach
    void tearDown() throws Exception {
        for (CountDownLatch latch : latches) {
            latch.countDown();
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (guard != null && guard.liveAttemptThreads() > 0 && System.nanoTime() < deadline) {
            Thread.sleep(20L);
        }
        if (taskScheduler != null) {
            taskScheduler.shutdown();
            taskScheduler = null;
        }
    }

    @Test
    @DisplayName("suspend returns 200 with its own token, or 400/409 for every refusal branch")
    void shouldSuspendOnePassAndReturnSuspensionIdTimestampAndReason() throws Exception {
        MvcResult accepted = mockMvc.perform(post(SUSPEND_PATH)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"incident: reaper runaway\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.pass").value(PASS.name()))
                .andExpect(jsonPath("$.data.suspended").value(true))
                .andExpect(jsonPath("$.data.suspensionId").isNotEmpty())
                .andExpect(jsonPath("$.data.suspendedAt").value(START_TEXT))
                .andExpect(jsonPath("$.data.reason").value("incident: reaper runaway"))
                .andReturn();
        String token = data(accepted).get("suspensionId").asText();
        assertThat(guard.passSuspension(PASS).suspensionId()).isEqualTo(token);
        assertThat(guard.suspension().suspended())
                .as("a per-pass suspend never opens the process-wide gate")
                .isFalse();
        String suspendedRows = passView(PASS);

        // 409 PASS_ALREADY_SUSPENDED: the pass already holds a live per-pass gate
        mockMvc.perform(post(SUSPEND_PATH).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"duplicate\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("PASS_SUSPENSION_CONFLICT"))
                .andExpect(jsonPath("$.details.kind").value("PASS_ALREADY_SUSPENDED"))
                .andExpect(jsonPath("$.details.suspendedAt").value(START_TEXT));
        assertThat(passView(PASS)).isEqualTo(suspendedRows);

        // 400 VALIDATION_ERROR: blank, oversized and control-character reasons are body errors
        for (String body : List.of("{\"reason\":\"   \"}", "{\"reason\":\"\"}",
                "{\"reason\":\"" + "x".repeat(MaintenancePassGuard.MAX_REASON_LENGTH + 1)
                        + "\"}", "{\"reason\":\"line\\nbreak\"}")) {
            mockMvc.perform(post(SUSPEND_PATH).contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                    .andExpect(jsonPath("$.details.reason").doesNotExist());
        }
        assertThat(passView(PASS)).isEqualTo(suspendedRows);

        // 400 BAD_REQUEST: an unknown pass name is never echoed raw and never reaches the guard
        mockMvc.perform(post(PASSES + "/NOPE/suspend").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"typo\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.message").value("unknown maintenance pass: NOPE"));

        mockMvc.perform(post(RESUME_PATH).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"suspensionId\":\"" + token + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.suspended").value(false));

        // 409 PROCESS_WIDE_GATE_ACTIVE: no per-pass gate can be opened behind the global one
        MaintenancePassGuard.SuspensionSnapshot global = guard.suspend("deploy");
        mockMvc.perform(post(SUSPEND_PATH).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"too late\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("PASS_SUSPENSION_CONFLICT"))
                .andExpect(jsonPath("$.details.kind").value("PROCESS_WIDE_GATE_ACTIVE"))
                .andExpect(jsonPath("$.details.suspendedAt").value(START_TEXT));
        assertThat(guard.passSuspension(PASS).suspended()).isFalse();
        guard.resume(global.suspensionId());

        // 409 PASS_ATTEMPT_ALIVE: a pass whose timed-out attempt is still running is not gateable
        CountDownLatch stuck = latch();
        AtomicReference<Thread> attemptThread = new AtomicReference<>();
        abandon(stuck, attemptThread);
        mockMvc.perform(post(SUSPEND_PATH).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"wedged\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("PASS_SUSPENSION_CONFLICT"))
                .andExpect(jsonPath("$.details.kind").value("PASS_ATTEMPT_ALIVE"))
                .andExpect(jsonPath("$.details.suspendedAt").value(nullValue()));
        assertThat(guard.passSuspension(PASS).suspended()).isFalse();
        stuck.countDown();
        awaitTrue(() -> !attemptThread.get().isAlive(), "the wedged attempt thread exited");
    }

    @Test
    @DisplayName("resume releases only the named pass and only for its exact token")
    void shouldResumeOnePassWithItsExactTokenAndRestoreItsPreviousState() throws Exception {
        String token = suspendPass("incident: reaper runaway");
        String otherToken = suspendPass(OTHER, "sibling incident");
        guard.run(PASS, () -> {
            throw new IllegalStateException("a suspended tick must never reach the body");
        });
        String gatedRows = passView(PASS);
        String otherRows = passView(OTHER);

        // 409 TOKEN_MISMATCH: a token minted for another pass cannot release this one
        mockMvc.perform(post(RESUME_PATH).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"suspensionId\":\"" + otherToken + "\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("PASS_SUSPENSION_CONFLICT"))
                .andExpect(jsonPath("$.details.kind").value("TOKEN_MISMATCH"));
        // 400 VALIDATION_ERROR: a blank token is a body error, not a conflict
        mockMvc.perform(post(RESUME_PATH).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"suspensionId\":\"  \"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));
        assertThat(passView(PASS)).isEqualTo(gatedRows);

        // the per-pass gate stays releasable while the process-wide gate is up: the two gates are
        // independent, so a scoped release is never blocked by the global one
        MaintenancePassGuard.SuspensionSnapshot global = guard.suspend("deploy");
        assertThat(guard.suspension().suspended()).isTrue();

        MvcResult resumed = mockMvc.perform(post(RESUME_PATH)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"suspensionId\":\"" + token + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.pass").value(PASS.name()))
                .andExpect(jsonPath("$.data.suspended").value(false))
                .andExpect(jsonPath("$.data.suspensionId").value(token))
                .andExpect(jsonPath("$.data.suspendedAt").value(START_TEXT))
                .andExpect(jsonPath("$.data.reason").value("incident: reaper runaway"))
                .andReturn();
        assertThat(data(resumed).get("suspended").asBoolean()).isFalse();
        assertThat(guard.passSuspension(PASS).suspensionId()).isNull();
        assertThat(guard.suspension().suspended())
                .as("releasing one pass leaves the process-wide gate alone").isTrue();

        JsonNode restored = row(PASS);
        assertThat(restored.get("passSuspended").asBoolean()).isFalse();
        assertThat(restored.get("passSuspensionId").isNull()).isTrue();
        assertThat(restored.get("passSuspensionReason").isNull()).isTrue();
        assertThat(restored.get("passSuspendedTicks").asLong())
                .as("resume reopens the gate, it resets no counter").isEqualTo(1L);
        assertThat(restored.get("state").asText()).isEqualTo(CircuitState.CLOSED.name());
        assertThat(restored.get("consecutiveFailures").asLong()).isZero();
        assertThat(restored.get("suspended").asLong()).isZero();
        assertThat(restored.get("succeeded").asLong()).isZero();
        assertThat(restored.get("failed").asLong()).isZero();
        assertThat(restored.get("skipped").asLong()).isZero();
        assertThat(guard.auditSize())
                .as("gates never write to the guard's bounded AuditTrail").isZero();

        // the sibling pass keeps its own gate untouched
        assertThat(passView(OTHER)).isEqualTo(otherRows);
        assertThat(guard.passSuspension(OTHER).suspensionId()).isEqualTo(otherToken);

        // 409 PROCESS_WIDE_GATE_ACTIVE: with no per-pass gate left, the global gate owns the refusal
        mockMvc.perform(post(RESUME_PATH).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"suspensionId\":\"" + token + "\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("PASS_SUSPENSION_CONFLICT"))
                .andExpect(jsonPath("$.details.kind").value("PROCESS_WIDE_GATE_ACTIVE"));
        assertThat(row(PASS)).isEqualTo(restored);
        guard.resume(global.suspensionId());

        // 409 NOT_SUSPENDED: the released pass has no per-pass gate left to release
        mockMvc.perform(post(RESUME_PATH).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"suspensionId\":\"" + token + "\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.details.kind").value("NOT_SUSPENDED"));
        assertThat(row(PASS)).isEqualTo(restored);
    }

    @Test
    @DisplayName("one gated pass leaves the other seven rows and the process-wide gate independent")
    void shouldKeepTheOtherSevenPassesAndTheProcessWideGateIndependent() throws Exception {
        String gatedRowsBefore = passView(OTHER);
        String othersBefore = otherRows();

        String token = suspendPass("incident");

        assertThat(guard.passSuspension(PASS).suspended()).isTrue();
        assertThat(guard.passSuspension(PASS).suspensionId()).isEqualTo(token);
        assertThat(passView(OTHER))
                .as("no sibling row moves when one pass is gated")
                .isEqualTo(gatedRowsBefore);
        assertThat(otherRows()).isEqualTo(othersBefore);
        assertThat(guard.snapshot().stream().filter(p -> p.pass() != PASS)
                .allMatch(p -> !p.passSuspended()))
                .isTrue();

        // every other pass still executes its body while the gated pass refuses
        AtomicInteger others = new AtomicInteger();
        AtomicInteger gated = new AtomicInteger();
        for (MaintenancePass pass : MaintenancePass.values()) {
            guard.run(pass, pass == PASS ? gated::incrementAndGet : others::incrementAndGet);
        }
        assertThat(gated.get()).isZero();
        assertThat(others.get()).isEqualTo(MaintenancePass.values().length - 1);
        JsonNode gatedRow = row(PASS);
        assertThat(gatedRow.get("passSuspendedTicks").asLong()).isEqualTo(1L);
        assertThat(gatedRow.get("lastOutcome").asText()).isEqualTo("SUSPENDED");
        assertThat(gatedRow.get("suspended").asLong()).isZero();
        for (JsonNode sibling : rows()) {
            String name = sibling.get("pass").asText();
            if (PASS.name().equals(name)) {
                continue;
            }
            assertThat(sibling.get("passSuspended").asBoolean())
                    .as("%s must not be gated", name).isFalse();
            assertThat(sibling.get("passSuspendedTicks").asLong())
                    .as("%s was never gated", name).isZero();
            assertThat(sibling.get("succeeded").asLong())
                    .as("%s counted a success", name).isEqualTo(1L);
            assertThat(sibling.get("suspended").asLong())
                    .as("%s was not refused", name).isZero();
        }

        // the process-wide gate still governs all eight passes, the gated one included
        MaintenancePassGuard.SuspensionSnapshot global = guard.suspend("deploy");
        assertThat(guard.passSuspension(PASS).suspensionId())
                .as("the process-wide suspend leaves per-pass registrations in place")
                .isEqualTo(token);
        guard.run(PASS, gated::incrementAndGet);
        guard.run(OTHER, others::incrementAndGet);
        assertThat(gated.get()).isZero();
        assertThat(others.get())
                .as("the process-wide gate refuses every pass, so no sibling body runs")
                .isEqualTo(MaintenancePass.values().length - 1);
        assertThat(row(PASS).get("suspended").asLong()).isEqualTo(1L);
        assertThat(row(OTHER).get("suspended").asLong()).isEqualTo(1L);
        assertThat(row(PASS).get("passSuspendedTicks").asLong())
                .as("the process-wide refusal moves the global counter, not the per-pass one")
                .isEqualTo(1L);

        guard.resume(global.suspensionId());
        assertThat(guard.suspension().suspended()).isFalse();
        assertThat(guard.passSuspension(PASS).suspensionId())
                .as("the per-pass gate outlives the process-wide cycle").isEqualTo(token);
        clock.advanceMillis(1_000L);
        guard.run(PASS, gated::incrementAndGet);
        guard.run(OTHER, others::incrementAndGet);
        assertThat(gated.get()).isZero();
        assertThat(others.get())
                .as("the sibling body runs again once the process-wide gate lifts")
                .isEqualTo(MaintenancePass.values().length);
        assertThat(row(PASS).get("passSuspendedTicks").asLong()).isEqualTo(2L);

        mockMvc.perform(post(RESUME_PATH).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"suspensionId\":\"" + token + "\"}"))
                .andExpect(status().isOk());
        guard.run(PASS, gated::incrementAndGet);
        assertThat(gated.get()).isEqualTo(1);
        assertThat(row(PASS).get("succeeded").asLong()).isEqualTo(1L);
    }

    @Test
    @DisplayName("the full per-pass cycle over the real stack leaves every other row byte-identical")
    void shouldRunTheFullSuspendResumeCycleForOnePass() throws Exception {
        String before = passView(PASS);
        JsonNode rowBefore = row(PASS);
        String othersBefore = otherRows();
        String globalBefore = data(mockMvc.perform(get(PASSES))
                .andExpect(status().isOk()).andReturn()).get("suspension").toString();

        MvcResult suspended = mockMvc.perform(post(SUSPEND_PATH)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"incident: reaper runaway\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String token = data(suspended).get("suspensionId").asText();

        mockMvc.perform(get(PASSES))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.suspension.suspended").value(false))
                .andExpect(jsonPath("$.data.passes[0].pass").value(PASS.name()))
                .andExpect(jsonPath("$.data.passes[0].passSuspended").value(true))
                .andExpect(jsonPath("$.data.passes[0].passSuspensionId").value(token))
                .andExpect(jsonPath("$.data.passes[0].passSuspendedAt").value(START_TEXT))
                .andExpect(jsonPath("$.data.passes[0].passSuspensionReason")
                        .value("incident: reaper runaway"))
                .andExpect(jsonPath("$.data.passes[0].passSuspendedTicks").value(0))
                .andExpect(jsonPath("$.data.passes[0].suspended").value(0));
        assertThat(otherRows())
                .as("the other seven rows are untouched by the suspend")
                .isEqualTo(othersBefore);

        // one refused tick, so the per-pass telemetry is observable through the projection
        guard.run(PASS, () -> {
            throw new IllegalStateException("a suspended tick must never reach the body");
        });
        mockMvc.perform(get(PASSES))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.passes[0].passSuspendedTicks").value(1))
                .andExpect(jsonPath("$.data.passes[0].lastOutcome").value("SUSPENDED"))
                .andExpect(jsonPath("$.data.passes[0].lastPassSuspendedAt").value(START_TEXT))
                .andExpect(jsonPath("$.data.passes[0].succeeded").value(0))
                .andExpect(jsonPath("$.data.passes[0].state").value(CircuitState.CLOSED.name()))
                .andExpect(jsonPath("$.data.auditSize").value(0));

        mockMvc.perform(post(RESUME_PATH).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"suspensionId\":\"" + token + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.pass").value(PASS.name()))
                .andExpect(jsonPath("$.data.suspended").value(false))
                .andExpect(jsonPath("$.data.suspensionId").value(token));

        mockMvc.perform(get(PASSES))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.suspension.suspended").value(false))
                .andExpect(jsonPath("$.data.passes[0].passSuspended").value(false))
                .andExpect(jsonPath("$.data.passes[0].passSuspensionId").doesNotExist())
                .andExpect(jsonPath("$.data.passes[0].passSuspensionReason").doesNotExist())
                .andExpect(jsonPath("$.data.passes[0].passSuspendedTicks").value(1))
                .andExpect(jsonPath("$.data.passes[0].lastPassSuspendedAt").value(START_TEXT));

        JsonNode rowAfter = row(PASS);
        for (String field : unmutableFields()) {
            assertThat(rowAfter.get(field))
                    .as("resume restores %s", field)
                    .isEqualTo(rowBefore.get(field));
        }
        assertThat(rowAfter.get("passSuspendedTicks").asLong())
                .as("only the refusal telemetry accumulates").isEqualTo(1L);
        assertThat(rowAfter.get("lastOutcome").asText())
                .as("the refused tick is the pass's last outcome")
                .isEqualTo("SUSPENDED");
        assertThat(otherRows())
                .as("the other seven rows are untouched by the whole cycle")
                .isEqualTo(othersBefore);
        assertThat(data(mockMvc.perform(get(PASSES)).andExpect(status().isOk()).andReturn())
                .get("suspension").toString())
                .as("the process-wide gate never moves during a per-pass cycle")
                .isEqualTo(globalBefore);
        assertThat(passView(PASS)).isNotEqualTo(before);
    }

    /** Fields a suspend/resume cycle must never move; the per-pass telemetry is checked separately. */
    private static List<String> unmutableFields() {
        return List.of("pass", "state", "consecutiveFailures", "lastFailureAt", "lastSuccessAt",
                "nextProbeAt", "succeeded", "failed", "skipped", "timeoutMs", "timeouts",
                "lastTimeoutAt", "overrunning", "abandonedAttemptId", "overruns", "resets",
                "suspended", "detaches", "passSuspensionId", "passSuspendedAt", "passSuspended",
                "passSuspensionReason");
    }

    private String suspendPass(String reason) throws Exception {
        return suspendPass(PASS, reason);
    }

    private String suspendPass(MaintenancePass pass, String reason) throws Exception {
        MvcResult accepted = mockMvc.perform(post(PASSES + "/" + pass.name() + "/suspend")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(java.util.Map.of("reason", reason))))
                .andExpect(status().isOk())
                .andReturn();
        return data(accepted).get("suspensionId").asText();
    }

    private JsonNode data(MvcResult result) throws Exception {
        return mapper.readTree(result.getResponse().getContentAsString()).get("data");
    }

    private JsonNode row(MaintenancePass pass) throws Exception {
        for (JsonNode row : rows()) {
            if (pass.name().equals(row.get("pass").asText())) {
                return row;
            }
        }
        throw new AssertionError("pass " + pass + " is missing from GET /passes");
    }

    private JsonNode rows() throws Exception {
        return data(mockMvc.perform(get(PASSES)).andExpect(status().isOk()).andReturn())
                .get("passes");
    }

    private String passView(MaintenancePass pass) throws Exception {
        return row(pass).toString();
    }

    private String otherRows() throws Exception {
        List<String> rows = new java.util.ArrayList<>();
        for (JsonNode row : rows()) {
            if (!PASS.name().equals(row.get("pass").asText())) {
                rows.add(row.toString());
            }
        }
        return rows.toString();
    }

    private CountDownLatch latch() {
        CountDownLatch latch = new CountDownLatch(1);
        latches.add(latch);
        return latch;
    }

    /** Drives one tick of {@link #PASS} past {@code pass-timeout-ms} so its attempt stays abandoned. */
    private MaintenancePassGuard.PassSnapshot abandon(CountDownLatch stuck,
            AtomicReference<Thread> attemptThread) {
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
                .anyMatch(p -> p.pass() == PASS && p.overrunning()),
                "the pass recorded an abandoned attempt");
        return guard.snapshot().stream().filter(p -> p.pass() == PASS).findFirst().orElseThrow();
    }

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

    /** Mutable clock so per-pass {@code suspendedAt}/{@code lastSuspendedAt} are deterministic. */
    private static final class MutableClock extends Clock {

        private volatile Instant now;

        private MutableClock(Instant start) {
            this.now = start;
        }

        void advanceMillis(long millis) {
            now = now.plusMillis(millis);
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
