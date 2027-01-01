package com.example.utiltools.bulkhead;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

import com.example.utiltools.common.ApiResponse;
import com.example.utiltools.ratelimit.ClientKeyResolver;
import com.example.utiltools.ratelimit.RateLimitProperties;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.servlet.AsyncContext;
import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Cross-cutting process-wide admission gate for {@code /api/v1/utils/*}.
 *
 * <p>Registered only through a {@code FilterRegistrationBean} (never as a scanned {@code Filter}
 * bean) so the application keeps exactly one registration, ordered after {@code RequestIdFilter} and
 * {@code RateLimitFilter} and before Spring MVC dispatch. A rejected request never reaches the
 * filter chain.</p>
 *
 * <p>Permit lifetime spans the servlet sync/async split: on a synchronous request the permit is
 * released in a {@code finally} block, but when the chain returns with
 * {@link HttpServletRequest#isAsyncStarted()} the permit is handed to an {@link AsyncListener} and
 * released only when that {@link AsyncContext} completes, errors or times out.</p>
 *
 * <p>The client identity is resolved <em>once</em> per request through
 * {@link ClientKeyResolver#resolve} with the rate limiter's own {@link RateLimitProperties}, so a
 * request is admitted, limited and (when saturated) refused under the same key, and the bulkhead can
 * never trust a {@code X-Forwarded-For} header the rate limiter does not trust.</p>
 */
public class RequestBulkheadFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(RequestBulkheadFilter.class);

    private static final String HEADER_RETRY_AFTER = "Retry-After";
    private static final int STATUS_TOO_MANY_REQUESTS = 429;
    private static final int STATUS_SERVICE_UNAVAILABLE = 503;

    /** The read-only status endpoint is exempt: saturation must stay observable while full. */
    static final String STATUS_PATH = "/api/v1/utils/bulkhead/status";

    /**
     * The quarantine operator routes are exempt: an operator must stay able to list and reset
     * quarantines while the bulkhead is saturated or while their own client is quarantined.
     */
    static final String QUARANTINE_PATH = "/api/v1/utils/bulkhead/quarantine";

    /**
     * The drain control plane is exempt: an operator must stay able to read the gate, suspend it and
     * resume it while the gate is closed (otherwise a drain would lock the operator out of their own
     * resume). These routes stay rate limited, because {@code RateLimitFilter} is ordered ahead of
     * this filter and its exempt list is untouched.
     */
    static final String DRAIN_PATH = "/api/v1/utils/bulkhead/drain";

    private final RequestBulkhead bulkhead;
    private final BulkheadProperties properties;
    private final RateLimitProperties rateLimitProperties;
    private final ObjectMapper objectMapper;

    public RequestBulkheadFilter(RequestBulkhead bulkhead, BulkheadProperties properties,
                                 RateLimitProperties rateLimitProperties,
                                 ObjectMapper objectMapper) {
        this.bulkhead = bulkhead;
        this.properties = properties;
        this.rateLimitProperties = rateLimitProperties;
        this.objectMapper = objectMapper;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        return path.startsWith("/actuator")
                || path.startsWith("/v3/api-docs")
                || path.startsWith("/swagger-ui")
                || path.equals(STATUS_PATH)
                || path.startsWith(STATUS_PATH + "/")
                || path.equals(QUARANTINE_PATH)
                || path.startsWith(QUARANTINE_PATH + "/")
                || path.equals(DRAIN_PATH)
                || path.startsWith(DRAIN_PATH + "/");
    }

    // shouldNotFilterAsyncDispatch() is deliberately left at its default (true): the ASYNC dispatch
    // must not re-run this body, because the permit's remaining lifetime is owned by the listener.

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        if (!properties.enabled()) {
            // Disable direction of REQ-08: no permit, no counters, unchanged downstream behaviour.
            chain.doFilter(request, response);
            return;
        }

        RequestBulkhead.Admission admission;
        try {
            // Resolved once, before admission: the same identity the rate limiter used for this
            // request. Resolution lives INSIDE the guard on purpose, exactly like
            // RateLimitFilter's own resolve, so a throwing resolver fails open instead of turning
            // every /api/v1/utils/* request into a 500.
            String clientKey = ClientKeyResolver.resolve(request, rateLimitProperties);
            admission = bulkhead.admit(clientKey);
        } catch (RuntimeException ex) {
            // Totality: a broken bulkhead must never take the utility endpoints down.
            log.warn("request bulkhead failed, failing open: {}", ex.toString());
            chain.doFilter(request, response);
            return;
        }

        if (admission.outcome() == RequestBulkhead.Admission.Outcome.CLIENT_QUARANTINED) {
            // Fast-fail: the attempt never enqueued a lane and never consumed a permit.
            rejectQuarantined(response, admission);
            return;
        }
        if (admission.outcome() == RequestBulkhead.Admission.Outcome.DRAINING) {
            // Operator fence, not capacity: refused before the chain and before the body-limit
            // filter, and answered without Retry-After.
            rejectDraining(response);
            return;
        }
        if (admission.outcome() != RequestBulkhead.Admission.Outcome.ADMITTED) {
            // The only capacity rejection path; the chain is never called for a rejected request.
            reject(response);
            return;
        }

        RequestBulkhead.Permit permit = admission.permit();
        boolean asyncStarted = false;
        try {
            chain.doFilter(request, response);
            asyncStarted = request.isAsyncStarted();
        } finally {
            // Released on normal return AND when the chain throws: the assignment above never runs
            // on a throw, so asyncStarted is still false and the permit cannot leak.
            if (!asyncStarted) {
                permit.release();
            }
        }
        if (asyncStarted) {
            registerAsyncRelease(request, permit);
        }
    }

    private void registerAsyncRelease(HttpServletRequest request, RequestBulkhead.Permit permit) {
        try {
            request.getAsyncContext().addListener(new PermitReleasingAsyncListener(permit));
        } catch (IllegalStateException ex) {
            // Completion raced registration; release immediately (release() is idempotent).
            log.warn("async completion raced bulkhead listener registration, releasing permit: {}",
                    ex.toString());
            permit.release();
        }
    }

    private void reject(HttpServletResponse response) throws IOException {
        RequestBulkhead.Snapshot snapshot = bulkhead.snapshot();
        Map<String, Object> details = new LinkedHashMap<>();
        // Exactly four integer keys: bounded by construction and free of caller-supplied data.
        details.put("limit", snapshot.maxConcurrent());
        details.put("active", snapshot.active());
        details.put("waiting", snapshot.waiting());
        details.put("maxWaitMs", snapshot.maxWaitMs());

        response.setStatus(STATUS_TOO_MANY_REQUESTS);
        response.setHeader(HEADER_RETRY_AFTER, "1");
        response.setContentType("application/json");
        response.setCharacterEncoding("UTF-8");

        try {
            String body = objectMapper.writeValueAsString(
                    ApiResponse.error("Server at capacity", RequestBulkhead.BULKHEAD_FULL, details));
            response.getWriter().write(body);
            response.getWriter().flush();
        } catch (IOException | RuntimeException ex) {
            log.warn("failed to write bulkhead rejection body: {}", ex.toString());
            if (!response.isCommitted()) {
                response.sendError(STATUS_TOO_MANY_REQUESTS);
            }
        }
    }

    /**
     * Writes the drain refusal: {@code 503} with the bounded code
     * {@link RequestBulkhead#BULKHEAD_DRAINING} and details limited to {@code active} and
     * {@code maxConcurrent}. No {@code Retry-After} header (a drain is an operator decision, not
     * capacity), and no client key, request path, operator reason or other free text.
     */
    private void rejectDraining(HttpServletResponse response) throws IOException {
        RequestBulkhead.Snapshot snapshot = bulkhead.snapshot();
        Map<String, Object> details = new LinkedHashMap<>();
        // Exactly two integer keys: bounded by construction and free of caller-supplied data.
        details.put("active", snapshot.active());
        details.put("maxConcurrent", snapshot.maxConcurrent());

        response.setStatus(STATUS_SERVICE_UNAVAILABLE);
        response.setContentType("application/json");
        response.setCharacterEncoding("UTF-8");

        try {
            String body = objectMapper.writeValueAsString(
                    ApiResponse.error("bulkhead is draining",
                            RequestBulkhead.BULKHEAD_DRAINING, details));
            response.getWriter().write(body);
            response.getWriter().flush();
        } catch (IOException | RuntimeException ex) {
            log.warn("failed to write bulkhead drain rejection body: {}", ex.toString());
            if (!response.isCommitted()) {
                response.sendError(STATUS_SERVICE_UNAVAILABLE);
            }
        }
    }

    /**
     * Writes the quarantined-client refusal: {@code 429} with the bounded code
     * {@link RequestBulkhead#BULKHEAD_CLIENT_QUARANTINED} and details limited to
     * {@code quarantineId}, {@code retryAfterSeconds} and {@code threshold}. No client key, no request
     * path, no free text from the caller.
     */
    private void rejectQuarantined(HttpServletResponse response, RequestBulkhead.Admission admission)
            throws IOException {
        Map<String, Object> details = new LinkedHashMap<>();
        // Exactly three keys, all bounded: the opaque id and two integers.
        details.put("quarantineId", admission.quarantineId());
        details.put("retryAfterSeconds", admission.retryAfterSeconds());
        details.put("threshold", admission.threshold());

        response.setStatus(STATUS_TOO_MANY_REQUESTS);
        response.setHeader(HEADER_RETRY_AFTER, Long.toString(Math.max(1L, admission.retryAfterSeconds())));
        response.setContentType("application/json");
        response.setCharacterEncoding("UTF-8");

        try {
            String body = objectMapper.writeValueAsString(ApiResponse.error(
                    "Client quarantined after repeated bulkhead wait timeouts",
                    RequestBulkhead.BULKHEAD_CLIENT_QUARANTINED, details));
            response.getWriter().write(body);
            response.getWriter().flush();
        } catch (IOException | RuntimeException ex) {
            log.warn("failed to write bulkhead quarantine rejection body: {}", ex.toString());
            if (!response.isCommitted()) {
                response.sendError(STATUS_TOO_MANY_REQUESTS);
            }
        }
    }

    /**
     * Releases the permit exactly once when the async cycle ends. Touches only the permit: it must
     * not read {@code RequestContext}, whose ThreadLocal is already cleared by
     * {@code RequestIdFilter} and may be a different container thread.
     */
    private static final class PermitReleasingAsyncListener implements AsyncListener {

        private final RequestBulkhead.Permit permit;

        private PermitReleasingAsyncListener(RequestBulkhead.Permit permit) {
            this.permit = permit;
        }

        @Override
        public void onComplete(AsyncEvent event) throws IOException {
            permit.release();
        }

        @Override
        public void onError(AsyncEvent event) throws IOException {
            permit.release();
        }

        @Override
        public void onTimeout(AsyncEvent event) throws IOException {
            permit.release();
        }

        @Override
        public void onStartAsync(AsyncEvent event) throws IOException {
            // A nested startAsync() would need re-registration; explicitly out of scope, and a
            // start must never release the permit the new async cycle still needs.
        }
    }
}
