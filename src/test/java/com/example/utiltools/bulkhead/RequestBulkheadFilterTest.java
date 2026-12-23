package com.example.utiltools.bulkhead;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import com.example.utiltools.common.ApiResponse;
import com.example.utiltools.common.RequestIdFilter;
import com.example.utiltools.ratelimit.ClientKeyResolver;
import com.example.utiltools.ratelimit.RateLimitProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

import jakarta.servlet.AsyncContext;
import jakarta.servlet.FilterChain;

import org.junit.jupiter.api.DisplayName;
import org.springframework.http.MediaType;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@DisplayName("RequestBulkheadFilter")
class RequestBulkheadFilterTest {

    private static final String UTILS_PATH = "/api/v1/utils/json/formatted";

    private final ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());

    private static BulkheadProperties properties(boolean enabled, int maxConcurrent, long maxWaitMs) {
        return new BulkheadProperties(enabled, maxConcurrent, maxWaitMs);
    }

    /** The rate limiter's own trust rule; false unless a trusted proxy terminates traffic. */
    private static RateLimitProperties rateLimit(boolean trustForwardedHeader) {
        return new RateLimitProperties(true, 60, 60_000L, 30_000L, 1_000, trustForwardedHeader);
    }

    private RequestBulkheadFilter filter(BulkheadProperties properties) {
        return filter(new RequestBulkhead(properties), properties);
    }

    private RequestBulkheadFilter filter(RequestBulkhead bulkhead, BulkheadProperties properties) {
        return new RequestBulkheadFilter(bulkhead, properties, rateLimit(false), objectMapper);
    }

    private RequestBulkheadFilter filter(RequestBulkhead bulkhead, BulkheadProperties properties,
                                         RateLimitProperties rateLimitProperties) {
        return new RequestBulkheadFilter(bulkhead, properties, rateLimitProperties, objectMapper);
    }

    private MockHttpServletRequest request(String path) {
        return new MockHttpServletRequest("GET", path);
    }

    private MockHttpServletRequest forwarded(String path, String clientIp) {
        MockHttpServletRequest request = request(path);
        request.addHeader("X-Forwarded-For", clientIp);
        return request;
    }

    private static void awaitTrue(String what, BooleanSupplier condition) {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(5L);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new AssertionError("interrupted while waiting for " + what, ex);
            }
        }
        throw new AssertionError("timed out waiting for " + what);
    }

    @Test
    @DisplayName("two blocked chain bodies hold the only permits and a third request gets 429 BULKHEAD_FULL")
    void thirdRequestIsRejectedWithBulkheadFullAndChainNeverCalled() throws Exception {
        BulkheadProperties properties = properties(true, 2, 0L);
        RequestBulkhead bulkhead = new RequestBulkhead(properties);
        RequestBulkheadFilter filter = filter(bulkhead, properties);
        ProbeController probe = new ProbeController();

        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(probe)
                .addFilters(new RequestIdFilter(), filter)
                .build();

        CountDownLatch entered = new CountDownLatch(2);
        CountDownLatch unblock = new CountDownLatch(1);
        AtomicInteger inFlight = new AtomicInteger();
        AtomicInteger maxInFlight = new AtomicInteger();
        FilterChain blockingChain = (req, res) -> {
            maxInFlight.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
            entered.countDown();
            try {
                unblock.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            } finally {
                inFlight.decrementAndGet();
            }
        };

        List<Thread> holders = new ArrayList<>();
        List<Throwable> holderFailures = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            Thread holder = new Thread(() -> {
                try {
                    filter.doFilter(request(UTILS_PATH), new MockHttpServletResponse(), blockingChain);
                } catch (Throwable ex) {
                    synchronized (holderFailures) {
                        holderFailures.add(ex);
                    }
                }
            }, "bulkhead-holder-" + i);
            holders.add(holder);
            holder.start();
        }

        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        RequestBulkhead.Snapshot saturated = bulkhead.snapshot();
        assertThat(saturated.active()).isEqualTo(2);
        assertThat(saturated.available()).isZero();

        MvcResult rejected = mockMvc.perform(get(UTILS_PATH))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string("Retry-After", "1"))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("BULKHEAD_FULL"))
                .andExpect(jsonPath("$.requestId").isNotEmpty())
                .andExpect(jsonPath("$.data").doesNotExist())
                .andReturn();

        JsonNode body = objectMapper.readTree(rejected.getResponse().getContentAsString());
        JsonNode details = body.get("details");
        List<String> keys = new ArrayList<>();
        details.fieldNames().forEachRemaining(keys::add);
        // Bounded by construction: only these four keys, and nothing caller-supplied.
        assertThat(keys).containsExactlyInAnyOrder("limit", "active", "waiting", "maxWaitMs");
        assertThat(details.get("limit").asInt()).isEqualTo(2);
        assertThat(details.get("active").asInt()).isEqualTo(2);
        assertThat(details.get("waiting").asInt()).isZero();
        assertThat(details.get("maxWaitMs").asLong()).isZero();

        // The rejected request never reached the chain nor the controller.
        assertThat(probe.calls.get()).isZero();
        assertThat(bulkhead.snapshot().admittedTotal()).isEqualTo(2);
        assertThat(bulkhead.snapshot().rejectedTotal()).isEqualTo(1);

        unblock.countDown();
        for (Thread holder : holders) {
            holder.join(5_000L);
            assertThat(holder.isAlive()).isFalse();
        }
        assertThat(holderFailures).isEmpty();
        assertThat(maxInFlight.get()).isEqualTo(2);
        assertThat(bulkhead.snapshot().active()).isZero();

        // Releasing the permits admits the next request.
        mockMvc.perform(get(UTILS_PATH))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").value("ok"));
        assertThat(probe.calls.get()).isEqualTo(1);
        assertThat(bulkhead.snapshot().admittedTotal()).isEqualTo(3);
        assertThat(bulkhead.snapshot().active()).isZero();
    }

    @Test
    @DisplayName("a downstream RuntimeException releases the permit and the next request is admitted")
    void downstreamRuntimeExceptionReleasesPermitAndNextRequestIsAdmitted() throws Exception {
        BulkheadProperties properties = properties(true, 1, 0L);
        RequestBulkhead bulkhead = new RequestBulkhead(properties);
        RequestBulkheadFilter filter = filter(bulkhead, properties);

        assertThatThrownBy(() -> filter.doFilter(request(UTILS_PATH), new MockHttpServletResponse(),
                ((req, res) -> {
                    throw new IllegalStateException("downstream blew up");
                })))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("downstream blew up");

        RequestBulkhead.Snapshot snapshot = bulkhead.snapshot();
        assertThat(snapshot.active()).isZero();
        assertThat(snapshot.available()).isEqualTo(1);
        assertThat(snapshot.admittedTotal()).isEqualTo(1);
        assertThat(snapshot.rejectedTotal()).isZero();

        AtomicBoolean secondRan = new AtomicBoolean();
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request(UTILS_PATH), response,
                ((req, res) -> secondRan.set(true)));
        assertThat(secondRan).isTrue();
        assertThat(bulkhead.snapshot().active()).isZero();
        assertThat(bulkhead.snapshot().admittedTotal()).isEqualTo(2);
    }

    @Test
    @DisplayName("a normal return releases the permit and a rejected request mutates no admission state")
    void normalReturnReleasesAndRejectionAccounting() throws Exception {
        BulkheadProperties properties = properties(true, 1, 0L);
        RequestBulkhead bulkhead = new RequestBulkhead(properties);
        RequestBulkheadFilter filter = filter(bulkhead, properties);

        AtomicBoolean ran = new AtomicBoolean();
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request(UTILS_PATH), response, ((req, res) -> ran.set(true)));
        assertThat(ran).isTrue();
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(bulkhead.snapshot().active()).isZero();
        assertThat(bulkhead.snapshot().admittedTotal()).isEqualTo(1);

        RequestBulkhead.Permit held = bulkhead.tryAdmit().orElseThrow();
        RequestBulkhead.Snapshot before = bulkhead.snapshot();

        AtomicBoolean rejectedChainRan = new AtomicBoolean();
        MockHttpServletResponse rejected = new MockHttpServletResponse();
        filter.doFilter(request(UTILS_PATH), rejected,
                ((req, res) -> rejectedChainRan.set(true)));

        assertThat(rejectedChainRan).isFalse();
        assertThat(rejected.getStatus()).isEqualTo(429);
        RequestBulkhead.Snapshot after = bulkhead.snapshot();
        assertThat(after.active()).isEqualTo(before.active());
        assertThat(after.admittedTotal()).isEqualTo(before.admittedTotal());
        assertThat(after.rejectedTotal()).isEqualTo(before.rejectedTotal() + 1);

        // A second rejection increments rejectedTotal once more and still admits nothing.
        filter.doFilter(request(UTILS_PATH), new MockHttpServletResponse(),
                ((req, res) -> rejectedChainRan.set(true)));
        assertThat(bulkhead.snapshot().admittedTotal()).isEqualTo(before.admittedTotal());
        assertThat(bulkhead.snapshot().rejectedTotal()).isEqualTo(before.rejectedTotal() + 2);
        held.release();
        assertThat(bulkhead.snapshot().active()).isZero();
    }

    @Test
    @DisplayName("an async request keeps its permit until AsyncContext.complete()")
    void asyncCompletionReleasesPermitExactlyOnce() throws Exception {
        BulkheadProperties properties = properties(true, 1, 0L);
        RequestBulkhead bulkhead = new RequestBulkhead(properties);
        RequestBulkheadFilter filter = filter(bulkhead, properties);

        AsyncMockRequest asyncRequest = new AsyncMockRequest(UTILS_PATH);
        RecordingAsyncContext asyncContext = asyncRequest.asyncContext();
        MockHttpServletResponse asyncResponse = new MockHttpServletResponse();

        filter.doFilter(asyncRequest, asyncResponse, ((req, res) -> {
            ((jakarta.servlet.http.HttpServletRequest) req).startAsync();
            // Returns immediately with the request still suspended.
        }));

        assertThat(asyncResponse.getStatus()).isEqualTo(200);
        assertThat(asyncContext.listenerCount()).isEqualTo(1);
        assertThat(bulkhead.snapshot().active()).isEqualTo(1);
        assertThat(bulkhead.snapshot().available()).isZero();

        // Saturated: the next request is rejected while the async cycle owns the permit.
        MockHttpServletResponse rejected = new MockHttpServletResponse();
        AtomicBoolean secondRan = new AtomicBoolean();
        filter.doFilter(request(UTILS_PATH), rejected, ((req, res) -> secondRan.set(true)));
        assertThat(secondRan).isFalse();
        assertThat(rejected.getStatus()).isEqualTo(429);
        assertThat(bulkhead.snapshot().rejectedTotal()).isEqualTo(1);

        asyncContext.complete();
        assertThat(bulkhead.snapshot().active()).isZero();
        assertThat(bulkhead.snapshot().available()).isEqualTo(1);

        AtomicBoolean thirdRan = new AtomicBoolean();
        filter.doFilter(request(UTILS_PATH), new MockHttpServletResponse(),
                ((req, res) -> thirdRan.set(true)));
        assertThat(thirdRan).isTrue();
        assertThat(bulkhead.snapshot().active()).isZero();
        assertThat(bulkhead.snapshot().admittedTotal()).isEqualTo(2);
    }

    @Test
    @DisplayName("async onError and onTimeout each release the permit exactly once")
    void asyncErrorAndTimeoutReleaseExactlyOnce() throws Exception {
        for (String terminal : List.of("error", "timeout", "complete")) {
            BulkheadProperties properties = properties(true, 1, 0L);
            RequestBulkhead bulkhead = new RequestBulkhead(properties);
            RequestBulkheadFilter filter = filter(bulkhead, properties);

            AsyncMockRequest asyncRequest = new AsyncMockRequest(UTILS_PATH);
            RecordingAsyncContext asyncContext = asyncRequest.asyncContext();
            filter.doFilter(asyncRequest, new MockHttpServletResponse(), ((req, res) -> {
                ((jakarta.servlet.http.HttpServletRequest) req).startAsync();
            }));

            assertThat(bulkhead.snapshot().active()).isEqualTo(1);

            switch (terminal) {
                case "error" -> {
                    asyncContext.fireError();
                    asyncContext.fireError();
                }
                case "timeout" -> {
                    asyncContext.fireTimeout();
                    asyncContext.fireTimeout();
                }
                default -> {
                    asyncContext.complete();
                    asyncContext.complete();
                }
            }

            RequestBulkhead.Snapshot snapshot = bulkhead.snapshot();
            assertThat(snapshot.active()).as("%s releases once", terminal).isZero();
            assertThat(snapshot.available()).as("%s keeps the pool bounded", terminal).isEqualTo(1);
            assertThat(snapshot.admittedTotal()).isEqualTo(1);
            assertThat(snapshot.rejectedTotal()).isZero();
        }
    }

    @Test
    @DisplayName("a listener registration race releases the permit instead of leaking it")
    void asyncRegistrationRaceReleasesPermit() throws Exception {
        BulkheadProperties properties = properties(true, 1, 0L);
        RequestBulkhead bulkhead = new RequestBulkhead(properties);
        RequestBulkheadFilter filter = filter(bulkhead, properties);

        AsyncMockRequest asyncRequest = new AsyncMockRequest(UTILS_PATH) {
            @Override
            public AsyncContext getAsyncContext() {
                throw new IllegalStateException("async cycle already completed");
            }
        };

        filter.doFilter(asyncRequest, new MockHttpServletResponse(), ((req, res) -> {
            ((jakarta.servlet.http.HttpServletRequest) req).startAsync();
        }));

        RequestBulkhead.Snapshot snapshot = bulkhead.snapshot();
        assertThat(snapshot.active()).isZero();
        assertThat(snapshot.available()).isEqualTo(1);
        assertThat(snapshot.admittedTotal()).isEqualTo(1);
    }

    @Test
    @DisplayName("a bounded wait is admitted as soon as a permit is released")
    void waiterIsAdmittedWhenPermitIsReleasedAndInterruptLeavesNoPermit() throws Exception {
        BulkheadProperties properties = properties(true, 1, 5_000L);
        RequestBulkhead bulkhead = new RequestBulkhead(properties);
        RequestBulkheadFilter filter = filter(bulkhead, properties);

        RequestBulkhead.Permit holder = bulkhead.tryAdmit().orElseThrow();

        AtomicBoolean waiterRan = new AtomicBoolean();
        AtomicReference<Throwable> waiterFailure = new AtomicReference<>();
        MockHttpServletResponse waiterResponse = new MockHttpServletResponse();
        Thread waiter = new Thread(() -> {
            try {
                filter.doFilter(request(UTILS_PATH), waiterResponse,
                        ((req, res) -> waiterRan.set(true)));
            } catch (Throwable ex) {
                waiterFailure.set(ex);
            }
        }, "bulkhead-filter-waiter");
        waiter.start();

        awaitTrue("the waiter to queue", () -> bulkhead.snapshot().waiting() == 1);
        Thread.sleep(100L);
        assertThat(waiterRan).isFalse();

        holder.release();
        waiter.join(5_000L);
        assertThat(waiter.isAlive()).isFalse();
        assertThat(waiterFailure.get()).isNull();
        assertThat(waiterRan).isTrue();
        assertThat(waiterResponse.getStatus()).isEqualTo(200);
        assertThat(bulkhead.snapshot().active()).isZero();
        assertThat(bulkhead.snapshot().rejectedTotal()).isZero();
    }

    @Test
    @DisplayName("a short bound rejects the waiter after waiting no longer than configured")
    void shortBoundRejectsWaiter() throws Exception {
        BulkheadProperties properties = properties(true, 1, 200L);
        RequestBulkhead bulkhead = new RequestBulkhead(properties);
        RequestBulkheadFilter filter = filter(bulkhead, properties);

        RequestBulkhead.Permit holder = bulkhead.tryAdmit().orElseThrow();

        AtomicBoolean ran = new AtomicBoolean();
        MockHttpServletResponse response = new MockHttpServletResponse();
        long start = System.nanoTime();
        filter.doFilter(request(UTILS_PATH), response, ((req, res) -> ran.set(true)));
        long elapsedMs = Duration.ofNanos(System.nanoTime() - start).toMillis();

        assertThat(ran).isFalse();
        assertThat(response.getStatus()).isEqualTo(429);
        assertThat(elapsedMs).isGreaterThanOrEqualTo(150L);
        assertThat(elapsedMs).isLessThan(3_000L);
        assertThat(bulkhead.snapshot().rejectedTotal()).isEqualTo(1);
        assertThat(bulkhead.snapshot().admittedTotal()).isEqualTo(1);
        holder.release();
    }

    @Test
    @DisplayName("an interrupted waiter restores the flag, is rejected and leaves active unchanged")
    void interruptedWaiterRestoresFlagAndLeavesActiveUnchanged() throws Exception {
        BulkheadProperties properties = properties(true, 1, 10_000L);
        RequestBulkhead bulkhead = new RequestBulkhead(properties);
        RequestBulkheadFilter filter = filter(bulkhead, properties);

        RequestBulkhead.Permit holder = bulkhead.tryAdmit().orElseThrow();

        AtomicBoolean ran = new AtomicBoolean();
        AtomicBoolean interruptFlag = new AtomicBoolean();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        AtomicReference<MockHttpServletResponse> responses = new AtomicReference<>();
        Thread waiter = new Thread(() -> {
            try {
                MockHttpServletResponse response = new MockHttpServletResponse();
                responses.set(response);
                filter.doFilter(request(UTILS_PATH), response, ((req, res) -> ran.set(true)));
                interruptFlag.set(Thread.currentThread().isInterrupted());
            } catch (Throwable ex) {
                failure.set(ex);
            }
        }, "bulkhead-filter-interrupted-waiter");
        waiter.start();

        awaitTrue("the waiter to queue", () -> bulkhead.snapshot().waiting() == 1);
        waiter.interrupt();
        waiter.join(5_000L);

        assertThat(waiter.isAlive()).isFalse();
        assertThat(failure.get()).isNull();
        assertThat(ran).isFalse();
        assertThat(interruptFlag).isTrue();
        assertThat(responses.get().getStatus()).isEqualTo(429);
        RequestBulkhead.Snapshot snapshot = bulkhead.snapshot();
        assertThat(snapshot.active()).isEqualTo(1);
        assertThat(snapshot.available()).isZero();
        assertThat(snapshot.waiting()).isZero();
        assertThat(snapshot.admittedTotal()).isEqualTo(1);
        assertThat(snapshot.rejectedTotal()).isEqualTo(1);

        holder.release();
        assertThat(bulkhead.snapshot().active()).isZero();
    }

    @Test
    @DisplayName("a disabled bulkhead passes every request without touching the counters")
    void disabledBulkheadPassesEveryRequest() throws Exception {
        BulkheadProperties properties = properties(false, 1, 0L);
        RequestBulkhead bulkhead = new RequestBulkhead(properties);
        RequestBulkheadFilter filter = filter(bulkhead, properties);

        for (int i = 0; i < 3; i++) {
            AtomicBoolean ran = new AtomicBoolean();
            filter.doFilter(request(UTILS_PATH), new MockHttpServletResponse(),
                    ((req, res) -> ran.set(true)));
            assertThat(ran).isTrue();
        }

        RequestBulkhead.Snapshot snapshot = bulkhead.snapshot();
        assertThat(snapshot.enabled()).isFalse();
        assertThat(snapshot.active()).isZero();
        assertThat(snapshot.admittedTotal()).isZero();
        assertThat(snapshot.rejectedTotal()).isZero();
    }

    @Test
    @DisplayName("actuator, docs and the bulkhead status path are not gated")
    void shouldNotFilterExcludedPaths() throws Exception {
        BulkheadProperties properties = properties(true, 1, 0L);
        RequestBulkhead bulkhead = new RequestBulkhead(properties);
        RequestBulkheadFilter filter = filter(bulkhead, properties);
        RequestBulkhead.Permit held = bulkhead.tryAdmit().orElseThrow();

        for (String path : List.of("/actuator/health", "/v3/api-docs/swagger-config",
                "/swagger-ui/index.html", "/api/v1/utils/bulkhead/status")) {
            AtomicBoolean ran = new AtomicBoolean();
            MockHttpServletResponse response = new MockHttpServletResponse();
            filter.doFilter(request(path), response, ((req, res) -> ran.set(true)));
            assertThat(ran).as("path %s is not gated", path).isTrue();
            assertThat(response.getStatus()).as("path %s is not rejected", path).isEqualTo(200);
        }

        assertThat(bulkhead.snapshot().active()).isEqualTo(1);
        assertThat(bulkhead.snapshot().rejectedTotal()).isZero();
        held.release();
    }

    // ---- quarantine admission path (REQ-04 / DOD-02) -------------------------------------------

    private static BulkheadProperties quarantineProperties(long maxWaitMs) {
        return new BulkheadProperties(true, 1, maxWaitMs, true, true, 1, 30_000L, 16, 8);
    }

    private static MockHttpServletRequest clientRequest(String clientIp) {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", UTILS_PATH);
        request.setRemoteAddr(clientIp);
        return request;
    }

    @Test
    @DisplayName("a quarantined client gets 429 BULKHEAD_CLIENT_QUARANTINED with a Retry-After and no chain call")
    void quarantinedClientGetsClientQuarantinedWithoutReachingTheChain() throws Exception {
        BulkheadProperties properties = quarantineProperties(20L);
        RequestBulkhead bulkhead = new RequestBulkhead(properties);
        RequestBulkheadFilter filter = filter(bulkhead, properties);
        String clientKey = "198.51.100.23";
        RequestBulkhead.Permit holder = bulkhead.tryAdmit("holder-client").orElseThrow();

        // First attempt: the client enters the wait lane, loses the bounded wait and is counted.
        AtomicBoolean firstRan = new AtomicBoolean();
        MockHttpServletResponse first = new MockHttpServletResponse();
        filter.doFilter(clientRequest(clientKey), first, (req, res) -> firstRan.set(true));

        assertThat(firstRan).as("the timed-out attempt never reaches the chain").isFalse();
        assertThat(first.getStatus()).isEqualTo(429);
        JsonNode firstBody = objectMapper.readTree(first.getContentAsString());
        assertThat(firstBody.get("error").asText()).isEqualTo("BULKHEAD_FULL");
        assertThat(bulkhead.quarantineListing().entries())
                .as("one lost bounded wait at threshold 1 opens the quarantine")
                .hasSize(1);

        // Second attempt: fast-fail before any lane insert or permit consumption.
        AtomicBoolean secondRan = new AtomicBoolean();
        MockHttpServletResponse second = new MockHttpServletResponse();
        filter.doFilter(clientRequest(clientKey), second, (req, res) -> secondRan.set(true));

        assertThat(secondRan).isFalse();
        assertThat(second.getStatus()).isEqualTo(429);
        JsonNode secondBody = objectMapper.readTree(second.getContentAsString());
        assertThat(secondBody.get("error").asText()).isEqualTo("BULKHEAD_CLIENT_QUARANTINED");
        assertThat(secondBody.get("details").fieldNames())
                .toIterable()
                .containsExactlyInAnyOrder("quarantineId", "retryAfterSeconds", "threshold");
        assertThat(secondBody.get("details").get("retryAfterSeconds").asInt())
                .isGreaterThanOrEqualTo(1);
        assertThat(secondBody.get("details").get("threshold").asInt()).isEqualTo(1);
        assertThat(second.getHeader("Retry-After")).isNotNull();
        assertThat(Long.parseLong(second.getHeader("Retry-After"))).isGreaterThanOrEqualTo(1L);

        RequestBulkhead.Snapshot snapshot = bulkhead.snapshot();
        assertThat(snapshot.waiting()).as("a quarantined attempt inserts no lane").isZero();
        assertThat(snapshot.waitingClients()).isZero();
        assertThat(snapshot.active()).as("no permit is consumed").isEqualTo(1);
        assertThat(snapshot.admittedTotal()).as("only the holder was admitted").isEqualTo(1);

        holder.release();
        assertThat(bulkhead.snapshot().active()).isZero();
    }

    @Test
    @DisplayName("the quarantine list and reset routes stay reachable while saturated and quarantined")
    void quarantineRoutesStayReachableWhileSaturated() throws Exception {
        BulkheadProperties properties = quarantineProperties(25L);
        RequestBulkhead bulkhead = new RequestBulkhead(properties);
        RequestBulkheadFilter filter = filter(bulkhead, properties);
        ProbeController probe = new ProbeController();

        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(probe,
                        new BulkheadStatusController(bulkhead))
                .addFilters(new RequestIdFilter(), filter)
                .build();

        RequestBulkhead.Permit holder = bulkhead.tryAdmit("holder-client").orElseThrow();
        String clientKey = "203.0.113.9";
        assertThat(bulkhead.tryAdmit(clientKey)).isEmpty();

        assertThat(bulkhead.snapshot().quarantinedClients())
                .as("the client that lost its bounded wait is quarantined").isEqualTo(1);
        String quarantineId = bulkhead.quarantineListing().entries().get(0).quarantineId();

        MvcResult listing = mockMvc.perform(get("/api/v1/utils/bulkhead/quarantine"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode listBody = objectMapper.readTree(listing.getResponse().getContentAsString());
        assertThat(listBody.get("data").get("entries").get(0).get("quarantineId").asText())
                .isEqualTo(quarantineId);
        assertThat(listBody.get("data").get("entries").get(0).get("state").asText())
                .isEqualTo("OPEN");

        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .post("/api/v1/utils/bulkhead/quarantine/" + quarantineId + "/reset")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedState\":\"OPEN\",\"expectedConsecutiveFailures\":1}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.state").value("CLOSED"))
                .andExpect(jsonPath("$.data.operatorResetCount").value(1));

        assertThat(bulkhead.quarantineListing().entries()).isEmpty();
        assertThat(bulkhead.snapshot().quarantinedClients()).isZero();
        assertThat(probe.calls.get()).as("no probe request reached the controller").isZero();
        holder.release();
    }

    @RestController
    static class ProbeController {

        private final AtomicInteger calls = new AtomicInteger();

        @GetMapping(UTILS_PATH)
        public ApiResponse<String> probe() {
            calls.incrementAndGet();
            return ApiResponse.success("ok");
        }
    }

    // ---- per-client fair admission wiring -------------------------------------------------------

    @Test
    @DisplayName("the filter admits under the key ClientKeyResolver resolves and releases async permits once")
    void filterPassesResolvedClientKeyAndReleasesAsyncPermitOnce() throws Exception {
        RateLimitProperties trusted = rateLimit(true);
        BulkheadProperties properties = properties(true, 1, 5_000L);
        RequestBulkhead bulkhead = new RequestBulkhead(properties);
        RequestBulkheadFilter filter = filter(bulkhead, properties, trusted);

        String resolvedKey = ClientKeyResolver.resolve(forwarded(UTILS_PATH, "203.0.113.5"), trusted);
        assertThat(resolvedKey).isEqualTo("203.0.113.5");
        RequestBulkhead.Permit holder = bulkhead.tryAdmit(resolvedKey).orElseThrow();

        AtomicBoolean firstRan = new AtomicBoolean();
        AtomicBoolean secondRan = new AtomicBoolean();
        CountDownLatch queued = new CountDownLatch(2);
        startFilterRun(filter, "203.0.113.5", firstRan, queued);
        startFilterRun(filter, "203.0.113.5", secondRan, queued);
        awaitTrue("both requests to queue", () -> bulkhead.snapshot().waiting() == 2);
        assertThat(bulkhead.snapshot().waitingClients())
                .as("one request, one lane, whatever the depth").isEqualTo(1);

        holder.release();
        assertThat(queued.await(10, TimeUnit.SECONDS)).isTrue();

        assertThat(firstRan).isTrue();
        assertThat(secondRan).isTrue();
        RequestBulkhead.Snapshot drained = bulkhead.snapshot();
        assertThat(drained.active()).isZero();
        assertThat(drained.waiting()).isZero();
        assertThat(drained.waitingClients()).isZero();
        assertThat(drained.admittedTotal()).isEqualTo(3);
        assertThat(drained.rejectedTotal()).isZero();

        BulkheadProperties asyncProperties = properties(true, 1, 5_000L);
        RequestBulkhead asyncBulkhead = new RequestBulkhead(asyncProperties);
        RequestBulkheadFilter asyncFilter = filter(asyncBulkhead, asyncProperties, trusted);
        AsyncMockRequest asyncRequest = new AsyncMockRequest(UTILS_PATH);
        RecordingAsyncContext asyncContext = asyncRequest.asyncContext();

        asyncFilter.doFilter(asyncRequest, new MockHttpServletResponse(),
                (req, res) -> ((jakarta.servlet.http.HttpServletRequest) req).startAsync());
        assertThat(asyncBulkhead.snapshot().active()).isEqualTo(1);

        AtomicBoolean asyncQueuedRan = new AtomicBoolean();
        CountDownLatch asyncQueued = new CountDownLatch(1);
        startFilterRun(asyncFilter, "203.0.113.5", asyncQueuedRan, asyncQueued);
        awaitTrue("the async waiter to queue", () -> asyncBulkhead.snapshot().waiting() == 1);

        asyncContext.complete();
        assertThat(asyncQueued.await(10, TimeUnit.SECONDS)).isTrue();
        RequestBulkhead.Snapshot afterAsync = asyncBulkhead.snapshot();
        assertThat(afterAsync.active()).isZero();
        assertThat(afterAsync.admittedTotal()).isEqualTo(2);
        assertThat(afterAsync.waitingClients()).isZero();

        asyncContext.complete();
        assertThat(asyncBulkhead.snapshot().admittedTotal()).as("one permit, one release").isEqualTo(2);
        assertThat(asyncBulkhead.snapshot().active()).isZero();

        // The normalized key the resolver publishes for a request without a usable address must be
        // the key the filter admits under: holding UNKNOWN_CLIENT suffices to refuse that request.
        BulkheadProperties unknownProperties = properties(true, 1, 0L);
        RequestBulkhead unknownBulkhead = new RequestBulkhead(unknownProperties);
        RequestBulkheadFilter unknownFilter = filter(unknownBulkhead, unknownProperties);
        RequestBulkhead.Permit unknownHolder =
                unknownBulkhead.tryAdmit(ClientKeyResolver.UNKNOWN_CLIENT).orElseThrow();
        MockHttpServletRequest keyless = request(UTILS_PATH);
        keyless.setRemoteAddr("");
        AtomicBoolean keylessRan = new AtomicBoolean();
        MockHttpServletResponse keylessResponse = new MockHttpServletResponse();
        unknownFilter.doFilter(keyless, keylessResponse, (req, res) -> keylessRan.set(true));
        assertThat(keylessRan).as("the same key is already held, so the request is refused").isFalse();
        assertThat(keylessResponse.getStatus()).isEqualTo(429);
        assertThat(unknownBulkhead.snapshot().rejectedTotal()).isEqualTo(1);
        unknownHolder.release();

        // A resolver throw must fail open like every other bulkhead failure: the request still runs,
        // never reaches the rejection path, and leaves no counter or lane behind.
        BulkheadProperties unreadableProperties = properties(true, 1, 0L);
        RequestBulkhead unreadableBulkhead = new RequestBulkhead(unreadableProperties);
        RequestBulkhead.Permit unreadableHolder = unreadableBulkhead.tryAdmit().orElseThrow();
        RequestBulkheadFilter unreadableFilter = filter(unreadableBulkhead, unreadableProperties);
        AtomicBoolean unreadableRan = new AtomicBoolean();
        MockHttpServletResponse unreadableResponse = new MockHttpServletResponse();
        unreadableFilter.doFilter(unreadableRequest(), unreadableResponse,
                (req, res) -> unreadableRan.set(true));
        assertThat(unreadableRan).as("a throwing resolver must not fail the request").isTrue();
        assertThat(unreadableResponse.getStatus()).isEqualTo(200);
        RequestBulkhead.Snapshot afterUnreadable = unreadableBulkhead.snapshot();
        assertThat(afterUnreadable.active()).isEqualTo(1);
        assertThat(afterUnreadable.admittedTotal()).isEqualTo(1);
        assertThat(afterUnreadable.rejectedTotal()).isZero();
        assertThat(afterUnreadable.waitingClients()).isZero();
        unreadableHolder.release();
    }

    /** A request whose client identity cannot be resolved: the resolver itself throws. */
    private static MockHttpServletRequest unreadableRequest() {
        return new MockHttpServletRequest("GET", UTILS_PATH) {
            @Override
            public String getRemoteAddr() {
                throw new IllegalStateException("remote address unavailable");
            }
        };
    }

    private static void startFilterRun(RequestBulkheadFilter filter, String clientIp, AtomicBoolean ran,
                                       CountDownLatch done) {
        Thread thread = new Thread(() -> {
            try {
                filter.doFilter(forwardedFor(clientIp), new MockHttpServletResponse(),
                        (req, res) -> ran.set(true));
            } catch (Exception ex) {
                throw new IllegalStateException("the filter run failed", ex);
            } finally {
                done.countDown();
            }
        }, "bulkhead-filter-run");
        thread.start();
    }

    private static MockHttpServletRequest forwardedFor(String clientIp) {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", UTILS_PATH);
        request.addHeader("X-Forwarded-For", clientIp);
        return request;
    }

    @Test
    @DisplayName("the status path stays exempt and a failing selector still fails open")
    void statusPathIsExemptAndSelectorFailureFailsOpen() throws Exception {
        RateLimitProperties trusted = rateLimit(true);
        BulkheadProperties saturatedProperties = properties(true, 1, 0L);
        RequestBulkhead saturated = new RequestBulkhead(saturatedProperties);
        RequestBulkheadFilter saturatedFilter = filter(saturated, saturatedProperties, trusted);
        RequestBulkhead.Permit only = saturated.tryAdmit("198.51.100.7").orElseThrow();

        AtomicBoolean statusRan = new AtomicBoolean();
        MockHttpServletResponse statusResponse = new MockHttpServletResponse();
        saturatedFilter.doFilter(request("/api/v1/utils/bulkhead/status"), statusResponse,
                (req, res) -> statusRan.set(true));

        assertThat(statusRan)
                .as("the exempt status call is never admitted, so it never queues or counts")
                .isTrue();
        assertThat(statusResponse.getStatus()).isEqualTo(200);
        assertThat(saturated.snapshot().admittedTotal()).isEqualTo(1);
        assertThat(saturated.snapshot().rejectedTotal()).isZero();
        assertThat(saturated.snapshot().waiting()).isZero();
        assertThat(saturated.snapshot().waitingClients())
                .as("the status call never inserts a lane").isZero();
        only.release();
        assertThat(saturated.snapshot().active()).isZero();

        BulkheadProperties explodingProperties = properties(true, 2, 0L);
        RequestBulkhead exploding = new RequestBulkhead(explodingProperties) {
            @Override
            public RequestBulkhead.Admission admit(String clientKey) {
                throw new IllegalStateException("selector exploded");
            }
        };
        RequestBulkheadFilter explodingFilter = filter(exploding, explodingProperties, trusted);
        AtomicBoolean failOpenRan = new AtomicBoolean();
        MockHttpServletResponse failOpenResponse = new MockHttpServletResponse();
        explodingFilter.doFilter(forwarded(UTILS_PATH, "198.51.100.7"), failOpenResponse,
                (req, res) -> failOpenRan.set(true));

        assertThat(failOpenRan).as("a bulkhead failure must not fail the request").isTrue();
        assertThat(failOpenResponse.getStatus()).isEqualTo(200);
        assertThat(exploding.snapshot().admittedTotal()).isZero();
        assertThat(exploding.snapshot().rejectedTotal()).isZero();
        assertThat(exploding.snapshot().waitingClients()).isZero();
    }

    private static final String CAPPED_CLIENT = "198.51.100.23";

    private static BulkheadProperties cappedProperties(int maxConcurrent, int maxConcurrentPerClient) {
        return new BulkheadProperties(true, maxConcurrent, 0L, true, true, 3, 30_000L, 1_024, 128,
                maxConcurrentPerClient);
    }

    private static MockHttpServletRequest cappedRequest() {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", UTILS_PATH);
        request.setRemoteAddr(CAPPED_CLIENT);
        return request;
    }

    @Test
    @DisplayName("async complete/error/timeout release the capped client's count once so its next "
            + "request is admitted only after the permit actually releases, and a listener-"
            + "registration race releases it exactly once too")
    void asyncReleasePathsDecrementPerClientCountExactlyOnce() throws Exception {
        for (String terminal : List.of("complete", "error", "timeout")) {
            BulkheadProperties properties = cappedProperties(4, 1);
            RequestBulkhead bulkhead = new RequestBulkhead(properties);
            RequestBulkheadFilter filter = filter(bulkhead, properties);

            AsyncMockRequest asyncRequest = new AsyncMockRequest(UTILS_PATH);
            asyncRequest.setRemoteAddr(CAPPED_CLIENT);
            RecordingAsyncContext asyncContext = asyncRequest.asyncContext();
            filter.doFilter(asyncRequest, new MockHttpServletResponse(), (req, res) -> {
                ((jakarta.servlet.http.HttpServletRequest) req).startAsync();
            });

            assertThat(bulkhead.snapshot().active()).as("%s: permit held by the async cycle", terminal)
                    .isEqualTo(1);
            assertThat(bulkhead.clientActiveCounts()).containsOnlyKeys(CAPPED_CLIENT)
                    .containsEntry(CAPPED_CLIENT, 1);

            // While the async cycle owns the only permit for this client, the cap refuses the next one.
            AtomicBoolean whileHeld = new AtomicBoolean();
            MockHttpServletResponse refused = new MockHttpServletResponse();
            filter.doFilter(cappedRequest(), refused, (req, res) -> whileHeld.set(true));
            assertThat(whileHeld).as("%s: capped client refused while its permit is held", terminal)
                    .isFalse();
            assertThat(refused.getStatus()).isEqualTo(429);
            assertThat(bulkhead.clientActiveCounts()).containsEntry(CAPPED_CLIENT, 1);

            Runnable fire = switch (terminal) {
                case "error" -> asyncContext::fireError;
                case "timeout" -> asyncContext::fireTimeout;
                default -> asyncContext::complete;
            };
            fire.run();
            assertThat(bulkhead.snapshot().active()).as("%s releases the permit", terminal).isZero();
            assertThat(bulkhead.clientActiveCounts())
                    .as("%s decrements the client count to zero and keeps no zero entry", terminal)
                    .isEmpty();

            // A repeated terminal event must not push the count below zero or leak a permit.
            fire.run();
            assertThat(bulkhead.snapshot().active()).isZero();
            assertThat(bulkhead.clientActiveCounts()).isEmpty();
            assertThat(bulkhead.snapshot().available()).isEqualTo(4);

            // Now the capped client's next request is admitted, and its synchronous release returns
            // the count to zero.
            AtomicBoolean afterRelease = new AtomicBoolean();
            filter.doFilter(cappedRequest(), new MockHttpServletResponse(),
                    (req, res) -> afterRelease.set(true));
            assertThat(afterRelease).as("%s: next request admitted after the release", terminal).isTrue();
            assertThat(bulkhead.snapshot().active()).isZero();
            assertThat(bulkhead.clientActiveCounts()).isEmpty();
        }

        // A listener-registration race must release the capped client's count exactly once as well.
        BulkheadProperties raceProperties = cappedProperties(4, 1);
        RequestBulkhead raceBulkhead = new RequestBulkhead(raceProperties);
        RequestBulkheadFilter raceFilter = filter(raceBulkhead, raceProperties);
        for (int attempt = 0; attempt < 2; attempt++) {
            AsyncMockRequest racing = new AsyncMockRequest(UTILS_PATH) {
                @Override
                public AsyncContext getAsyncContext() {
                    throw new IllegalStateException("async cycle already completed");
                }
            };
            racing.setRemoteAddr(CAPPED_CLIENT);

            raceFilter.doFilter(racing, new MockHttpServletResponse(), (req, res) -> {
                ((jakarta.servlet.http.HttpServletRequest) req).startAsync();
            });

            assertThat(raceBulkhead.snapshot().active()).as("attempt %s leaked no permit", attempt)
                    .isZero();
            assertThat(raceBulkhead.clientActiveCounts())
                    .as("attempt %s released the client count exactly once", attempt).isEmpty();
            assertThat(raceBulkhead.snapshot().available()).isEqualTo(4);
        }

        // Because the raced permit released, the cap does not refuse this client's next request.
        AtomicBoolean afterRace = new AtomicBoolean();
        raceFilter.doFilter(cappedRequest(), new MockHttpServletResponse(),
                (req, res) -> afterRace.set(true));
        assertThat(afterRace).isTrue();
        assertThat(raceBulkhead.snapshot().active()).isZero();
        assertThat(raceBulkhead.clientActiveCounts()).isEmpty();
        assertThat(raceBulkhead.snapshot().admittedTotal()).isEqualTo(3);
        assertThat(raceBulkhead.snapshot().rejectedTotal()).isZero();
    }
}
