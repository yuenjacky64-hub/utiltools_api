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
 *
 * <p>{@code max-concurrent-per-client} bounds how many of the instantaneous permits one normalized
 * client key may hold at the same time: {@code 0} (the default) disables the bound and keeps the
 * work-conserving behaviour where one active client may hold every free permit; a value in
 * {@code 1..max-concurrent} caps one client at that many concurrent permits while leaving the
 * remaining permits to the other clients.</p>
 *
 * <p>The {@code quarantine-*} block configures the per-client quarantine machine: only an attempt that
 * entered a wait lane and lost its bounded wait counts towards {@code quarantine-threshold}, an
 * {@code OPEN} client fails fast for {@code quarantine-cooldown-ms}, then exactly one
 * {@code HALF_OPEN} probe is admitted. {@code quarantine-max-tracked-clients} bounds the registry
 * (a full registry of quarantined clients refuses new registrations rather than evicting live state)
 * and {@code quarantine-transition-log-capacity} bounds the transition log.</p>
 */
@ConfigurationProperties(prefix = "utiltools.bulkhead")
public record BulkheadProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("64") int maxConcurrent,
        @DefaultValue("0") long maxWaitMs,
        @DefaultValue("true") boolean perClientFairness,
        @DefaultValue("true") boolean quarantineEnabled,
        @DefaultValue("3") int quarantineThreshold,
        @DefaultValue("30000") long quarantineCooldownMs,
        @DefaultValue("1024") int quarantineMaxTrackedClients,
        @DefaultValue("128") int quarantineTransitionLogCapacity,
        @DefaultValue("0") int maxConcurrentPerClient
) {

    /**
     * Three-argument form kept source-compatible for existing callers and tests; per-client fairness
     * and the whole quarantine block default to their bound defaults.
     */
    public BulkheadProperties(boolean enabled, int maxConcurrent, long maxWaitMs) {
        this(enabled, maxConcurrent, maxWaitMs, true, true, 3, 30_000L, 1_024, 128, 0);
    }

    /**
     * Four-argument form kept source-compatible for existing callers and tests; the quarantine block
     * defaults to its bound defaults.
     */
    public BulkheadProperties(boolean enabled, int maxConcurrent, long maxWaitMs,
                              boolean perClientFairness) {
        this(enabled, maxConcurrent, maxWaitMs, perClientFairness, true, 3, 30_000L, 1_024, 128, 0);
    }

    /**
     * Nine-argument form kept source-compatible for the existing canonical call sites: the per-client
     * concurrency cap defaults to {@code 0} (no per-client cap).
     */
    public BulkheadProperties(boolean enabled, int maxConcurrent, long maxWaitMs,
                              boolean perClientFairness, boolean quarantineEnabled,
                              int quarantineThreshold, long quarantineCooldownMs,
                              int quarantineMaxTrackedClients,
                              int quarantineTransitionLogCapacity) {
        this(enabled, maxConcurrent, maxWaitMs, perClientFairness, quarantineEnabled,
                quarantineThreshold, quarantineCooldownMs, quarantineMaxTrackedClients,
                quarantineTransitionLogCapacity, 0);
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
        if (maxConcurrentPerClient < 0 || maxConcurrentPerClient > maxConcurrent) {
            throw new IllegalArgumentException(
                    "utiltools.bulkhead.max-concurrent-per-client must be 0 (no per-client cap) or "
                            + "between 1 and " + maxConcurrent + ", got " + maxConcurrentPerClient);
        }
        if (quarantineThreshold < 1 || quarantineThreshold > 100) {
            throw new IllegalArgumentException(
                    "utiltools.bulkhead.quarantine-threshold must be between 1 and 100, got "
                            + quarantineThreshold);
        }
        if (quarantineCooldownMs < 0L || quarantineCooldownMs > 3_600_000L) {
            throw new IllegalArgumentException(
                    "utiltools.bulkhead.quarantine-cooldown-ms must be between 0 and 3600000, got "
                            + quarantineCooldownMs);
        }
        if (quarantineMaxTrackedClients < 1 || quarantineMaxTrackedClients > 100_000) {
            throw new IllegalArgumentException(
                    "utiltools.bulkhead.quarantine-max-tracked-clients must be between 1 and 100000, got "
                            + quarantineMaxTrackedClients);
        }
        if (quarantineTransitionLogCapacity < 1 || quarantineTransitionLogCapacity > 4_096) {
            throw new IllegalArgumentException(
                    "utiltools.bulkhead.quarantine-transition-log-capacity must be between 1 and 4096, got "
                            + quarantineTransitionLogCapacity);
        }
    }
}
