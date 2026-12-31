package com.example.utiltools.common;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.time.Clock;
import java.util.Arrays;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import com.example.utiltools.bulkhead.BulkheadProperties;
import com.example.utiltools.bulkhead.RequestBulkhead;
import com.example.utiltools.bulkhead.RequestBulkheadFilter;
import com.example.utiltools.ratelimit.RateLimitCostProperties;
import com.example.utiltools.ratelimit.RateLimitFilter;
import com.example.utiltools.ratelimit.RateLimitProperties;
import com.example.utiltools.ratelimit.RouteCostResolver;
import com.example.utiltools.ratelimit.SlidingWindowRateLimiter;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Chain-order coverage for {@link RequestBodyLimitFilter}: the body gate sits behind the rate limiter
 * and the bulkhead, so an earlier refusal keeps its own {@code 429} envelope and never reads a body
 * byte, and an oversized request that passed both is rejected only while the bulkhead permit is held
 * — released exactly once, so the next legal request is admitted.
 */
@DisplayName("RequestBodyLimitFilter chain integration")
class RequestBodyLimitBulkheadChainTest {

    private static final String UTILS_PATH = "/api/v1/utils/json/probe";
    private static final int LIMIT = 32;

    private final ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());

    private static byte[] body(int length, char fill) {
        byte[] bytes = new byte[length];
        Arrays.fill(bytes, (byte) fill);
        return bytes;
    }

    private static RateLimitProperties rateLimit(int requestsPerWindow) {
        return new RateLimitProperties(true, requestsPerWindow, 60_000L, 30_000L, 1_000, false);
    }

    private static RouteCostResolver costResolver() {
        return new RouteCostResolver(new RateLimitCostProperties(1, 5, 3, 2));
    }

    /**
     * One production-ordered chain: request id, rate limit, bulkhead, body limit, probe controller.
     * MockMvc applies {@code addFilters} in argument order, so the order under test is asserted
     * explicitly here.
     */
    private final class Chain {

        private final BulkheadProperties bulkheadProperties;
        private final RequestBulkhead bulkhead;
        private final RequestIdFilter requestIdFilter = new RequestIdFilter();
        private final RateLimitFilter rateLimitFilter;
        private final RequestBulkheadFilter bulkheadFilter;
        private final RequestBodyLimitFilter bodyFilter;
        private final ProbeController probe = new ProbeController();

        Chain(int requestsPerWindow, int maxConcurrent) {
            RateLimitProperties rateLimitProperties = rateLimit(requestsPerWindow);
            this.bulkheadProperties = new BulkheadProperties(true, maxConcurrent, 0L);
            this.bulkhead = new RequestBulkhead(bulkheadProperties);
            this.rateLimitFilter = new RateLimitFilter(
                    new SlidingWindowRateLimiter(rateLimitProperties, Clock.systemUTC()),
                    rateLimitProperties, costResolver(), objectMapper);
            this.bulkheadFilter = new RequestBulkheadFilter(
                    bulkhead, bulkheadProperties, rateLimitProperties, objectMapper);
            this.bodyFilter = new RequestBodyLimitFilter(
                    new RequestBodyLimitProperties(LIMIT), objectMapper);
        }

        MockMvc mockMvc() {
            return MockMvcBuilders.standaloneSetup(probe)
                    .addFilters(requestIdFilter, rateLimitFilter, bulkheadFilter, bodyFilter)
                    .build();
        }

        /** Drives the same four filters in the same order over a raw request, without MockMvc. */
        void run(HttpServletRequest request, HttpServletResponse response) throws Exception {
            FilterChain probeChain = (req, res) -> probe.handle("body");
            FilterChain bodyChain = (req, res) -> bodyFilter.doFilter(req, res, probeChain);
            FilterChain bulkheadChain = (req, res) -> bulkheadFilter.doFilter(req, res, bodyChain);
            FilterChain rateLimitChain = (req, res) -> rateLimitFilter.doFilter(req, res, bulkheadChain);
            requestIdFilter.doFilter(request, response, rateLimitChain);
        }
    }

    @Test
    @DisplayName("a rate-limited or bulkhead-refused request keeps its 429 and never reads a body byte")
    void earlierRefusalsKeepPrecedenceAndBodyIsNeverRead() throws Exception {
        // Rate limit: budget 1, so the second request is refused before the body filter can run.
        Chain limited = new Chain(1, 4);
        MockMvc limitedMvc = limited.mockMvc();
        limitedMvc.perform(post(UTILS_PATH)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(LIMIT, 'a')))
                .andExpect(status().isOk());
        limitedMvc.perform(post(UTILS_PATH)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(LIMIT + 1, 'a')))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value(SlidingWindowRateLimiter.RATE_LIMITED));
        assertThat(limited.probe.calls()).isEqualTo(1);

        CountingRequest limitedRequest = new CountingRequest(UTILS_PATH, body(LIMIT * 4, 'a'), LIMIT * 4L);
        MockHttpServletResponse limitedResponse = new MockHttpServletResponse();
        limited.run(limitedRequest, limitedResponse);
        assertThat(limitedResponse.getStatus()).isEqualTo(429);
        assertThat(limitedRequest.bytesRead())
                .as("a rate-limited request must not reach the body filter")
                .isZero();
        assertThat(limited.probe.calls()).isEqualTo(1);

        // Bulkhead: max-concurrent 1 with the only permit held elsewhere, so the request is refused
        // by the bulkhead even though its body is far over the limit.
        Chain saturated = new Chain(10, 1);
        Optional<RequestBulkhead.Permit> held = saturated.bulkhead.tryAdmit();
        assertThat(held).isPresent();

        saturated.mockMvc().perform(post(UTILS_PATH)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(LIMIT * 4, 'a')))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value(RequestBulkhead.BULKHEAD_FULL));

        CountingRequest blockedRequest = new CountingRequest(UTILS_PATH, body(LIMIT * 4, 'a'), LIMIT * 4L);
        MockHttpServletResponse blockedResponse = new MockHttpServletResponse();
        saturated.run(blockedRequest, blockedResponse);
        assertThat(blockedResponse.getStatus()).isEqualTo(429);
        assertThat(blockedRequest.bytesRead())
                .as("a bulkhead-refused request must not reach the body filter")
                .isZero();
        assertThat(saturated.probe.calls()).isZero();

        held.get().release();
    }

    @Test
    @DisplayName("an admitted oversized request is rejected with 413 under a held permit and releases it once")
    void oversizedRejectionReleasesHeldPermitExactlyOnce() throws Exception {
        Chain chain = new Chain(10, 1);

        // Unknown-length body: the filter must stream-read and therefore buffer under the permit.
        SamplingRequest request = new SamplingRequest(UTILS_PATH, body(LIMIT + 1, 'a'), -1L, chain.bulkhead);
        MockHttpServletResponse response = new MockHttpServletResponse();
        chain.run(request, response);

        assertThat(response.getStatus()).isEqualTo(RequestBodyLimitFilter.STATUS_PAYLOAD_TOO_LARGE);
        assertThat(request.maxActiveWhileBuffering())
                .as("buffering must happen while the bulkhead holds its permit")
                .isEqualTo(1);
        assertThat(chain.bulkhead.snapshot().active())
                .as("the rejection path must release the permit exactly once")
                .isZero();
        assertThat(chain.probe.calls()).isZero();
        String envelope = response.getContentAsString();
        assertThat(envelope).contains(RequestBodyLimitFilter.CODE);
        assertThat(envelope).contains("\"observedBytes\":" + (LIMIT + 1));

        // The next legal request acquires the previously held permit, and the one after that too.
        MockMvc mockMvc = chain.mockMvc();
        mockMvc.perform(post(UTILS_PATH)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(LIMIT + 1, 'a')))
                .andExpect(status().is(RequestBodyLimitFilter.STATUS_PAYLOAD_TOO_LARGE));
        assertThat(chain.bulkhead.snapshot().active()).isZero();

        mockMvc.perform(post(UTILS_PATH)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(LIMIT, 'a')))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data").value(LIMIT));
        assertThat(chain.probe.calls()).isEqualTo(1);
        assertThat(chain.bulkhead.snapshot().active()).isZero();
    }

    /** Probe endpoint: counts calls and reports the length of the body it actually received. */
    @RestController
    static class ProbeController {

        private final AtomicInteger calls = new AtomicInteger();

        @PostMapping(UTILS_PATH)
        public ApiResponse<Integer> probe(@RequestBody(required = false) String body) {
            return handle(body);
        }

        ApiResponse<Integer> handle(String body) {
            calls.incrementAndGet();
            return ApiResponse.success(body == null ? 0 : body.length());
        }

        int calls() {
            return calls.get();
        }
    }

    /** {@link MockHttpServletRequest} with a declared length under test control and a counting body. */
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

    /**
     * Request double whose body stream samples the bulkhead's active count on every read, so a test
     * can prove the body was buffered while a permit was held.
     */
    static class SamplingRequest extends CountingRequest {

        private final RequestBulkhead bulkhead;
        private final AtomicInteger maxActive = new AtomicInteger();
        private final byte[] body;

        SamplingRequest(String path, byte[] body, long declaredLength, RequestBulkhead bulkhead) {
            super(path, body, declaredLength);
            this.bulkhead = bulkhead;
            this.body = body;
        }

        int maxActiveWhileBuffering() {
            return maxActive.get();
        }

        @Override
        public ServletInputStream getInputStream() {
            ByteArrayInputStream source = new ByteArrayInputStream(body);
            return new ServletInputStream() {

                @Override
                public int read() {
                    maxActive.accumulateAndGet(bulkhead.snapshot().active(), Math::max);
                    return source.read();
                }

                @Override
                public int read(byte[] b, int off, int len) {
                    maxActive.accumulateAndGet(bulkhead.snapshot().active(), Math::max);
                    return source.read(b, off, len);
                }

                @Override
                public int available() {
                    return source.available();
                }

                @Override
                public boolean isFinished() {
                    return source.available() == 0;
                }

                @Override
                public boolean isReady() {
                    return true;
                }

                @Override
                public void setReadListener(ReadListener readListener) {
                    // The body is already in memory for this test double.
                }
            };
        }
    }

    /** Body stream reporting how many bytes were pulled out of it. */
    static class CountingStream extends ServletInputStream {

        private final ByteArrayInputStream source;
        private long bytesRead;

        CountingStream(byte[] body) {
            this.source = new ByteArrayInputStream(body);
        }

        long bytesRead() {
            return bytesRead;
        }

        @Override
        public int read() {
            int value = source.read();
            if (value >= 0) {
                bytesRead++;
            }
            return value;
        }

        @Override
        public int read(byte[] b, int off, int len) {
            int read = source.read(b, off, len);
            if (read > 0) {
                bytesRead += read;
            }
            return read;
        }

        @Override
        public int available() {
            return source.available();
        }

        @Override
        public boolean isFinished() {
            return source.available() == 0;
        }

        @Override
        public boolean isReady() {
            return true;
        }

        @Override
        public void setReadListener(ReadListener readListener) {
            // The body is already in memory for this test double.
        }

        @Override
        public void close() throws IOException {
            source.close();
        }
    }
}
