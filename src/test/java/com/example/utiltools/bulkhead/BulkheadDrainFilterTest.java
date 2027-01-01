package com.example.utiltools.bulkhead;

import java.io.ByteArrayInputStream;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import com.example.utiltools.common.ApiResponse;
import com.example.utiltools.common.RequestBodyLimitFilter;
import com.example.utiltools.common.RequestBodyLimitProperties;
import com.example.utiltools.common.RequestIdFilter;
import com.example.utiltools.ratelimit.RateLimitCostProperties;
import com.example.utiltools.ratelimit.RateLimitFilter;
import com.example.utiltools.ratelimit.RateLimitProperties;
import com.example.utiltools.ratelimit.RouteCostResolver;
import com.example.utiltools.ratelimit.SlidingWindowRateLimiter;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.FilterChain;
import jakarta.servlet.http.HttpServletRequest;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Filter-level contract for the drain refusal and the drain control plane (REQ-05, REQ-06).
 *
 * <p>The chain under test is production-ordered: request id, rate limit, bulkhead, body limit,
 * controller. A draining refusal must come from the bulkhead filter alone — before the controller and
 * before the body-limit filter — while the three drain control routes must stay reachable through the
 * same chain and stay rate limited.</p>
 */
@DisplayName("RequestBulkheadFilter drain refusal and control plane")
class BulkheadDrainFilterTest {

    private static final String UTILS_PATH = "/api/v1/utils/json/probe";
    private static final String DRAIN_PATH = "/api/v1/utils/bulkhead/drain";
    private static final String SUSPEND_PATH = DRAIN_PATH + "/suspend";
    private static final String RESUME_PATH = DRAIN_PATH + "/resume";
    private static final String STATUS_PATH = "/api/v1/utils/bulkhead/status";
    private static final String QUARANTINE_PATH = "/api/v1/utils/bulkhead/quarantine";
    private static final int LIMIT = 32;
    private static final Instant BASE = Instant.parse("2026-01-01T00:00:00Z");

