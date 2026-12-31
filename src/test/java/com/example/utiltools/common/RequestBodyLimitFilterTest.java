package com.example.utiltools.common;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Unit and MockMvc coverage for {@link RequestBodyLimitFilter}: the exact byte boundary, the
 * byte-for-byte replay of an admitted body, the two rejection paths (declared length and stream
 * overflow), and the bounded {@code 413} envelope.
 */
@DisplayName("RequestBodyLimitFilter")
class RequestBodyLimitFilterTest {

    private static final String UTILS_PATH = "/api/v1/utils/json/probe";
    private static final int LIMIT = 64;

    private final ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());

    private RequestBodyLimitFilter filter(int limit) {
        return new RequestBodyLimitFilter(new RequestBodyLimitProperties(limit), objectMapper);
    }

    private static byte[] body(int length, char fill) {
        byte[] bytes = new byte[length];
        Arrays.fill(bytes, (byte) fill);
        return bytes;
    }

    private static MockMvc mockMvc(ProbeController probe, RequestBodyLimitFilter filter) {
        return MockMvcBuilders.standaloneSetup(probe)
                .addFilters(new RequestIdFilter(), filter)
                .build();
    }

    @Test
    @DisplayName("a body at the limit reaches the controller and one byte over is rejected with 413")
    void bodyAtLimitReachesControllerAndOneByteOverIsRejected() throws Exception {
        ProbeController probe = new ProbeController();
        MockMvc mockMvc = mockMvc(probe, filter(LIMIT));

        mockMvc.perform(post(UTILS_PATH)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(LIMIT, 'a')))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data").value(LIMIT));
        assertThat(probe.calls()).isEqualTo(1);

        mockMvc.perform(post(UTILS_PATH)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(LIMIT + 1, 'a')))
                .andExpect(status().is(413))
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value(RequestBodyLimitFilter.CODE));
        assertThat(probe.calls()).as("the controller is never invoked for a refused body").isEqualTo(1);
    }

    @Test
    @DisplayName("an admitted body is replayed byte-for-byte including empty bodies, length and reader")
    void bodyIsReplayedByteForByte() throws Exception {
        byte[] binary = new byte[] {0x00, (byte) 0xFF, 0x7B, 0x7D, 0x0A, (byte) 0xE2, (byte) 0x82};
        MockHttpServletRequest request = new MockHttpServletRequest("POST", UTILS_PATH);
        request.setContent(binary);
        request.setCharacterEncoding("UTF-8");
        MockHttpServletResponse response = new MockHttpServletResponse();

        AtomicBoolean chainCalled = new AtomicBoolean();
        AtomicBoolean captured = new AtomicBoolean();
        List<HttpServletRequest> downstream = new ArrayList<>();
        filter(1_024).doFilter(request, response, (req, res) -> {
            chainCalled.set(true);
            downstream.add((HttpServletRequest) req);
            captured.set(true);
        });

        assertThat(chainCalled).isTrue();
        assertThat(captured).isTrue();
        HttpServletRequest wrapped = downstream.get(0);
        assertThat(wrapped).isNotSameAs(request);
        assertThat(wrapped.getContentLength()).isEqualTo(binary.length);
        assertThat(wrapped.getContentLengthLong()).isEqualTo(binary.length);
        assertThat(wrapped.getInputStream().readAllBytes()).isEqualTo(binary);
        // A second stream over the same wrapper replays the same bytes (nothing is consumed once).
        assertThat(wrapped.getInputStream().readAllBytes()).isEqualTo(binary);

        // A UTF-8 reader sees the original characters.
        MockHttpServletRequest textRequest = new MockHttpServletRequest("POST", UTILS_PATH);
        textRequest.setContent("héllo wörld".getBytes(StandardCharsets.UTF_8));
        textRequest.setCharacterEncoding("UTF-8");
        List<HttpServletRequest> textDownstream = new ArrayList<>();
        filter(1_024).doFilter(textRequest, new MockHttpServletResponse(),
                (req, res) -> textDownstream.add((HttpServletRequest) req));
        assertThat(textDownstream.get(0).getReader().readLine()).isEqualTo("héllo wörld");

        // An empty body arrives as length 0 with an immediately finished stream.
        MockHttpServletRequest emptyRequest = new MockHttpServletRequest("POST", UTILS_PATH);
        List<HttpServletRequest> emptyDownstream = new ArrayList<>();
        filter(1_024).doFilter(emptyRequest, new MockHttpServletResponse(),
                (req, res) -> emptyDownstream.add((HttpServletRequest) req));
        HttpServletRequest emptyWrapped = emptyDownstream.get(0);
        assertThat(emptyWrapped.getContentLength()).isZero();
        assertThat(emptyWrapped.getContentLengthLong()).isZero();
        ServletInputStream emptyStream = emptyWrapped.getInputStream();
        assertThat(emptyStream.isFinished()).isTrue();
        assertThat(emptyStream.readAllBytes()).isEmpty();
    }

    @Test
    @DisplayName("a declared Content-Length over the limit is rejected with zero body bytes read")
    void declaredLengthOverLimitIsRejectedWithoutReadingBody() throws Exception {
        CountingRequest request = new CountingRequest(UTILS_PATH, body(LIMIT * 4, 'a'), LIMIT * 4L);
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicBoolean chainCalled = new AtomicBoolean();

        filter(LIMIT).doFilter(request, response, (req, res) -> chainCalled.set(true));

        assertThat(chainCalled).isFalse();
        assertThat(request.bytesRead()).as("no body byte is read for a header-only rejection").isZero();
        assertThat(response.getStatus()).isEqualTo(RequestBodyLimitFilter.STATUS_PAYLOAD_TOO_LARGE);

        JsonNode envelope = objectMapper.readTree(response.getContentAsString());
        assertThat(envelope.get("details").get("limitBytes").asLong()).isEqualTo(LIMIT);
        assertThat(envelope.get("details").get("observedBytes").asLong()).isZero();
    }

    @Test
    @DisplayName("unknown-length and under-declared bodies read at most limit + 1 bytes")
    void unknownLengthAndUnderDeclaredLengthReadAtMostLimitPlusOne() throws Exception {
        // Chunked / unknown length: no Content-Length at all.
        CountingRequest unknownLength = new CountingRequest(UTILS_PATH, body(LIMIT * 4, 'a'), -1L);
        MockHttpServletResponse unknownResponse = new MockHttpServletResponse();
        AtomicBoolean unknownChainCalled = new AtomicBoolean();
        filter(LIMIT).doFilter(unknownLength, unknownResponse,
                (req, res) -> unknownChainCalled.set(true));

        assertThat(unknownChainCalled).isFalse();
        assertThat(unknownResponse.getStatus()).isEqualTo(413);
        assertThat(unknownLength.bytesRead()).isEqualTo(LIMIT + 1L);
        JsonNode unknownEnvelope = objectMapper.readTree(unknownResponse.getContentAsString());
        assertThat(unknownEnvelope.get("details").get("observedBytes").asLong()).isEqualTo(LIMIT + 1L);
        assertThat(unknownEnvelope.get("details").get("limitBytes").asLong()).isEqualTo(LIMIT);

        // A low declared Content-Length whose actual body overflows.
        CountingRequest lyingLength = new CountingRequest(UTILS_PATH, body(LIMIT * 4, 'a'), 10L);
        MockHttpServletResponse lyingResponse = new MockHttpServletResponse();
        AtomicBoolean lyingChainCalled = new AtomicBoolean();
        filter(LIMIT).doFilter(lyingLength, lyingResponse, (req, res) -> lyingChainCalled.set(true));

        assertThat(lyingChainCalled).isFalse();
        assertThat(lyingResponse.getStatus()).isEqualTo(413);
        assertThat(lyingLength.bytesRead()).isEqualTo(LIMIT + 1L);
        JsonNode lyingEnvelope = objectMapper.readTree(lyingResponse.getContentAsString());
        assertThat(lyingEnvelope.get("details").get("observedBytes").asLong()).isEqualTo(LIMIT + 1L);
    }

    @Test
    @DisplayName("the 413 envelope carries the bounded code, message, two integer details and the request id")
    void oversizedBodyGetsPayloadTooLargeEnvelopeWithRequestId() throws Exception {
        ProbeController probe = new ProbeController();
        MockMvc mockMvc = mockMvc(probe, filter(LIMIT));

        MvcResult result = mockMvc.perform(post(UTILS_PATH)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(LIMIT + 1, 'a')))
                .andExpect(status().is(413))
                .andExpect(header().exists(RequestContext.HEADER))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.data").doesNotExist())
                .andExpect(jsonPath("$.error").value("PAYLOAD_TOO_LARGE"))
                .andExpect(jsonPath("$.message")
                        .value("Request body exceeds the configured limit"))
                .andExpect(jsonPath("$.details.limitBytes").value(LIMIT))
                .andExpect(jsonPath("$.details.observedBytes").value(0))
                .andReturn();

        JsonNode envelope = objectMapper.readTree(result.getResponse().getContentAsString());
        List<String> detailKeys = new ArrayList<>();
        envelope.get("details").fieldNames().forEachRemaining(detailKeys::add);
        assertThat(detailKeys).containsExactlyInAnyOrder("limitBytes", "observedBytes");

        String headerRequestId = result.getResponse().getHeader(RequestContext.HEADER);
        assertThat(headerRequestId).isNotNull();
        assertThat(envelope.get("requestId").asText()).isEqualTo(headerRequestId);
        assertThat(probe.calls()).isZero();
    }

    @Test
    @DisplayName("actuator and OpenAPI paths are skipped entirely")
    void actuatorAndDocsPathsAreNotFiltered() throws Exception {
        for (String path : List.of("/actuator/health", "/v3/api-docs", "/swagger-ui/index.html")) {
            CountingRequest request = new CountingRequest(path, body(LIMIT * 4, 'a'), LIMIT * 4L);
            AtomicBoolean chainCalled = new AtomicBoolean();

            filter(LIMIT).doFilter(request, new MockHttpServletResponse(),
                    (req, res) -> chainCalled.set(true));

            assertThat(chainCalled).as("%s reaches the chain untouched", path).isTrue();
            assertThat(request.bytesRead()).as("%s body is never read", path).isZero();
        }
    }

    /** Probe endpoint: counts calls and reports the length of the body it actually received. */
    @RestController
    static class ProbeController {

        private final AtomicInteger calls = new AtomicInteger();

        @PostMapping(UTILS_PATH)
        public ApiResponse<Integer> probe(@RequestBody(required = false) String body) {
            calls.incrementAndGet();
            return ApiResponse.success(body == null ? 0 : body.length());
        }

        int calls() {
            return calls.get();
        }
    }

    /**
     * {@link MockHttpServletRequest} with a controllable declared {@code Content-Length} and a
     * counting body stream, so a test can prove how many bytes the filter actually pulled.
     */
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

    /** Body stream that reports how many bytes were read out of it. */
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
            // Nothing to signal: the whole body is already in memory for this test double.
        }

        @Override
        public void close() throws IOException {
            source.close();
        }
    }
}
