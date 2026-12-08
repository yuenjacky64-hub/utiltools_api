package com.example.utiltools.bulkhead;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Configuration surface for the process-wide inbound request bulkhead.
 *
 * <p>Defaults are deliberately non-blocking for an unauthenticated public API: the gate is on, the
 * bound is wide enough for the servlet pool, and {@code max-wait-ms=0} rejects instead of parking a
 * worker thread. Both numeric bounds are validated here so a misconfiguration fails application
 * startup rather than surfacing as a runtime surprise.</p>
 *
 * <p>{@code per-client-fairness} selects the admission order: on (the default) a round-robin selector
 * admits one waiter per client lane per round, so a single caller with a deep backlog cannot starve a
 * newly arriving caller; off, every caller shares one arrival-ordered FIFO lane — the previous global
 * ordering — with identical accounting.</p>
 */
@ConfigurationProperties(prefix = "utiltools.bulkhead")
public record BulkheadProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("64") int maxConcurrent,
        @DefaultValue("0") long maxWaitMs,
        @DefaultValue("true") boolean perClientFairness
) {

    /**
     * Three-argument form kept source-compatible for existing callers and tests; per-client fairness
     * defaults to on, matching the bound property default.
     */
    public BulkheadProperties(boolean enabled, int maxConcurrent, long maxWaitMs) {
        this(enabled, maxConcurrent, maxWaitMs, true);
    }

    @ConstructorBinding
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