    private final ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());

    private static BulkheadProperties properties(boolean enabled, int maxConcurrent, long maxWaitMs) {
        return new BulkheadProperties(enabled, maxConcurrent, maxWaitMs);
    }

    private static RateLimitProperties rateLimit(int requestsPerWindow) {
        return new RateLimitProperties(true, requestsPerWindow, 60_000L, 30_000L, 1_000, false);
    }

    private static RouteCostResolver costResolver() {
        return new RouteCostResolver(new RateLimitCostProperties(1, 5, 3, 2));
    }

    private RequestBulkheadFilter filter(RequestBulkhead bulkhead, BulkheadProperties properties) {
        return new RequestBulkheadFilter(bulkhead, properties, rateLimit(60), objectMapper);
    }

    private static byte[] body(int length, char fill) {
        byte[] bytes = new byte[length];
        Arrays.fill(bytes, (byte) fill);
        return bytes;
    }

    // ---- the 503 drain refusal ------------------------------------------------------------------

    @Test
    @DisplayName("a draining refusal is 503 BULKHEAD_DRAINING with bounded details and no Retry-After")
    void drainRefusalIs503WithBoundedDetailsAndNoRetryAfter() throws Exception {
        BulkheadProperties properties = properties(true, 2, 0L);
        RequestBulkhead bulkhead = new RequestBulkhead(properties);
        RequestBulkheadFilter filter = filter(bulkhead, properties);

        // One permit is held so the details still show live accounting while the gate is closed.
        RequestBulkhead.Permit held = bulkhead.tryAdmit("client-A").orElseThrow();
        BulkheadDrainGateResponse gate = bulkhead.suspendDrain("operator fence 42");

        MockHttpServletRequest request = new MockHttpServletRequest("GET", UTILS_PATH);
        request.setRemoteAddr("203.0.113.9");
        request.addHeader("X-Forwarded-For", "203.0.113.9");
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicBoolean ran = new AtomicBoolean();
        filter.doFilter(request, response, (req, res) -> ran.set(true));

        assertThat(ran).as("a draining request must never reach the chain").isFalse();
        assertThat(response.getStatus()).isEqualTo(503);
        assertThat(response.getHeader("Retry-After"))
                .as("a drain is an operator decision, not capacity: no Retry-After")
                .isNull();

        String raw = response.getContentAsString();
        JsonNode envelope = objectMapper.readTree(raw);
        assertThat(envelope.get("success").asBoolean()).isFalse();
        assertThat(envelope.get("error").asText()).isEqualTo(RequestBulkhead.BULKHEAD_DRAINING);
        assertThat(envelope.has("data")).as("a refusal carries no data payload").isFalse();

        List<String> fields = new ArrayList<>();
        envelope.get("details").fieldNames().forEachRemaining(fields::add);
        assertThat(fields).containsExactly("active", "maxConcurrent");
        assertThat(envelope.get("details").get("active").asInt()).isEqualTo(1);
        assertThat(envelope.get("details").get("maxConcurrent").asInt()).isEqualTo(2);

        // No caller data, no path, no operator free text and no token in the refusal body.
        assertThat(raw).doesNotContain("203.0.113.9");
        assertThat(raw).doesNotContain(UTILS_PATH);
        assertThat(raw).doesNotContain("operator fence 42");
        assertThat(raw).doesNotContain(gate.drainId());

        held.release();
    }

    @Test
    @DisplayName("while draining, the refusal bypasses the controller and the body-limit filter")
    void drainRefusalBypassesControllerAndBodyLimitFilter() throws Exception {
        BulkheadProperties properties = properties(true, 2, 0L);
        RequestBulkhead bulkhead = new RequestBulkhead(properties);
        bulkhead.suspendDrain("body limit bypass");

        RateLimitProperties rateLimitProperties = rateLimit(60);
        RequestIdFilter requestIdFilter = new RequestIdFilter();
        RateLimitFilter rateLimitFilter = new RateLimitFilter(
                new SlidingWindowRateLimiter(rateLimitProperties, Clock.fixed(BASE, ZoneOffset.UTC)),
                rateLimitProperties, costResolver(), objectMapper);
        RequestBulkheadFilter bulkheadFilter =
                new RequestBulkheadFilter(bulkhead, properties, rateLimitProperties, objectMapper);
        RequestBodyLimitFilter bodyFilter =
                new RequestBodyLimitFilter(new RequestBodyLimitProperties(LIMIT), objectMapper);
        ProbeController probe = new ProbeController();

        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(probe)
                .setControllerAdvice(new com.example.utiltools.common.GlobalExceptionHandler())
                .addFilters(requestIdFilter, rateLimitFilter, bulkheadFilter, bodyFilter)
                .build();

        // An oversized body would be a 413 if the body-limit filter were reached.
        mockMvc.perform(post(UTILS_PATH)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(LIMIT * 4, 'a')))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value(RequestBulkhead.BULKHEAD_DRAINING))
                .andExpect(jsonPath("$.details.active").value(0))
                .andExpect(jsonPath("$.details.maxConcurrent").value(2));
        assertThat(probe.calls()).isZero();

        // Same chain over a raw request: not one body byte is read while the gate is closed.
        CountingRequest counting = new CountingRequest(UTILS_PATH, body(LIMIT * 4, 'a'), LIMIT * 4L);
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain probeChain = (req, res) -> probe.probe();
        FilterChain bodyChain = (req, res) -> bodyFilter.doFilter(req, res, probeChain);
        FilterChain admittedChain = (req, res) -> bulkheadFilter.doFilter(req, res, bodyChain);
        FilterChain limitedChain = (req, res) -> rateLimitFilter.doFilter(req, res, admittedChain);
        requestIdFilter.doFilter(counting, response, limitedChain);
        assertThat(response.getStatus()).isEqualTo(503);
        assertThat(counting.bytesRead())
                .as("a draining refusal must not read the request body")
                .isZero();
        assertThat(probe.calls()).isZero();
    }

    @Test
    @DisplayName("the drain control routes and their subpaths are exempt from bulkhead admission")
    void drainControlPathsAreExemptFromAdmission() {
        BulkheadProperties properties = properties(true, 1, 0L);
        RequestBulkheadFilter filter = filter(new RequestBulkhead(properties), properties);

        for (String path : List.of(DRAIN_PATH, DRAIN_PATH + "/", SUSPEND_PATH, RESUME_PATH,
                DRAIN_PATH + "/anything", STATUS_PATH, QUARANTINE_PATH)) {
            assertThat(filter.shouldNotFilter(new MockHttpServletRequest("GET", path)))
                    .as("%s must be exempt from bulkhead admission", path)
                    .isTrue();
        }
        for (String path : List.of(UTILS_PATH, "/api/v1/utils/bulkhead", "/api/v1/utils/bulkhead/drainx",
                "/api/v1/utils/json/formatted")) {
            assertThat(filter.shouldNotFilter(new MockHttpServletRequest("GET", path)))
                    .as("%s must still be admitted through the bulkhead", path)
                    .isFalse();
        }
    }

    @Test
    @DisplayName("the drain routes stay reachable while draining and still answer 429 when limited")
    void drainRoutesStayReachableWhileDrainingAndStayRateLimited() throws Exception {
        BulkheadProperties properties = properties(true, 1, 0L);
        RequestBulkhead bulkhead = new RequestBulkhead(properties);
        RateLimitProperties rateLimitProperties = rateLimit(60);
        RequestIdFilter requestIdFilter = new RequestIdFilter();
        RateLimitFilter rateLimitFilter = new RateLimitFilter(
                new SlidingWindowRateLimiter(rateLimitProperties, Clock.fixed(BASE, ZoneOffset.UTC)),
                rateLimitProperties, costResolver(), objectMapper);
        RequestBulkheadFilter bulkheadFilter =
                new RequestBulkheadFilter(bulkhead, properties, rateLimitProperties, objectMapper);
        BulkheadStatusController controller = new BulkheadStatusController(bulkhead);

        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new com.example.utiltools.common.GlobalExceptionHandler())
                .addFilters(requestIdFilter, rateLimitFilter, bulkheadFilter)
                .build();

        // With a permit held, the operator can still close, read and reopen the gate.
        RequestBulkhead.Permit held = bulkhead.tryAdmit("client-A").orElseThrow();
        mockMvc.perform(post(SUSPEND_PATH)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"gate reachable while full\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.draining").value(true));
        mockMvc.perform(get(DRAIN_PATH))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.draining").value(true));
        String drainId = bulkhead.drainGate().drainId();
        mockMvc.perform(post(RESUME_PATH)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"drainId\":\"" + drainId + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.draining").value(false));
        held.release();

        // A drain route is still behind RateLimitFilter: budget 2, so the third call is 429.
        RateLimitProperties limitedProperties = rateLimit(2);
        RateLimitFilter limitedFilter = new RateLimitFilter(
                new SlidingWindowRateLimiter(limitedProperties,
                        Clock.fixed(BASE, ZoneOffset.UTC)),
                limitedProperties, costResolver(), objectMapper);
        RequestBulkhead limitedBulkhead = new RequestBulkhead(properties);
        limitedBulkhead.suspendDrain("rate limit still applies");
        MockMvc limitedMvc = MockMvcBuilders.standaloneSetup(
                        new BulkheadStatusController(limitedBulkhead))
                .setControllerAdvice(new com.example.utiltools.common.GlobalExceptionHandler())
                .addFilters(new RequestIdFilter(), limitedFilter, bulkheadFilter)
                .build();

        limitedMvc.perform(get(DRAIN_PATH)).andExpect(status().isOk());
        limitedMvc.perform(get(DRAIN_PATH)).andExpect(status().isOk());
        limitedMvc.perform(get(DRAIN_PATH))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value(SlidingWindowRateLimiter.RATE_LIMITED));
    }

    // ---- async permit lifetime across a drain ---------------------------------------------------

    @Test
    @DisplayName("an async permit stays active through suspend and is released exactly once")
    void asyncPermitSurvivesSuspendAndIsReleasedExactlyOnce() throws Exception {
        BulkheadProperties properties = properties(true, 1, 5_000L);
        RequestBulkhead bulkhead = new RequestBulkhead(properties);
        RequestBulkheadFilter filter = filter(bulkhead, properties);

        AsyncMockRequest asyncRequest = new AsyncMockRequest(UTILS_PATH);
        RecordingAsyncContext asyncContext = asyncRequest.asyncContext();
        filter.doFilter(asyncRequest, new MockHttpServletResponse(), (req, res) ->
                ((HttpServletRequest) req).startAsync());

        assertThat(bulkhead.snapshot().active()).isEqualTo(1);
        assertThat(asyncContext.listenerCount()).isEqualTo(1);

        // Suspend while the async cycle owns the only permit: the permit is untouched.
        BulkheadDrainGateResponse gate = bulkhead.suspendDrain("async drain");
        RequestBulkhead.Snapshot draining = bulkhead.snapshot();
        assertThat(draining.draining()).isTrue();
        assertThat(draining.active())
                .as("a permit granted before the suspend stays valid")
                .isEqualTo(1);
        assertThat(draining.available()).isZero();
        assertThat(draining.admittedTotal()).isEqualTo(1);

        // Completing the async cycle releases exactly once and admits nothing while draining.
        asyncContext.complete();
        RequestBulkhead.Snapshot completed = bulkhead.snapshot();
        assertThat(completed.active()).isZero();
        assertThat(completed.available()).isEqualTo(1);
        assertThat(completed.admittedTotal())
                .as("a release while draining must not be turned into a new grant")
                .isEqualTo(1);
        assertThat(completed.waiting()).isZero();
        assertThat(completed.draining()).isTrue();

        // A duplicate completion cannot double-release.
        asyncContext.complete();
        assertThat(bulkhead.snapshot().active()).isZero();
        assertThat(bulkhead.snapshot().admittedTotal()).isEqualTo(1);

        // A new request while draining is refused before it can touch the async path.
        MockHttpServletResponse refused = new MockHttpServletResponse();
        AtomicBoolean refusedRan = new AtomicBoolean();
        filter.doFilter(new MockHttpServletRequest("GET", UTILS_PATH), refused,
                (req, res) -> refusedRan.set(true));
        assertThat(refusedRan).isFalse();
        assertThat(refused.getStatus()).isEqualTo(503);
        assertThat(bulkhead.snapshot().active()).isZero();

        // After resume, a new async request is admitted and released exactly once as well.
        bulkhead.resumeDrain(gate.drainId());
        AsyncMockRequest secondRequest = new AsyncMockRequest(UTILS_PATH);
        RecordingAsyncContext secondContext = secondRequest.asyncContext();
        filter.doFilter(secondRequest, new MockHttpServletResponse(), (req, res) ->
                ((HttpServletRequest) req).startAsync());
        assertThat(bulkhead.snapshot().active()).isEqualTo(1);
        assertThat(bulkhead.snapshot().admittedTotal()).isEqualTo(2);

        secondContext.complete();
        secondContext.complete();
        RequestBulkhead.Snapshot afterResume = bulkhead.snapshot();
        assertThat(afterResume.active()).isZero();
        assertThat(afterResume.available()).isEqualTo(1);
        assertThat(afterResume.admittedTotal()).isEqualTo(2);
        assertThat(afterResume.draining()).isFalse();
    }

    @Test
    @DisplayName("an async error during a drain releases the pre-suspend permit exactly once")
    void asyncErrorDuringDrainReleasesExactlyOnce() throws Exception {
        BulkheadProperties properties = properties(true, 1, 5_000L);
        RequestBulkhead bulkhead = new RequestBulkhead(properties);
        RequestBulkheadFilter filter = filter(bulkhead, properties);

        AsyncMockRequest asyncRequest = new AsyncMockRequest(UTILS_PATH);
        RecordingAsyncContext asyncContext = asyncRequest.asyncContext();
        filter.doFilter(asyncRequest, new MockHttpServletResponse(), (req, res) ->
                ((HttpServletRequest) req).startAsync());

        BulkheadDrainGateResponse gate = bulkhead.suspendDrain("async error drain");
        assertThat(bulkhead.snapshot().active()).isEqualTo(1);

        asyncContext.fireError();
        asyncContext.fireError();
        RequestBulkhead.Snapshot afterError = bulkhead.snapshot();
        assertThat(afterError.active()).isZero();
        assertThat(afterError.admittedTotal()).isEqualTo(1);
        assertThat(afterError.waiting()).isZero();
        assertThat(afterError.draining()).isTrue();
        assertThat(afterError.rejectedTotal())
                .as("no waiter was swept and no admission was refused in this scenario")
                .isZero();

        bulkhead.resumeDrain(gate.drainId());
        assertThat(bulkhead.snapshot().active()).isZero();
        assertThat(bulkhead.admit("client-A").outcome())
                .isEqualTo(RequestBulkhead.Admission.Outcome.ADMITTED);
    }

    // ---- test doubles --------------------------------------------------------------------------

    @RestController
    static class ProbeController {

        private final AtomicInteger calls = new AtomicInteger();

        @GetMapping(UTILS_PATH)
        public ApiResponse<String> probe() {
            calls.incrementAndGet();
            return ApiResponse.success("ok");
        }

        @PostMapping(UTILS_PATH)
        public ApiResponse<String> submit(@RequestBody(required = false) String ignored) {
            return probe();
        }

        int calls() {
            return calls.get();
        }
    }

    /** Request double that counts how many body bytes the chain consumed. */
    static class CountingRequest extends MockHttpServletRequest {

        private final long declaredLength;
        private final CountingStream stream;

        CountingRequest(String path, byte[] body, long declaredLength) {
            super("POST", path);
            this.declaredLength = declaredLength;
            this.stream = new CountingStream(body);
        }

        @Override
        public long getContentLengthLong() {
            return declaredLength;
        }

        @Override
        public int getContentLength() {
            return (int) declaredLength;
        }

        @Override
        public ServletInputStream getInputStream() {
            return stream;
        }

        long bytesRead() {
            return stream.bytesRead();
        }
    }

    /** Servlet input stream that records the total number of bytes handed to the caller. */
    static class CountingStream extends ServletInputStream {

        private final ByteArrayInputStream delegate;
        private final AtomicLong read = new AtomicLong();

        CountingStream(byte[] body) {
            this.delegate = new ByteArrayInputStream(body);
        }

        long bytesRead() {
            return read.get();
        }

        @Override
        public int read() {
            int value = delegate.read();
            if (value >= 0) {
                read.incrementAndGet();
            }
            return value;
        }

        @Override
        public int read(byte[] target, int offset, int length) {
            int count = delegate.read(target, offset, length);
            if (count > 0) {
                read.addAndGet(count);
            }
            return count;
        }

        @Override
        public boolean isFinished() {
            return delegate.available() == 0;
        }

        @Override
        public boolean isReady() {
            return true;
        }

        @Override
        public void setReadListener(ReadListener readListener) {
            throw new UnsupportedOperationException("async reads are not used in this test");
        }
    }
}
