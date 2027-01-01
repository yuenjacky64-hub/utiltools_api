package com.example.utiltools.bulkhead;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import com.example.utiltools.common.RequestIdFilter;
import com.example.utiltools.ratelimit.RateLimitProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@DisplayName("BulkheadStatusController")
class BulkheadStatusControllerTest {

    private static final String STATUS_PATH = "/api/v1/utils/bulkhead/status";

    private final ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());

    private static final RateLimitProperties RATE_LIMIT =
            new RateLimitProperties(true, 60, 60_000L, 30_000L, 1_000, false);

    private MockMvc mockMvc(RequestBulkhead bulkhead, BulkheadProperties properties) {
        return MockMvcBuilders.standaloneSetup(new BulkheadStatusController(bulkhead))
                .addFilters(new RequestIdFilter(),
                        new RequestBulkheadFilter(bulkhead, properties, RATE_LIMIT, objectMapper))
                .build();
    }

    @Test
    @DisplayName("GET status answers 200 with the eight documented fields")
    void statusReturnsAllFields() throws Exception {
        BulkheadProperties properties = new BulkheadProperties(true, 4, 250L);
        RequestBulkhead bulkhead = new RequestBulkhead(properties);

        mockMvc(bulkhead, properties).perform(get(STATUS_PATH))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.requestId").isNotEmpty())
                .andExpect(jsonPath("$.data.enabled").value(true))
                .andExpect(jsonPath("$.data.maxConcurrent").value(4))
                .andExpect(jsonPath("$.data.maxWaitMs").value(250))
                .andExpect(jsonPath("$.data.active").value(0))
                .andExpect(jsonPath("$.data.available").value(4))
                .andExpect(jsonPath("$.data.waiting").value(0))
                .andExpect(jsonPath("$.data.admittedTotal").value(0))
                .andExpect(jsonPath("$.data.rejectedTotal").value(0));
    }

    @Test
    @DisplayName("status stays 200 and accurate while every permit is held")
    void statusReportsSaturationWhileAllPermitsAreHeldWithoutMutatingCounters() throws Exception {
        BulkheadProperties properties = new BulkheadProperties(true, 2, 0L);
        RequestBulkhead bulkhead = new RequestBulkhead(properties);

        RequestBulkhead.Permit first = bulkhead.tryAdmit().orElseThrow();
        RequestBulkhead.Permit second = bulkhead.tryAdmit().orElseThrow();
        assertThat(bulkhead.tryAdmit()).isEmpty();

        MvcResult result = mockMvc(bulkhead, properties).perform(get(STATUS_PATH))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.enabled").value(true))
                .andExpect(jsonPath("$.data.maxConcurrent").value(2))
                .andExpect(jsonPath("$.data.active").value(2))
                .andExpect(jsonPath("$.data.available").value(0))
                .andExpect(jsonPath("$.data.waiting").value(0))
                .andExpect(jsonPath("$.data.admittedTotal").value(2))
                .andExpect(jsonPath("$.data.rejectedTotal").value(1))
                .andReturn();

        JsonNode data = objectMapper.readTree(result.getResponse().getContentAsString()).get("data");
        List<String> fields = new ArrayList<>();
        data.fieldNames().forEachRemaining(fields::add);
        assertThat(fields).containsExactlyInAnyOrder("enabled", "maxConcurrent", "maxWaitMs", "active",
                "available", "waiting", "admittedTotal", "rejectedTotal", "waitingClients",
                "perClientFairness", "quarantinedClients", "halfOpenClients", "trackedClients",
                "operatorResetCount", "maxConcurrentPerClient", "draining", "drainId", "drainedAt",
                "drainReason");

        first.release();
        second.release();
    }

    @Test
    @DisplayName("status reports the aggregate quarantine counts and mutates no quarantine state")
    void statusReportsQuarantineAggregatesReadOnly() throws Exception {
        BulkheadProperties properties =
                new BulkheadProperties(true, 1, 50L, true, true, 1, 30_000L, 1_024, 128);
        RequestBulkhead bulkhead = new RequestBulkhead(properties);
        RequestBulkhead.Permit held = bulkhead.tryAdmit("203.0.113.5").orElseThrow();

        // One wait-lane timeout at threshold 1 opens the quarantine for this client.
        AtomicReference<Optional<RequestBulkhead.Permit>> loss = new AtomicReference<>();
        Thread loser = new Thread(() -> loss.set(bulkhead.tryAdmit("203.0.113.5")), "quarantine-loser");
        loser.start();
        loser.join(5_000);
        assertThat(loss.get()).as("the loser's bounded wait expired").isEmpty();

        RequestBulkhead.Snapshot beforeStatus = bulkhead.snapshot();
        assertThat(beforeStatus.quarantinedClients()).isEqualTo(1);
        assertThat(beforeStatus.halfOpenClients()).isZero();
        assertThat(beforeStatus.trackedClients()).isEqualTo(1);

        MvcResult result = mockMvc(bulkhead, properties).perform(get(STATUS_PATH))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.quarantinedClients").value(1))
                .andExpect(jsonPath("$.data.halfOpenClients").value(0))
                .andExpect(jsonPath("$.data.trackedClients").value(1))
                .andExpect(jsonPath("$.data.operatorResetCount").value(0))
                .andReturn();

        assertThat(result.getResponse().getContentAsString()).doesNotContain("203.0.113.5");
        RequestBulkhead.Snapshot afterStatus = bulkhead.snapshot();
        assertThat(afterStatus.quarantinedClients()).isEqualTo(1);
        assertThat(afterStatus.halfOpenClients()).isZero();
        assertThat(afterStatus.trackedClients()).isEqualTo(1);
        assertThat(afterStatus.operatorResetCount()).isZero();
        assertThat(afterStatus.rejectedTotal()).isEqualTo(beforeStatus.rejectedTotal());

        held.release();
        assertThat(bulkhead.snapshot().active()).isZero();
    }

    @Test
    @DisplayName("reading status never admits, releases or mutates a counter")
    void statusDoesNotMutateCounters() throws Exception {
        BulkheadProperties properties = new BulkheadProperties(true, 3, 0L);
        RequestBulkhead bulkhead = new RequestBulkhead(properties);
        RequestBulkhead.Permit held = bulkhead.tryAdmit().orElseThrow();
        RequestBulkhead.Snapshot before = bulkhead.snapshot();

        MockMvc mockMvc = mockMvc(bulkhead, properties);
        for (int i = 0; i < 5; i++) {
            mockMvc.perform(get(STATUS_PATH))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.active").value(1))
                    .andExpect(jsonPath("$.data.available").value(2));
        }

        RequestBulkhead.Snapshot after = bulkhead.snapshot();
        assertThat(after.active()).isEqualTo(before.active());
        assertThat(after.available()).isEqualTo(before.available());
        assertThat(after.admittedTotal()).isEqualTo(before.admittedTotal());
        assertThat(after.rejectedTotal()).isEqualTo(before.rejectedTotal());
        assertThat(after.waiting()).isZero();
        held.release();
    }

    @Test
    @DisplayName("a disabled bulkhead is still observable and reports enabled=false")
    void statusReportsDisabledBulkhead() throws Exception {
        BulkheadProperties properties = new BulkheadProperties(false, 1, 0L);
        RequestBulkhead bulkhead = new RequestBulkhead(properties);

        mockMvc(bulkhead, properties).perform(get(STATUS_PATH))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.enabled").value(false))
                .andExpect(jsonPath("$.data.maxConcurrent").value(1))
                .andExpect(jsonPath("$.data.available").value(1))
                .andExpect(jsonPath("$.data.active").value(0));
    }

    @Test
    @DisplayName("saturated status adds the fairness fields, mutates nothing and exposes no client key")
    void statusExposesFairnessFieldsAndMutatesNothingWhenSaturated() throws Exception {
        BulkheadProperties properties = new BulkheadProperties(true, 1, 5_000L, false);
        RequestBulkhead bulkhead = new RequestBulkhead(properties);
        RequestBulkhead.Permit held = bulkhead.tryAdmit("203.0.113.5").orElseThrow();

        CountDownLatch done = new CountDownLatch(1);
        Thread waiter = new Thread(() -> {
            try {
                bulkhead.tryAdmit("198.51.100.7").ifPresent(RequestBulkhead.Permit::release);
            } finally {
                done.countDown();
            }
        }, "bulkhead-status-waiter");
        waiter.start();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (bulkhead.snapshot().waiting() != 1 && System.nanoTime() < deadline) {
            Thread.sleep(5L);
        }
        assertThat(bulkhead.snapshot().waitingClients()).isEqualTo(1);
        RequestBulkhead.Snapshot beforeStatus = bulkhead.snapshot();

        MvcResult result = mockMvc(bulkhead, properties).perform(get(STATUS_PATH))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.enabled").value(true))
                .andExpect(jsonPath("$.data.maxConcurrent").value(1))
                .andExpect(jsonPath("$.data.maxWaitMs").value(5_000))
                .andExpect(jsonPath("$.data.active").value(1))
                .andExpect(jsonPath("$.data.available").value(0))
                .andExpect(jsonPath("$.data.waiting").value(1))
                .andExpect(jsonPath("$.data.admittedTotal").value(1))
                .andExpect(jsonPath("$.data.rejectedTotal").value(0))
                .andExpect(jsonPath("$.data.waitingClients").value(1))
                .andExpect(jsonPath("$.data.perClientFairness").value(false))
                .andReturn();

        String body = result.getResponse().getContentAsString();
        JsonNode data = objectMapper.readTree(body).get("data");
        List<String> fields = new ArrayList<>();
        data.fieldNames().forEachRemaining(fields::add);
        assertThat(fields).contains("waitingClients", "perClientFairness");
        assertThat(fields).contains("enabled", "maxConcurrent", "maxWaitMs", "active", "available",
                "waiting", "admittedTotal", "rejectedTotal");
        assertThat(data.size()).isEqualTo(19);
        assertThat(body).doesNotContain("203.0.113.5").doesNotContain("198.51.100.7");

        RequestBulkhead.Snapshot afterStatus = bulkhead.snapshot();
        assertThat(afterStatus.active()).as("a saturated status read admits nothing")
                .isEqualTo(beforeStatus.active());
        assertThat(afterStatus.waiting()).isEqualTo(beforeStatus.waiting());
        assertThat(afterStatus.waitingClients()).isEqualTo(beforeStatus.waitingClients());
        assertThat(afterStatus.admittedTotal()).isEqualTo(beforeStatus.admittedTotal());
        assertThat(afterStatus.rejectedTotal()).isEqualTo(beforeStatus.rejectedTotal());

        held.release();
        assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();
        RequestBulkhead.Snapshot after = bulkhead.snapshot();
        assertThat(after.admittedTotal()).isEqualTo(2);
        assertThat(after.rejectedTotal()).isZero();
        assertThat(after.active()).isZero();
        assertThat(after.waitingClients()).isZero();
    }

    @Test
    @DisplayName("status reports the configured maxConcurrentPerClient read-only and exposes no client keys")
    void statusReportsMaxConcurrentPerClientReadOnly() throws Exception {
        BulkheadProperties properties =
                new BulkheadProperties(true, 4, 0L, true, true, 3, 30_000L, 1_024, 128, 2);
        RequestBulkhead bulkhead = new RequestBulkhead(properties);

        mockMvc(bulkhead, properties).perform(get(STATUS_PATH))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.maxConcurrent").value(4))
                .andExpect(jsonPath("$.data.maxConcurrentPerClient").value(2))
                .andExpect(jsonPath("$.data.active").value(0))
                .andExpect(jsonPath("$.data.available").value(4));

        // Fill the capped client's two permits and prove neither the status read nor its payload
        // exposes the client identity or admits anything beyond the configured cap.
        RequestBulkhead.Permit first = bulkhead.tryAdmit("203.0.113.5").orElseThrow();
        RequestBulkhead.Permit second = bulkhead.tryAdmit("203.0.113.5").orElseThrow();
        assertThat(bulkhead.tryAdmit("203.0.113.5")).as("capped client refused a third permit").isEmpty();
        RequestBulkhead.Snapshot before = bulkhead.snapshot();
        assertThat(bulkhead.clientActiveCounts()).containsOnlyKeys("203.0.113.5");

        MvcResult result = mockMvc(bulkhead, properties).perform(get(STATUS_PATH))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.maxConcurrentPerClient").value(2))
                .andExpect(jsonPath("$.data.active").value(2))
                .andExpect(jsonPath("$.data.available").value(2))
                .andExpect(jsonPath("$.data.waiting").value(0))
                .andReturn();

        JsonNode data = objectMapper.readTree(result.getResponse().getContentAsString()).get("data");
        assertThat(data.get("maxConcurrentPerClient").isInt()).isTrue();
        assertThat(data.has("clientActive")).isFalse();
        assertThat(result.getResponse().getContentAsString()).doesNotContain("203.0.113.5");
        RequestBulkhead.Snapshot after = bulkhead.snapshot();
        assertThat(after.active()).isEqualTo(before.active());
        assertThat(after.admittedTotal()).isEqualTo(before.admittedTotal());
        assertThat(after.rejectedTotal()).isEqualTo(before.rejectedTotal());

        // A second client still obtains a free permit while the first sits at its cap.
        RequestBulkhead.Permit other = bulkhead.tryAdmit("198.51.100.7").orElseThrow();
        assertThat(bulkhead.snapshot().active()).isEqualTo(3);

        first.release();
        second.release();
        other.release();
        assertThat(bulkhead.snapshot().active()).isZero();
        assertThat(bulkhead.clientActiveCounts()).isEmpty();
    }
}
