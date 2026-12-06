package com.example.utiltools.bulkhead;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Configuration surface for the process-wide inbound request bulkhead.
 *
 * <p>Defaults are deliberately non-blocking for an unauthenticated public API: the gate is on, the
 * bound is wide enough for the servlet pool, and {@code max-wait-ms=0} rejects instead of parking a
 * worker thread. Both numeric bounds are validated here so a misconfiguration fails application
 * startup rather than surfacing as a runtime surprise.</p>
 */
@ConfigurationProperties(prefix = "utiltools.bulkhead")
public record BulkheadProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("64") int maxConcurrent,
        @DefaultValue("0") long maxWaitMs
) {

    public BulkheadProperties {
        if (maxConcurrent < 1) {
            throw new IllegalArgumentException(
                    "utiltools.bulkhead.max-concurrent must be >= 1, got " + maxConcurrent);
        }
        if (maxWaitMs < 0 || maxWaitMs > 60_000L) {
            throw new IllegalArgumentException(
                    "utiltools.bulkhead.max-wait-ms must be between 0 and 60000, got " + maxWaitMs);
        }
    }
}
