package com.example.utiltools.resilience;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Configuration surface for the resilience layer, currently only the fingerprint bound of the
 * JSONPath circuit breaker.
 *
 * <p>{@code max-fingerprints} is validated here so a misconfiguration fails application startup
 * rather than being clamped silently: the bound is the invariant that guarantees capacity pressure
 * can never clear an {@code OPEN} / {@code HALF_OPEN} quarantine, so a non-positive value has no
 * meaningful interpretation. Unbound siblings under {@code utiltools.resilience.*} are ignored, so
 * the probe-lease and fallback-cache entries keep working unchanged.</p>
 */
@ConfigurationProperties(prefix = "utiltools.resilience")
public record ResilienceProperties(
        @DefaultValue("256") int maxFingerprints
) {

    public ResilienceProperties {
        if (maxFingerprints < 1) {
            throw new IllegalArgumentException(
                    "utiltools.resilience.max-fingerprints must be >= 1, got " + maxFingerprints);
        }
    }

    /** The documented defaults, for non-Spring construction. */
    public static ResilienceProperties defaults() {
        return new ResilienceProperties(CircuitBreaker.DEFAULT_MAX_FINGERPRINTS);
    }
}
