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
import java.time.ZoneOffset;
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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * DOD-03, DOD-08: the operator suspension gate routes and their projection through {@code GET /passes}.
 *
 * <p>{@code POST /maintenance/suspend} and {@code POST /maintenance/resume} are token-fenced: a blank,
 * oversized or ISO-control-bearing {@code reason}/{@code suspensionId} is {@code 400 VALIDATION_ERROR},
 * a duplicate suspend or a stale resume is {@code 409 PASS_SUSPENSION_CONFLICT} and leaves the reported
 * state byte-identical, and {@code GET /passes} stays a strict read-only projection of the gate plus the
 * per-pass suspended telemetry.</p>
 *
 * <p>The stack is the same standalone {@link MockMvc} used by {@code MaintenancePassResetTest}: the real
 * controller, the real {@code GlobalExceptionHandler} and a {@code JavaTimeModule} converter, against a
 * guard built on a fixed clock so {@code suspendedAt} is deterministic.</p>
 */
@DisplayName("Maintenance suspension gate routes (SchedulerStatusControllerTest)")
final class SchedulerStatusControllerTest {

    private static final String SUSPEND = "/api/v1/utils/maintenance/suspend";
    private static final String RESUME = "/api/v1/utils/maintenance/resume";
    private static final String PASSES = "/api/v1/utils/maintenance/passes";
    private static final String SUSPENDED_AT = "2026-01-01T00:00:00Z";

    private MaintenanceTaskScheduler taskScheduler;
    private MaintenancePassGuard guard;
    private ObjectMapper mapper;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        MaintenanceSchedulingProperties properties = MaintenanceSchedulingProperties.defaults();
        taskScheduler = new MaintenanceTaskScheduler(properties);
        taskScheduler.initialize();
        guard = new MaintenancePassGuard(properties,
                Clock.fixed(Instant.parse(SUSPENDED_AT), ZoneOffset.UTC));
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
    void tearDown() {
        taskScheduler.shutdown();
    }

    @Test
    @DisplayName("GET /passes exposes gate metadata and per-pass suspended telemetry")
    void shouldProjectSuspensionMetadataAndPerPassSuspendedTelemetry() throws Exception {
        // no gate: the suspension component is present but carries no token, timestamp or reason
        mockMvc.perform(get(PASSES))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.suspension.suspended").value(false))
                .andExpect(jsonPath("$.data.suspension.suspensionId").doesNotExist())
                .andExpect(jsonPath("$.data.suspension.suspendedAt").doesNotExist())
                .andExpect(jsonPath("$.data.suspension.reason").doesNotExist())
                .andExpect(jsonPath("$.data.passes[0].suspended").value(0))
                .andExpect(jsonPath("$.data.passes[0].lastSuspendedAt").doesNotExist());

        String suspensionId = suspend("incident: reaper runaway");

        // one refused tick, so the per-pass telemetry is observable
        guard.run(MaintenancePass.AUDIT_JOURNAL_REAP, () -> {
            throw new IllegalStateException("a suspended tick must never reach the body");
        });

        mockMvc.perform(get(PASSES))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.suspension.suspended").value(true))
                .andExpect(jsonPath("$.data.suspension.suspensionId").value(suspensionId))
                .andExpect(jsonPath("$.data.suspension.suspendedAt").value(SUSPENDED_AT))
                .andExpect(jsonPath("$.data.suspension.reason").value("incident: reaper runaway"))
                .andExpect(jsonPath("$.data.passes[0].pass")
                        .value(MaintenancePass.AUDIT_JOURNAL_REAP.name()))
                .andExpect(jsonPath("$.data.passes[0].suspended").value(1))
                .andExpect(jsonPath("$.data.passes[0].lastSuspendedAt").value(SUSPENDED_AT))
                .andExpect(jsonPath("$.data.passes[0].lastOutcome").value("SUSPENDED"))
                .andExpect(jsonPath("$.data.passes[0].succeeded").value(0))
                .andExpect(jsonPath("$.data.passes[0].failed").value(0))
                .andExpect(jsonPath("$.data.passes[0].skipped").value(0))
                .andExpect(jsonPath("$.data.passes[0].state").value(CircuitState.CLOSED.name()))
                .andExpect(jsonPath("$.data.auditSize").value(0))
                .andExpect(jsonPath("$.data.auditCapacity")
                        .value(MaintenancePassGuard.AUDIT_CAPACITY));
    }

    @Test
    @DisplayName("a valid suspend and the exact resume token both return 200")
    void shouldSuspendAndResumeWithTheCurrentToken() throws Exception {
        MvcResult accepted = mockMvc.perform(post(SUSPEND)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"deploy: rolling restart\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.suspended").value(true))
                .andExpect(jsonPath("$.data.suspensionId").isNotEmpty())
                .andExpect(jsonPath("$.data.suspendedAt").value(SUSPENDED_AT))
                .andExpect(jsonPath("$.data.reason").value("deploy: rolling restart"))
                .andReturn();
        String suspensionId = mapper.readTree(accepted.getResponse().getContentAsString())
                .path("data").path("suspensionId").asText();

