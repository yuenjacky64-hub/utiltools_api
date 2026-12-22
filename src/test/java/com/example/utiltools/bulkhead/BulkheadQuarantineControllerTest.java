package com.example.utiltools.bulkhead;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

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
 * Operator contract for the two quarantine routes.
 *
 * <p>The machine is driven through the real admission path: the single permit is held by an unrelated
 * client, so every attempt under test enters a wait lane and loses its bounded wait, which is the only
 * event that advances the quarantine. The clock is injected, so {@code nextProbeAt} and
 * {@code retryAfterSeconds} are deterministic.</p>
 */
@DisplayName("BulkheadStatusController quarantine routes")
class BulkheadQuarantineControllerTest {

    private static final String QUARANTINE_PATH = "/api/v1/utils/bulkhead/quarantine";
    private static final String CLIENT_KEY = "client-quarantined-Z";

    private final ObjectMapper objectMapper = JsonMapper.builder()
            .addModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            .build();

    private static final Instant BASE = Instant.parse("2026-01-01T00:00:00Z");

    /** Fixed-start, manually advanced clock: cooldown and Retry-After are deterministic. */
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

    private static BulkheadProperties properties(int maxConcurrent, long maxWaitMs, int threshold,
                                                 long cooldownMs) {
        return new BulkheadProperties(true, maxConcurrent, maxWaitMs, true, true, threshold,
                cooldownMs, 1_024, 128);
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

    /** One attempt that enters a wait lane and loses its bounded wait. */
    private static void loseWait(RequestBulkhead bulkhead, String key) {
        assertThat(bulkhead.admit(key).outcome())
                .isEqualTo(RequestBulkhead.Admission.Outcome.FULL);
    }

    private static String resetBody(String expectedState, int expectedConsecutiveFailures) {
        return "{\"expectedState\":\"" + expectedState + "\",\"expectedConsecutiveFailures\":"
                + expectedConsecutiveFailures + "}";
    }

    private static String resetBody(String expectedState) {
        return "{\"expectedState\":\"" + expectedState + "\"}";
    }

    @Test
    @DisplayName("GET quarantine lists the effective threshold, cooldown and the opaque entry")
    void listingShape() throws Exception {
        MutableClock clock = new MutableClock(BASE);
        BulkheadProperties properties = properties(1, 50L, 2, 30_000L);
        RequestBulkhead bulkhead = new RequestBulkhead(properties, clock);
        RequestBulkhead.Permit holder = bulkhead.tryAdmit("holder").orElseThrow();

        loseWait(bulkhead, CLIENT_KEY);
        loseWait(bulkhead, CLIENT_KEY);

        MvcResult result = mockMvc(bulkhead).perform(get(QUARANTINE_PATH))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.threshold").value(2))
                .andExpect(jsonPath("$.data.cooldownMs").value(30_000))
                .andExpect(jsonPath("$.data.trackedClients").value(1))
                .andExpect(jsonPath("$.data.quarantinedClients").value(1))
                .andExpect(jsonPath("$.data.halfOpenClients").value(0))
                .andExpect(jsonPath("$.data.operatorResetCount").value(0))
                .andExpect(jsonPath("$.data.entries.length()").value(1))
                .andExpect(jsonPath("$.data.entries[0].state").value("OPEN"))
                .andExpect(jsonPath("$.data.entries[0].consecutiveFailures").value(2))
                .andExpect(jsonPath("$.data.entries[0].openedAt").value("2026-01-01T00:00:00Z"))
                .andExpect(jsonPath("$.data.entries[0].nextProbeAt").value("2026-01-01T00:00:30Z"))
                .andExpect(jsonPath("$.data.entries[0].halfOpen").value(false))
                .andExpect(jsonPath("$.data.entries[0].quarantineId").isNotEmpty())
                .andExpect(jsonPath("$.data.transitions.length()").value(1))
                .andExpect(jsonPath("$.data.transitions[0].fromState").value("CLOSED"))
                .andExpect(jsonPath("$.data.transitions[0].toState").value("OPEN"))
                .andExpect(jsonPath("$.data.transitions[0].trigger").value("TIMEOUT_THRESHOLD"))
                .andExpect(jsonPath("$.data.transitions[0].consecutiveFailures").value(2))
                .andReturn();

        String body = result.getResponse().getContentAsString();
        assertThat(body).doesNotContain(CLIENT_KEY).doesNotContain("holder");
        holder.release();
    }

    @Test
    @DisplayName("a fenced reset answers 200 and retires the id")
    void resetSucceedsAndRetiresTheId() throws Exception {
        MutableClock clock = new MutableClock(BASE);
        BulkheadProperties properties = properties(1, 50L, 1, 30_000L);
        RequestBulkhead bulkhead = new RequestBulkhead(properties, clock);
        RequestBulkhead.Permit holder = bulkhead.tryAdmit("holder").orElseThrow();

        loseWait(bulkhead, CLIENT_KEY);
        String quarantineId = bulkhead.quarantineListing().entries().get(0).quarantineId();

        mockMvc(bulkhead).perform(post(QUARANTINE_PATH + "/" + quarantineId + "/reset")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(resetBody("OPEN", 1)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.quarantineId").value(quarantineId))
                .andExpect(jsonPath("$.data.previousState").value("OPEN"))
                .andExpect(jsonPath("$.data.state").value("CLOSED"))
                .andExpect(jsonPath("$.data.consecutiveFailures").value(0))
                .andExpect(jsonPath("$.data.operatorResetCount").value(1))
                .andExpect(jsonPath("$.data.at").value("2026-01-01T00:00:00Z"));

        String listing = mockMvc(bulkhead).perform(get(QUARANTINE_PATH))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.entries.length()").value(0))
                .andExpect(jsonPath("$.data.quarantinedClients").value(0))
                .andExpect(jsonPath("$.data.operatorResetCount").value(1))
                .andExpect(jsonPath("$.data.transitions[0].trigger").value("OPERATOR_RESET"))
                .andReturn().getResponse().getContentAsString();
        assertThat(listing).doesNotContain(CLIENT_KEY);

        // The retired id replays as 404, not as a second success.
        mockMvc(bulkhead).perform(post(QUARANTINE_PATH + "/" + quarantineId + "/reset")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(resetBody("OPEN", 1)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("BULKHEAD_QUARANTINE_NOT_FOUND"))
                .andExpect(jsonPath("$.details.quarantineId").value(quarantineId));

        holder.release();
    }

    @Test
    @DisplayName("an unknown quarantine id is a 404")
    void resetUnknownIdIs404() throws Exception {
        BulkheadProperties properties = properties(1, 50L, 1, 30_000L);
        RequestBulkhead bulkhead = new RequestBulkhead(properties, new MutableClock(BASE));

        mockMvc(bulkhead).perform(post(QUARANTINE_PATH + "/00000000-0000-0000-0000-000000000000/reset")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(resetBody("OPEN", 1)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("BULKHEAD_QUARANTINE_NOT_FOUND"))
                .andExpect(jsonPath("$.details.quarantineId")
                        .value("00000000-0000-0000-0000-000000000000"));
    }

    @Test
    @DisplayName("a stale expected state is a 409 STATE_MISMATCH and mutates nothing")
    void resetStaleStateIs409() throws Exception {
        MutableClock clock = new MutableClock(BASE);
        BulkheadProperties properties = properties(1, 50L, 1, 30_000L);
        RequestBulkhead bulkhead = new RequestBulkhead(properties, clock);
        RequestBulkhead.Permit holder = bulkhead.tryAdmit("holder").orElseThrow();

        loseWait(bulkhead, CLIENT_KEY);
        BulkheadQuarantineEntry before = bulkhead.quarantineListing().entries().get(0);
        int rowsBefore = bulkhead.quarantineListing().transitions().size();

        mockMvc(bulkhead).perform(post(QUARANTINE_PATH + "/" + before.quarantineId() + "/reset")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(resetBody("HALF_OPEN", before.consecutiveFailures())))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("BULKHEAD_QUARANTINE_CONFLICT"))
                .andExpect(jsonPath("$.details.reason").value("STATE_MISMATCH"))
                .andExpect(jsonPath("$.details.state").value("OPEN"));

        BulkheadQuarantineListResponse after = bulkhead.quarantineListing();
        assertThat(after.entries()).containsExactly(before);
        assertThat(after.operatorResetCount()).isZero();
        assertThat(after.transitions()).hasSize(rowsBefore);
        holder.release();
    }

    @Test
    @DisplayName("a stale counter is a 409 COUNT_MISMATCH and mutates nothing")
    void resetStaleCountIs409() throws Exception {
        MutableClock clock = new MutableClock(BASE);
        BulkheadProperties properties = properties(1, 50L, 1, 30_000L);
        RequestBulkhead bulkhead = new RequestBulkhead(properties, clock);
        RequestBulkhead.Permit holder = bulkhead.tryAdmit("holder").orElseThrow();

        loseWait(bulkhead, CLIENT_KEY);
        BulkheadQuarantineEntry before = bulkhead.quarantineListing().entries().get(0);

        mockMvc(bulkhead).perform(post(QUARANTINE_PATH + "/" + before.quarantineId() + "/reset")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(resetBody("OPEN", before.consecutiveFailures() + 7)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("BULKHEAD_QUARANTINE_CONFLICT"))
                .andExpect(jsonPath("$.details.reason").value("COUNT_MISMATCH"))
                .andExpect(jsonPath("$.details.consecutiveFailures")
                        .value(before.consecutiveFailures()));

        assertThat(bulkhead.quarantineListing().entries()).containsExactly(before);
        assertThat(bulkhead.quarantineListing().operatorResetCount()).isZero();
        holder.release();
    }

    @Test
    @DisplayName("a live HALF_OPEN probe is a 409 LIVE_PROBE and mutates nothing")
    void resetWithLiveProbeIs409() throws Exception {
        MutableClock clock = new MutableClock(BASE);
        BulkheadProperties properties = properties(1, 600L, 1, 30_000L);
        RequestBulkhead bulkhead = new RequestBulkhead(properties, clock);
        RequestBulkhead.Permit holder = bulkhead.tryAdmit("holder").orElseThrow();

        loseWait(bulkhead, CLIENT_KEY);
        BulkheadQuarantineEntry before = bulkhead.quarantineListing().entries().get(0);
        clock.advance(Duration.ofMillis(30_000L));

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<RequestBulkhead.Admission> probe = pool.submit(() -> bulkhead.admit(CLIENT_KEY));
            awaitTrue("the half-open probe to be admitted into the lane",
                    () -> bulkhead.snapshot().halfOpenClients() == 1);
            BulkheadQuarantineEntry live = bulkhead.quarantineListing().entries().get(0);
            assertThat(live.state()).isEqualTo(BulkheadQuarantineState.HALF_OPEN);

            mockMvc(bulkhead).perform(post(QUARANTINE_PATH + "/" + live.quarantineId() + "/reset")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(resetBody("HALF_OPEN", live.consecutiveFailures())))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.error").value("BULKHEAD_QUARANTINE_CONFLICT"))
                    .andExpect(jsonPath("$.details.reason").value("LIVE_PROBE"))
                    .andExpect(jsonPath("$.details.quarantineId")
                            .value(before.quarantineId()));

            BulkheadQuarantineEntry after = bulkhead.quarantineListing().entries().get(0);
            assertThat(after.state()).isEqualTo(BulkheadQuarantineState.HALF_OPEN);
            assertThat(after.quarantineId()).isEqualTo(before.quarantineId());
            assertThat(after.halfOpen()).isTrue();
            assertThat(bulkhead.quarantineListing().operatorResetCount()).isZero();
            assertThat(bulkhead.snapshot().halfOpenClients()).isEqualTo(1);

            holder.release();
            RequestBulkhead.Admission admitted = probe.get(5, TimeUnit.SECONDS);
            assertThat(admitted.outcome()).isEqualTo(RequestBulkhead.Admission.Outcome.ADMITTED);
            admitted.permit().release();
        } finally {
            pool.shutdownNow();
        }

        assertThat(bulkhead.quarantineListing().entries()).isEmpty();
        assertThat(bulkhead.quarantineListing().operatorResetCount()).isZero();
    }

    @Test
    @DisplayName("both routes stay reachable while the bulkhead is saturated")
    void routesStayReachableWhileSaturated() throws Exception {
        MutableClock clock = new MutableClock(BASE);
        BulkheadProperties properties = properties(1, 50L, 1, 30_000L);
        RequestBulkhead bulkhead = new RequestBulkhead(properties, clock);
        RequestBulkhead.Permit holder = bulkhead.tryAdmit("holder").orElseThrow();
        loseWait(bulkhead, CLIENT_KEY);

        String quarantineId = bulkhead.quarantineListing().entries().get(0).quarantineId();
        assertThat(bulkhead.snapshot().available()).isZero();

        mockMvc(bulkhead).perform(get(QUARANTINE_PATH))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.quarantinedClients").value(1));
        mockMvc(bulkhead).perform(get("/api/v1/utils/bulkhead/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.available").value(0))
                .andExpect(jsonPath("$.data.quarantinedClients").value(1))
                .andExpect(jsonPath("$.data.halfOpenClients").value(0))
                .andExpect(jsonPath("$.data.trackedClients").value(1))
                .andExpect(jsonPath("$.data.operatorResetCount").value(0));
        mockMvc(bulkhead).perform(post(QUARANTINE_PATH + "/" + quarantineId + "/reset")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(resetBody("OPEN", 1)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.state").value("CLOSED"));

        holder.release();
    }

    @Test
    @DisplayName("an unknown expectedState is a 400 VALIDATION_ERROR")
    void resetRejectsUnknownState() throws Exception {
        BulkheadProperties properties = properties(1, 50L, 1, 30_000L);
        RequestBulkhead bulkhead = new RequestBulkhead(properties, new MutableClock(BASE));
        Optional<RequestBulkhead.Permit> permit = bulkhead.tryAdmit("holder");
        assertThat(permit).isPresent();

        mockMvc(bulkhead).perform(post(QUARANTINE_PATH + "/some-id/reset")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(resetBody("MELTED", 1)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));

        permit.orElseThrow().release();
    }

    @Test
    @DisplayName("an omitted expectedConsecutiveFailures is a 400 VALIDATION_ERROR and mutates nothing")
    void resetRejectsMissingCount() throws Exception {
        MutableClock clock = new MutableClock(BASE);
        BulkheadProperties properties = properties(1, 50L, 1, 30_000L);
        RequestBulkhead bulkhead = new RequestBulkhead(properties, clock);
        RequestBulkhead.Permit holder = bulkhead.tryAdmit("holder").orElseThrow();

        loseWait(bulkhead, CLIENT_KEY);
        BulkheadQuarantineEntry before = bulkhead.quarantineListing().entries().get(0);
        int rowsBefore = bulkhead.quarantineListing().transitions().size();

        mockMvc(bulkhead).perform(post(QUARANTINE_PATH + "/" + before.quarantineId() + "/reset")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(resetBody("OPEN")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details[0]").value("expectedConsecutiveFailures is required"));

        mockMvc(bulkhead).perform(get(QUARANTINE_PATH))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.entries.length()").value(1))
                .andExpect(jsonPath("$.data.entries[0].quarantineId").value(before.quarantineId()))
                .andExpect(jsonPath("$.data.entries[0].state").value("OPEN"))
                .andExpect(jsonPath("$.data.entries[0].consecutiveFailures")
                        .value(before.consecutiveFailures()))
                .andExpect(jsonPath("$.data.operatorResetCount").value(0))
                .andExpect(jsonPath("$.data.transitions.length()").value(rowsBefore));

        BulkheadQuarantineListResponse after = bulkhead.quarantineListing();
        assertThat(after.entries()).containsExactly(before);
        assertThat(after.operatorResetCount()).isZero();
        assertThat(after.transitions()).hasSize(rowsBefore);
        holder.release();
    }

    @Test
    @DisplayName("an explicit null expectedConsecutiveFailures is a 400 VALIDATION_ERROR and mutates nothing")
    void resetRejectsNullCount() throws Exception {
        MutableClock clock = new MutableClock(BASE);
        BulkheadProperties properties = properties(1, 50L, 1, 30_000L);
        RequestBulkhead bulkhead = new RequestBulkhead(properties, clock);
        RequestBulkhead.Permit holder = bulkhead.tryAdmit("holder").orElseThrow();

        loseWait(bulkhead, CLIENT_KEY);
        BulkheadQuarantineEntry before = bulkhead.quarantineListing().entries().get(0);
        int rowsBefore = bulkhead.quarantineListing().transitions().size();

        mockMvc(bulkhead).perform(post(QUARANTINE_PATH + "/" + before.quarantineId() + "/reset")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedState\":\"OPEN\",\"expectedConsecutiveFailures\":null}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details[0]").value("expectedConsecutiveFailures is required"));

        BulkheadQuarantineListResponse after = bulkhead.quarantineListing();
        assertThat(after.entries()).containsExactly(before);
        assertThat(after.operatorResetCount()).isZero();
        assertThat(after.transitions()).hasSize(rowsBefore);
        holder.release();
    }

    @Test
    @DisplayName("a negative expectedConsecutiveFailures is a 400 VALIDATION_ERROR and mutates nothing")
    void resetRejectsNegativeCount() throws Exception {
        MutableClock clock = new MutableClock(BASE);
        BulkheadProperties properties = properties(1, 50L, 1, 30_000L);
        RequestBulkhead bulkhead = new RequestBulkhead(properties, clock);
        RequestBulkhead.Permit holder = bulkhead.tryAdmit("holder").orElseThrow();

        loseWait(bulkhead, CLIENT_KEY);
        BulkheadQuarantineEntry before = bulkhead.quarantineListing().entries().get(0);
        int rowsBefore = bulkhead.quarantineListing().transitions().size();

        mockMvc(bulkhead).perform(post(QUARANTINE_PATH + "/" + before.quarantineId() + "/reset")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(resetBody("OPEN", -1)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details[0]").value("expectedConsecutiveFailures must be >= 0"));

        BulkheadQuarantineListResponse after = bulkhead.quarantineListing();
        assertThat(after.entries()).containsExactly(before);
        assertThat(after.operatorResetCount()).isZero();
        assertThat(after.transitions()).hasSize(rowsBefore);
        holder.release();
    }

    @Test
    @DisplayName("an omitted expectedConsecutiveFailures with an unknown id is a 400, never a 404")
    void resetRejectsMissingCountWithUnknownId() throws Exception {
        BulkheadProperties properties = properties(1, 50L, 1, 30_000L);
        RequestBulkhead bulkhead = new RequestBulkhead(properties, new MutableClock(BASE));

        mockMvc(bulkhead).perform(post(QUARANTINE_PATH + "/00000000-0000-0000-0000-000000000000/reset")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(resetBody("OPEN")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details[0]").value("expectedConsecutiveFailures is required"));
    }

    @Test
    @DisplayName("a present zero counter reaches the fence as a 409 COUNT_MISMATCH")
    void resetPresentZeroReachesTheFence() throws Exception {
        MutableClock clock = new MutableClock(BASE);
        BulkheadProperties properties = properties(1, 50L, 1, 30_000L);
        RequestBulkhead bulkhead = new RequestBulkhead(properties, clock);
        RequestBulkhead.Permit holder = bulkhead.tryAdmit("holder").orElseThrow();

        loseWait(bulkhead, CLIENT_KEY);
        BulkheadQuarantineEntry before = bulkhead.quarantineListing().entries().get(0);

        mockMvc(bulkhead).perform(post(QUARANTINE_PATH + "/" + before.quarantineId() + "/reset")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(resetBody("OPEN", 0)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("BULKHEAD_QUARANTINE_CONFLICT"))
                .andExpect(jsonPath("$.details.reason").value("COUNT_MISMATCH"))
                .andExpect(jsonPath("$.details.consecutiveFailures")
                        .value(before.consecutiveFailures()));

        assertThat(bulkhead.quarantineListing().entries()).containsExactly(before);
        assertThat(bulkhead.quarantineListing().operatorResetCount()).isZero();
        holder.release();
    }

    @Test
    @DisplayName("neither route's JSON ever carries a raw client key")
    void jsonNeverCarriesAClientKey() throws Exception {
        MutableClock clock = new MutableClock(BASE);
        // A generous lane wait: the probe must still be waiting when the listing is read.
        BulkheadProperties properties = properties(1, 5_000L, 1, 30_000L);
        RequestBulkhead bulkhead = new RequestBulkhead(properties, clock);
        RequestBulkhead.Permit holder = bulkhead.tryAdmit("holder-key-value").orElseThrow();

        loseWait(bulkhead, CLIENT_KEY);
        String quarantineId = bulkhead.quarantineListing().entries().get(0).quarantineId();
        clock.advance(Duration.ofMillis(30_000L));

        ExecutorService pool = Executors.newSingleThreadExecutor();
        String listingBody;
        try {
            Future<RequestBulkhead.Admission> probe = pool.submit(() -> bulkhead.admit(CLIENT_KEY));
            awaitTrue("the half-open probe to be admitted into the lane",
                    () -> bulkhead.snapshot().halfOpenClients() == 1);

            listingBody = mockMvc(bulkhead).perform(get(QUARANTINE_PATH))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.entries[0].state").value("HALF_OPEN"))
                    .andExpect(jsonPath("$.data.halfOpenClients").value(1))
                    .andReturn().getResponse().getContentAsString();

            holder.release();
            RequestBulkhead.Admission admitted = probe.get(5, TimeUnit.SECONDS);
            assertThat(admitted.outcome()).isEqualTo(RequestBulkhead.Admission.Outcome.ADMITTED);
            admitted.permit().release();
        } finally {
            pool.shutdownNow();
        }

        String statusBody = mockMvc(bulkhead).perform(get("/api/v1/utils/bulkhead/status"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        JsonNode transitions = objectMapper.readTree(listingBody).get("data").get("transitions");
        assertThat(transitions.size()).as("the probe is still live: no completion row yet")
                .isEqualTo(2);
        List<String> triggers = new java.util.ArrayList<>();
        transitions.forEach(row -> triggers.add(row.get("trigger").asText()));
        assertThat(triggers).containsExactly("PROBE_GRANTED", "TIMEOUT_THRESHOLD");

        assertThat(listingBody)
                .as("the listing must never echo a client key")
                .doesNotContain(CLIENT_KEY)
                .doesNotContain("holder-key-value")
                .contains(quarantineId);
        assertThat(statusBody)
                .as("status is aggregate only")
                .doesNotContain(CLIENT_KEY)
                .doesNotContain("holder-key-value");
    }
}
