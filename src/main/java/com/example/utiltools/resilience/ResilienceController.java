package com.example.utiltools.resilience;

import com.example.utiltools.common.ApiResponse;
import com.example.utiltools.json.dto.JsonQueryRequest;
import com.example.utiltools.json.service.JsonQueryFallbackCache;
import com.example.utiltools.json.service.JsonService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/utils/resilience")
@Tag(name = "Resilience & Circuit Breaker Utility", description = "Endpoints for inspecting the JSONPath circuit breaker state and its transition audit trail")
public class ResilienceController {

    private static final String DEFAULT_PROBE_JSON = "{\"probe\":true}";
    private static final String DEFAULT_PROBE_PATH = "$.probe";

    private final CircuitBreaker circuitBreaker;
    private final JsonService jsonService;
    private final JsonQueryFallbackCache fallbackCache;

    public ResilienceController(CircuitBreaker circuitBreaker, JsonService jsonService,
                                JsonQueryFallbackCache fallbackCache) {
        this.circuitBreaker = circuitBreaker;
        this.jsonService = jsonService;
        this.fallbackCache = fallbackCache;
    }

    @GetMapping
    @Operation(summary = "Inspect circuit breaker state", description = "Returns the live breaker state, consecutive failure/success counters, the cooldown reset time, the live HALF_OPEN probe claim and lease deadline, the most recent transition audit entries, the per-fingerprint breakdown of the same state, the fingerprint capacity bound with its evicted/rejected pressure counters, and the last-known-good fallback cache counters")
    public ApiResponse<ResilienceResponse> state(@RequestParam(defaultValue = "20") int limit) {
        int bounded = Math.max(0, Math.min(limit, circuitBreaker.auditTrail().capacity()));
        ResilienceResponse response = new ResilienceResponse(
                circuitBreaker.name(),
                circuitBreaker.state(),
                circuitBreaker.consecutiveFailures(),
                circuitBreaker.consecutiveSuccesses(),
                circuitBreaker.resetAt(),
                circuitBreaker.probeInFlight(),
                circuitBreaker.probeLeaseExpiresAt(),
                circuitBreaker.auditTrail().capacity(),
                circuitBreaker.auditTrail().recent(bounded),
                circuitBreaker.fingerprintStates(),
                circuitBreaker.maxFingerprints(),
                circuitBreaker.evictedClosed(),
                circuitBreaker.rejectedAdmissions(),
                fallbackCache.stats());
        return ApiResponse.success(response, "Resilience state retrieved");
    }

    @PostMapping("/probe")
    @Operation(summary = "Force a trial call in the HALF_OPEN window", description = "Drives one guarded JSONPath call for the fingerprint named by the X-Client-Fingerprint header (default when absent): success closes that fingerprint's breaker once the success threshold is met, failure returns it to OPEN and is recorded with trigger PROBE_FAILED; json is capped at 1,000,000 characters and jsonPath at 4096 characters, and an over-limit value answers 400 VALIDATION_ERROR before any JSONPath evaluation or breaker probe runs. An absent body or a blank field falls back to {\"probe\":true} / $.probe")
    public ApiResponse<CircuitBreaker.ProbeResult> probe(
            @Valid @RequestBody(required = false) ProbeRequest request,
            @RequestHeader(value = Fingerprints.HEADER, required = false) String fingerprintHeader) {
        String json = request == null || request.json() == null || request.json().isBlank()
                ? DEFAULT_PROBE_JSON : request.json();
        String jsonPath = request == null || request.jsonPath() == null || request.jsonPath().isBlank()
                ? DEFAULT_PROBE_PATH : request.jsonPath();
        String fingerprint = Fingerprints.normalize(fingerprintHeader);
        CircuitBreaker.ProbeResult result =
                circuitBreaker.probe(fingerprint, () -> jsonService.query(new JsonQueryRequest(json, jsonPath)));
        return ApiResponse.success(result, result.probeSucceeded() ? "Probe succeeded" : "Probe failed");
    }

    /**
     * Operator control: closes one explicitly named, quarantined fingerprint. The target is the
     * {@link Fingerprints#HEADER} header, read with {@link Fingerprints#requireWellFormed(String)} so
     * a missing, blank or malformed header is a 400 and never silently becomes
     * {@link Fingerprints#DEFAULT}. The call is an operator action, not a utility operation: it
     * records no {@code OperationType} entry, and the breaker's {@code OPERATOR_RESET} transition row
     * — returned verbatim inside {@link FingerprintResetResponse#transition()} — is the audit surface.
     */
    @PostMapping("/reset")
    @Operation(summary = "Reset one quarantined fingerprint",
            description = "Closes the OPEN circuit of exactly the fingerprint named by the X-Client-Fingerprint header once the caller proves it observed that state: body expectedState must be OPEN and expectedConsecutiveFailures must equal the live count. Success writes exactly one OPERATOR_RESET transition row and returns the post-reset snapshot with that row; a stale count, a CLOSED/HALF_OPEN target, an unknown fingerprint or a live HALF_OPEN probe lease is refused with 409 PASS_RESET_CONFLICT and mutates nothing, and a missing, blank or malformed header is a 400 BAD_REQUEST")
    public ApiResponse<FingerprintResetResponse> reset(
            @RequestBody @Valid FingerprintResetRequest request,
            @RequestHeader(value = Fingerprints.HEADER, required = false) String fingerprintHeader) {
        String fingerprint = Fingerprints.requireWellFormed(fingerprintHeader);
        AuditEntry transition = circuitBreaker.reset(fingerprint, CircuitState.OPEN,
                request.expectedConsecutiveFailures());
        FingerprintResetResponse response = new FingerprintResetResponse(
                fingerprint,
                CircuitState.CLOSED,
                0,
                0,
                null,
                false,
                null,
                transition);
        return ApiResponse.success(response, "Fingerprint reset");
    }
}