        mockMvc.perform(post(RESUME)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"suspensionId\":\"" + suspensionId + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.suspended").value(false))
                .andExpect(jsonPath("$.data.suspensionId").value(suspensionId));

        mockMvc.perform(get(PASSES))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.suspension.suspended").value(false))
                .andExpect(jsonPath("$.data.suspension.suspensionId").doesNotExist());

        // the gate is open again: the next tick runs normally
        mockMvc.perform(post(SUSPEND)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"second incident\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.suspensionId").isNotEmpty());
    }

    @Test
    @DisplayName("a duplicate suspend is 409 PASS_SUSPENSION_CONFLICT and changes no gate or pass row")
    void shouldRefuseDuplicateSuspendWithoutChangingGateOrPassRows() throws Exception {
        suspend("deploy");
        String before = passesData();

        mockMvc.perform(post(SUSPEND)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"second attempt\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("PASS_SUSPENSION_CONFLICT"))
                .andExpect(jsonPath("$.details.kind").value("ALREADY_SUSPENDED"))
                .andExpect(jsonPath("$.details.suspendedAt").value(SUSPENDED_AT));

        assertThat(passesData()).isEqualTo(before);
    }

    @Test
    @DisplayName("a stale or absent token is 409 PASS_SUSPENSION_CONFLICT and leaves the rows byte-identical")
    void shouldRefuseStaleResumeAndLeaveGateAndRowsByteIdentical() throws Exception {
        // no gate active at all
        mockMvc.perform(post(RESUME)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"suspensionId\":\"whatever\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("PASS_SUSPENSION_CONFLICT"))
                .andExpect(jsonPath("$.details.kind").value("NOT_SUSPENDED"))
                .andExpect(jsonPath("$.details.suspendedAt").doesNotExist());
        assertThat(guard.suspension().suspended()).isFalse();

        MaintenancePassGuard.SuspensionSnapshot gate = guard.suspend("incident");
        String before = passesData();

        for (String stale : new String[] {"stale-token",
                gate.suspensionId().toUpperCase(java.util.Locale.ROOT),
                " " + gate.suspensionId()}) {
            mockMvc.perform(post(RESUME)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"suspensionId\":\"" + stale + "\"}"))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.error").value("PASS_SUSPENSION_CONFLICT"))
                    .andExpect(jsonPath("$.details.kind").value("TOKEN_MISMATCH"))
                    .andExpect(jsonPath("$.details.suspendedAt").value(SUSPENDED_AT));
            assertThat(passesData()).isEqualTo(before);
        }

        assertThat(guard.suspension()).isEqualTo(gate);
    }

    @Test
    @DisplayName("a blank, oversized or ISO-control reason is 400 VALIDATION_ERROR")
    void shouldReturnValidationErrorForBlankOversizedOrControlCharacterReason() throws Exception {
        for (String invalid : new String[] {
                "{\"reason\":\"\"}",
                "{\"reason\":\"   \"}",
                "{\"reason\":\"" + "x".repeat(MaintenancePassGuard.MAX_REASON_LENGTH + 1) + "\"}",
                "{\"reason\":\"bad\\u0007bell\"}",
                "{}"}) {
            mockMvc.perform(post(SUSPEND)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(invalid))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));
        }

        // a rejected body never opens the gate
        assertThat(guard.suspension().suspended()).isFalse();
    }

    @Test
    @DisplayName("a blank or oversized resume token is 400 VALIDATION_ERROR")
    void shouldReturnValidationErrorForBlankResumeToken() throws Exception {
        MaintenancePassGuard.SuspensionSnapshot gate = guard.suspend("incident");
        String before = passesData();

        for (String invalid : new String[] {
                "{\"suspensionId\":\"\"}",
                "{\"suspensionId\":\"  \"}",
                "{\"suspensionId\":\""
                        + "t".repeat(MaintenancePassGuard.MAX_SUSPENSION_ID_LENGTH + 1) + "\"}",
                "{}"}) {
            mockMvc.perform(post(RESUME)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(invalid))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));
        }

        assertThat(passesData()).isEqualTo(before);
        assertThat(guard.suspension()).isEqualTo(gate);
    }

    @Test
    @DisplayName("polling stays read-only while suspended and across a refused stale resume")
    void shouldKeepPollingReadOnlyWhileSuspended() throws Exception {
        suspend("read-only probe");
        String whileSuspended = passesData();
        assertThat(passesData()).isEqualTo(whileSuspended);

        // a refused stale resume changes nothing either
        mockMvc.perform(post(RESUME)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"suspensionId\":\"stale\"}"))
                .andExpect(status().isConflict());
        assertThat(passesData()).isEqualTo(whileSuspended);

        guard.resume(guard.suspension().suspensionId());
        String open = passesData();
        assertThat(passesData()).isEqualTo(open);
    }

    /** Suspends through the route and returns the issued token. */
    private String suspend(String reason) throws Exception {
        MvcResult result = mockMvc.perform(post(SUSPEND)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"" + reason + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode data = mapper.readTree(result.getResponse().getContentAsString()).path("data");
        return data.path("suspensionId").asText();
    }

    /** The {@code data} node of {@code GET /passes}; the envelope timestamp is not part of the contract. */
    private String passesData() throws Exception {
        String json = mockMvc.perform(get(PASSES))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();
        return mapper.readTree(json).path("data").toString();
    }
}
