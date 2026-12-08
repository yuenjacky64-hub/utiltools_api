package com.example.utiltools.resilience;

import com.example.utiltools.json.service.JsonQueryFallbackCache;

import java.time.Instant;
import java.util.List;

/**
 * The global block ({@code state}, counters, lease) is the {@link Fingerprints#DEFAULT} machine;
 * {@code fingerprints} adds the per-fingerprint breakdown alongside it.
 * {@code maxFingerprints} is the configured bound on tracked machines, and
 * {@code evictedClosed} / {@code rejectedAdmissions} are the capacity-pressure counters: how many
 * {@code CLOSED} machines capacity evicted and how many new-fingerprint admissions were refused
 * because every tracked machine was quarantined.
 * {@code fallbackCache} is the last-known-good cache's bounded counter snapshot.
 */
public record ResilienceResponse(
        String name,
        CircuitState state,
        int consecutiveFailures,
        int consecutiveSuccesses,
        Instant resetAt,
        boolean probeInFlight,
        Instant probeLeaseExpiresAt,
        int auditCapacity,
        List<AuditEntry> audit,
        List<CircuitBreaker.FingerprintStateView> fingerprints,
        int maxFingerprints,
        long evictedClosed,
        long rejectedAdmissions,
        JsonQueryFallbackCache.Stats fallbackCache
) {}
