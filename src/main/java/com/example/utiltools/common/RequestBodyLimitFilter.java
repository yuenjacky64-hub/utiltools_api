package com.example.utiltools.common;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Cross-cutting inbound body-size gate for {@code /api/v1/utils/*}.
 *
 * <p>Registered only through a {@code FilterRegistrationBean} (never as a scanned {@code Filter}
 * bean) so the application keeps exactly one registration, ordered after
 * {@code RequestBulkheadFilter} and before Spring MVC dispatch. Buffering therefore happens under a
 * held bulkhead permit, so worst-case buffered bytes are
 * {@code utiltools.http.max-request-body-bytes x utiltools.bulkhead.max-concurrent} rather than
 * the limit times an unbounded number of in-flight requests.</p>
 *
 * <p>Decision order: a declared {@code Content-Length} above the limit is refused before a single
 * body byte is read ({@code observedBytes} is {@code 0}); otherwise at most {@code limit + 1} bytes
 * are read from the stream, which bounds both the memory used and the accounting for chunked,
 * missing or under-declared lengths. An admitted body is replayed byte-for-byte to the downstream
 * chain through a per-request wrapper that serves the buffered array.</p>
 *
 * <p>A refused request answers {@code 413} with the standard {@link ApiResponse} envelope
 * ({@code PAYLOAD_TOO_LARGE}) and returns normally without calling the chain: the rejection path
 * never throws, so the upstream bulkhead keeps its single release point, no controller runs and no
 * journal entry or domain state is created.</p>
 */
public class RequestBodyLimitFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(RequestBodyLimitFilter.class);

    /** Bounded error code carried in the {@code error} field of the 413 envelope. */
    public static final String CODE = "PAYLOAD_TOO_LARGE";

    /** HTTP status of the refusal: 413 Content Too Large. */
    public static final int STATUS_PAYLOAD_TOO_LARGE = 413;

    /** Bounded message: a module constant, never caller-supplied text. */
    public static final String MESSAGE = "Request body exceeds the configured limit";

    /** Chunk cap: no single read can pull more than this, so at most {@code limit + 1} bytes are read. */
    private static final int CHUNK_SIZE = 8192;

    private final RequestBodyLimitProperties properties;
    private final ObjectMapper objectMapper;

    public RequestBodyLimitFilter(RequestBodyLimitProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        return path.startsWith("/actuator")
                || path.startsWith("/v3/api-docs")
                || path.startsWith("/swagger-ui");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        long limit = properties.maxRequestBodyBytes();

        // A declared length above the limit is refused without touching the body stream at all.
        long declared = request.getContentLengthLong();
        if (declared > limit) {
            reject(response, limit, 0L);
            return;
        }

        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        long total = 0L;
        InputStream source = request.getInputStream();
        byte[] chunk = new byte[CHUNK_SIZE];
        while (total <= limit) {
            int cap = (int) Math.min(CHUNK_SIZE, limit + 1 - total);
            if (cap <= 0) {
                break;
            }
            int read = source.read(chunk, 0, cap);
            // -1 is end of stream; a zero-length read on a non-empty cap cannot happen on a blocking
            // stream, so treat it as end of input instead of spinning.
            if (read <= 0) {
                break;
            }
            buffer.write(chunk, 0, read);
            total += read;
        }

        if (total > limit) {
            reject(response, limit, total);
            return;
        }

        chain.doFilter(new CachedBodyRequest(request, buffer.toByteArray()), response);
    }

    /**
     * Writes the bounded {@code 413} refusal: {@code limitBytes} is the configured limit and
     * {@code observedBytes} the bytes actually read ({@code 0} for a header-only rejection). The
     * request id comes from {@link RequestContext}, which {@code RequestIdFilter} already set, so the
     * envelope and the {@code X-Request-Id} response header agree. Never throws.
     */
    private void reject(HttpServletResponse response, long limit, long observed) {
        Map<String, Object> details = new LinkedHashMap<>();
        // Exactly two integer keys, both bounded by construction: no path, header or body byte.
        details.put("limitBytes", limit);
        details.put("observedBytes", observed);

        response.setStatus(STATUS_PAYLOAD_TOO_LARGE);
        response.setContentType("application/json");
        response.setCharacterEncoding("UTF-8");

        try {
            String body = objectMapper.writeValueAsString(
                    ApiResponse.error(MESSAGE, CODE, details));
            response.getWriter().write(body);
            response.getWriter().flush();
        } catch (IOException | RuntimeException ex) {
            log.warn("failed to write request body limit rejection body: {}", ex.toString());
            if (!response.isCommitted()) {
                try {
                    response.sendError(STATUS_PAYLOAD_TOO_LARGE);
                } catch (IOException sendFailure) {
                    log.warn("failed to send 413 after envelope write failure: {}",
                            sendFailure.toString());
                }
            }
        }
    }

    /**
     * Replays an admitted body byte-for-byte: the buffered array is immutable and never exposed, so
     * downstream deserialization sees exactly the bytes the caller sent.
     */
    private static final class CachedBodyRequest extends HttpServletRequestWrapper {

        private final byte[] body;

        private CachedBodyRequest(HttpServletRequest request, byte[] body) {
            super(request);
            this.body = body;
        }

        @Override
        public ServletInputStream getInputStream() {
            return new CachedBodyStream(body);
        }

        @Override
        public BufferedReader getReader() {
            return new BufferedReader(new InputStreamReader(getInputStream(), charset()));
        }

        @Override
        public int getContentLength() {
            return body.length;
        }

        @Override
        public long getContentLengthLong() {
            return body.length;
        }

        private Charset charset() {
            String encoding = getCharacterEncoding();
            if (encoding == null || encoding.isBlank()) {
                return StandardCharsets.UTF_8;
            }
            try {
                return Charset.forName(encoding);
            } catch (RuntimeException ex) {
                return StandardCharsets.UTF_8;
            }
        }
    }

    /**
     * A {@link ServletInputStream} over the buffered body: the whole body is already available, so
     * {@code isReady()} is always true and a registered {@link ReadListener} is told
     * {@code onAllDataRead()} on the first read. An empty body is immediately finished.
     */
    private static final class CachedBodyStream extends ServletInputStream {

        private final ByteArrayInputStream source;
        private ReadListener readListener;
        private boolean allDataReadNotified;

        private CachedBodyStream(byte[] body) {
            this.source = new ByteArrayInputStream(body);
        }

        @Override
        public int read() {
            int value = source.read();
            notifyAllDataRead();
            return value;
        }

        @Override
        public int read(byte[] b, int off, int len) {
            int read = source.read(b, off, len);
            notifyAllDataRead();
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
            this.readListener = readListener;
        }

        private void notifyAllDataRead() {
            ReadListener listener = readListener;
            if (listener == null || allDataReadNotified) {
                return;
            }
            allDataReadNotified = true;
            try {
                listener.onAllDataRead();
            } catch (IOException ex) {
                try {
                    listener.onError(ex);
                } catch (RuntimeException nested) {
                    log.warn("read listener error handling failed: {}", nested.toString());
                }
            }
        }
    }
}
