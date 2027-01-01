package com.example.utiltools.bulkhead;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.example.utiltools.common.GlobalExceptionHandler;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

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
 * Operator HTTP contract for the three drain routes (REQ-01, REQ-04, REQ-07): read the gate, close it
 * with a validated reason and a one-time {@code drainId}, reopen it with that exact token.
 *
 * <p>Every refusal case also asserts that the gate and the counters are byte-identical afterwards, so
 * a rejected request can neither close, reopen nor charge a counter.</p>
 */
@DisplayName("BulkheadStatusController drain routes")
class BulkheadDrainControllerTest {

    private static final String DRAIN_PATH = "/api/v1/utils/bulkhead/drain";
    private static final String SUSPEND_PATH = DRAIN_PATH + "/suspend";
    private static final String RESUME_PATH = DRAIN_PATH + "/resume";
    private static final String STATUS_PATH = "/api/v1/utils/bulkhead/status";

    private static final Instant BASE = Instant.parse("2026-01-01T00:00:00Z");

    private final ObjectMapper objectMapper = JsonMapper.builder()
            .addModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            .build();

    /** Fixed-start, manually advanced clock: {@code drainedAt} is deterministic. */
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

    private MockMvc mockMvc(RequestBulkhead bulkhead) {
        return MockMvcBuilders.standaloneSetup(new BulkheadStatusController(bulkhead))
                .setControllerAdvice(new GlobalExceptionHandler())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(objectMapper))
                .build();
    }

    private String json(Object value) throws Exception {
        return objectMapper.writeValueAsString(value);
    }

    /** Reads the raw gate + counters through the real route, so refusals can be diffed exactly. */
    private JsonNode gate(MockMvc mockMvc) throws Exception {
        MvcResult result = mockMvc.perform(get(DRAIN_PATH))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString()).get("data");
    }

    private JsonNode counters(MockMvc mockMvc) throws Exception {
        MvcResult result = mockMvc.perform(get(STATUS_PATH))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString()).get("data");
    }

    @Test
    @DisplayName("GET drain returns an open gate, suspend closes it with a token, resume reopens it")
    void getDrainSuspendAndResumeRoundTrip() throws Exception {
        MutableClock clock = new MutableClock(BASE);
        BulkheadProperties properties = new BulkheadProperties(true, 2, 250L);
        RequestBulkhead bulkhead = new RequestBulkhead(properties, clock);
        MockMvc mockMvc = mockMvc(bulkhead);

        mockMvc.perform(get(DRAIN_PATH))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.draining").value(false))
                .andExpect(jsonPath("$.data.drainId").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.data.drainedAt").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.data.reason").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.data.active").value(0))
                .andExpect(jsonPath("$.data.waiting").value(0))
                .andExpect(jsonPath("$.data.maxConcurrent").value(2));

        RequestBulkhead.Permit held = bulkhead.tryAdmit("client-A").orElseThrow();

        MvcResult suspended = mockMvc.perform(post(SUSPEND_PATH)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("reason", "incident 4711"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.draining").value(true))
                .andExpect(jsonPath("$.data.drainId").isNotEmpty())
                .andExpect(jsonPath("$.data.drainedAt").value("2026-01-01T00:00:00Z"))
                .andExpect(jsonPath("$.data.reason").value("incident 4711"))
                .andExpect(jsonPath("$.data.active").value(1))
                .andExpect(jsonPath("$.data.waiting").value(0))
                .andExpect(jsonPath("$.data.maxConcurrent").value(2))
                .andReturn();
        String drainId = objectMapper.readTree(suspended.getResponse().getContentAsString())
                .get("data").get("drainId").asText();

        // GET is read-only: the same gate comes back and the counters did not move.
        JsonNode before = counters(mockMvc);
        JsonNode read = gate(mockMvc);
        assertThat(read.get("draining").asBoolean()).isTrue();
        assertThat(read.get("drainId").asText()).isEqualTo(drainId);
        assertThat(read.get("reason").asText()).isEqualTo("incident 4711");
        assertThat(read.get("active").asInt()).isEqualTo(1);
        assertThat(read.get("waiting").asInt()).isZero();
        assertThat(counters(mockMvc)).isEqualTo(before);

        // The status route carries the drain state too (REQ-07), without touching it.
        mockMvc.perform(get(STATUS_PATH))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.draining").value(true))
                .andExpect(jsonPath("$.data.drainId").value(drainId))
                .andExpect(jsonPath("$.data.drainedAt").value("2026-01-01T00:00:00Z"))
                .andExpect(jsonPath("$.data.drainReason").value("incident 4711"))
                .andExpect(jsonPath("$.data.active").value(1))
                .andExpect(jsonPath("$.data.available").value(1));

        clock.advance(Duration.ofSeconds(5));

        mockMvc.perform(post(RESUME_PATH)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("drainId", drainId))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.draining").value(false))
                .andExpect(jsonPath("$.data.drainId").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.data.drainedAt").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.data.reason").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.data.active")
                        .value(org.hamcrest.Matchers.is(1)));

        mockMvc.perform(get(STATUS_PATH))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.draining").value(false))
                .andExpect(jsonPath("$.data.drainId").value(org.hamcrest.Matchers.nullValue()));

        held.release();
    }

    @Test
    @DisplayName("suspend on an already closed gate answers 409 ALREADY_DRAINING and mutates nothing")
    void duplicateSuspendIsAConflictThatMutatesNothing() throws Exception {
        MutableClock clock = new MutableClock(BASE);
        RequestBulkhead bulkhead = new RequestBulkhead(
                new BulkheadProperties(true, 2, 250L), clock);
        MockMvc mockMvc = mockMvc(bulkhead);

        RequestBulkhead.Permit held = bulkhead.tryAdmit("client-A").orElseThrow();
        mockMvc.perform(post(SUSPEND_PATH)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("reason", "first fence"))))
                .andExpect(status().isOk());

        JsonNode gateBefore = gate(mockMvc);
        JsonNode countersBefore = counters(mockMvc);
        clock.advance(Duration.ofSeconds(30));

        mockMvc.perform(post(SUSPEND_PATH)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("reason", "second fence"))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value(BulkheadDrainConflictException.ERROR_CODE))
                .andExpect(jsonPath("$.details.kind").value("ALREADY_DRAINING"))
                .andExpect(jsonPath("$.details.drainedAt").value("2026-01-01T00:00:00Z"))
                .andExpect(jsonPath("$.data").doesNotExist());

        assertThat(gate(mockMvc)).isEqualTo(gateBefore);
        assertThat(counters(mockMvc)).isEqualTo(countersBefore);

        held.release();
    }

    @Test
    @DisplayName("resume refuses NOT_DRAINING for an open gate and TOKEN_MISMATCH for a retired token")
    void resumeRefusalsAreConflictsThatMutateNothing() throws Exception {
        MutableClock clock = new MutableClock(BASE);
        RequestBulkhead bulkhead = new RequestBulkhead(
                new BulkheadProperties(true, 2, 250L), clock);
        MockMvc mockMvc = mockMvc(bulkhead);

        JsonNode openGate = gate(mockMvc);
        JsonNode openCounters = counters(mockMvc);

        // Nothing is suspended yet: NOT_DRAINING with a null drainedAt, and no state change.
        mockMvc.perform(post(RESUME_PATH)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("drainId", "any-token"))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value(BulkheadDrainConflictException.ERROR_CODE))
                .andExpect(jsonPath("$.details.kind").value("NOT_DRAINING"))
                .andExpect(jsonPath("$.details.drainedAt")
                        .value(org.hamcrest.Matchers.nullValue()));
        assertThat(gate(mockMvc)).isEqualTo(openGate);
        assertThat(counters(mockMvc)).isEqualTo(openCounters);

        MvcResult suspended = mockMvc.perform(post(SUSPEND_PATH)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("reason", "token fence"))))
                .andExpect(status().isOk())
                .andReturn();
        String drainId = objectMapper.readTree(suspended.getResponse().getContentAsString())
                .get("data").get("drainId").asText();

        JsonNode gateBefore = gate(mockMvc);
        JsonNode countersBefore = counters(mockMvc);

        // A wrong token is refused without mutating the gate, the token or any counter.
        mockMvc.perform(post(RESUME_PATH)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("drainId", "not-the-token"))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value(BulkheadDrainConflictException.ERROR_CODE))
                .andExpect(jsonPath("$.details.kind").value("TOKEN_MISMATCH"))
                .andExpect(jsonPath("$.details.drainedAt").value("2026-01-01T00:00:00Z"));
        assertThat(gate(mockMvc)).isEqualTo(gateBefore);
        assertThat(counters(mockMvc)).isEqualTo(countersBefore);

        // The exact token reopens the gate; replaying it is then NOT_DRAINING and still mutates nothing.
        mockMvc.perform(post(RESUME_PATH)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("drainId", drainId))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.draining").value(false));

        JsonNode reopenedGate = gate(mockMvc);
        JsonNode reopenedCounters = counters(mockMvc);
        mockMvc.perform(post(RESUME_PATH)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("drainId", drainId))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.details.kind").value("NOT_DRAINING"));
        assertThat(gate(mockMvc)).isEqualTo(reopenedGate);
        assertThat(counters(mockMvc)).isEqualTo(reopenedCounters);
    }

    @Test
    @DisplayName("blank, oversize and control-character reason or drainId are 400 and touch nothing")
    void suspendAndResumeValidateTheirBody() throws Exception {
        MutableClock clock = new MutableClock(BASE);
        RequestBulkhead bulkhead = new RequestBulkhead(
                new BulkheadProperties(true, 2, 250L), clock);
        MockMvc mockMvc = mockMvc(bulkhead);

        JsonNode openGate = gate(mockMvc);
        JsonNode openCounters = counters(mockMvc);

        List<String> badSuspendBodies = new ArrayList<>();
        badSuspendBodies.add("{}");
        badSuspendBodies.add(json(Map.of("reason", "")));
        badSuspendBodies.add(json(Map.of("reason", "   ")));
        badSuspendBodies.add(json(Map.of("reason", "x".repeat(201))));
        badSuspendBodies.add(json(Map.of("reason", "bad\u0007reason")));
        badSuspendBodies.add(json(Map.of("reason", "bad\nreason")));

        for (String body : badSuspendBodies) {
            mockMvc.perform(post(SUSPEND_PATH)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(body))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.success").value(false))
                    .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));
            assertThat(gate(mockMvc))
                    .as("a rejected suspend body must not close the gate: %s", body)
                    .isEqualTo(openGate);
            assertThat(counters(mockMvc)).isEqualTo(openCounters);
        }

        List<String> badResumeBodies = new ArrayList<>();
        badResumeBodies.add("{}");
        badResumeBodies.add(json(Map.of("drainId", "")));
        badResumeBodies.add(json(Map.of("drainId", "   ")));
        badResumeBodies.add(json(Map.of("drainId", "y".repeat(65))));
        badResumeBodies.add(json(Map.of("drainId", "token\u0000x")));

        for (String body : badResumeBodies) {
            mockMvc.perform(post(RESUME_PATH)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(body))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));
            assertThat(gate(mockMvc)).isEqualTo(openGate);
            assertThat(counters(mockMvc)).isEqualTo(openCounters);
        }

        // The same validation holds while the gate is closed: a blank token cannot resume it.
        mockMvc.perform(post(SUSPEND_PATH)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("reason", "x".repeat(200)))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.reason").value("x".repeat(200)));
        JsonNode closedGate = gate(mockMvc);
        for (String body : badResumeBodies) {
            mockMvc.perform(post(RESUME_PATH)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(body))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));
            assertThat(gate(mockMvc)).isEqualTo(closedGate);
        }
    }
}
