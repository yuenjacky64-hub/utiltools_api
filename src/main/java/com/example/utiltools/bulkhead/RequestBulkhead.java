package com.example.utiltools.bulkhead;

import java.util.Optional;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.springframework.stereotype.Component;

/**
 * The single process-wide admission primitive for inbound {@code /api/v1/utils/*} requests.
 *
 * <p>All mutable bulkhead state lives here so the filter and the status endpoint can never
 * disagree: one fair {@link Semaphore} sized to {@code maxConcurrent}, one {@code waiting} gauge and
 * the {@code admittedTotal}/{@code rejectedTotal} counters. A fair semaphore is deliberate — a fresh
 * request may not barge past an already-waiting one, so a released permit is handed to a waiter
 * instead of the next arrival.</p>
 *
 * <p>{@code INV-BULKHEAD-1}: at no instant may more than {@code maxConcurrent} admitted requests hold
 * a permit, every admitted request releases exactly once ({@link Permit#release()} is idempotent),
 * and a rejected attempt never acquires or leaks a permit.</p>
 */
@Component
public class RequestBulkhead {

    /** Stable error code carried by every bulkhead rejection. */
    public static final String BULKHEAD_FULL = "BULKHEAD_FULL";

    private final BulkheadProperties properties;
    private final int maxConcurrent;
    private final Semaphore permits;
    private final AtomicInteger waiting = new AtomicInteger();
    private final AtomicLong admittedTotal = new AtomicLong();
    private final AtomicLong rejectedTotal = new AtomicLong();

    public RequestBulkhead(BulkheadProperties properties) {
        this.properties = properties;
        this.maxConcurrent = properties.maxConcurrent();
        this.permits = new Semaphore(maxConcurrent, true);
    }

    /**
     * Read-only view of the bulkhead, as of the call. Values are not a transactional snapshot.
     *
     * @param enabled       whether the bulkhead gate is switched on
     * @param maxConcurrent configured instantaneous admission bound
     * @param maxWaitMs     configured bounded wait for a permit
     * @param active        permits currently held ({@code maxConcurrent - available})
     * @param available     permits free right now
     * @param waiting       attempts currently waiting for a permit
     * @param admittedTotal admissions granted since start-up
     * @param rejectedTotal admissions refused since start-up
     */
    public record Snapshot(boolean enabled, int maxConcurrent, long maxWaitMs, int active,
                           int available, int waiting, long admittedTotal, long rejectedTotal) {
    }

    /**
     * Attempts to admit one request, waiting at most {@code maxWaitMs}.
     *
     * @return a {@link Permit} the caller must release exactly once, or empty when the attempt was
     *         rejected (timeout or interruption). A rejected attempt holds no permit.
     */
    public Optional<Permit> tryAdmit() {
        long maxWaitMs = properties.maxWaitMs();
        waiting.incrementAndGet();
        boolean acquired;
        try {
            // maxWaitMs == 0 takes the non-timed path: it rejects immediately and never queues.
            acquired = maxWaitMs <= 0L ? permits.tryAcquire() : acquireWithin(maxWaitMs);
        } finally {
            waiting.decrementAndGet();
        }
        if (!acquired) {
            rejectedTotal.incrementAndGet();
            return Optional.empty();
        }
        admittedTotal.incrementAndGet();
        return Optional.of(new Permit(permits));
    }

    /** Read-only counters and gauge; never acquires, releases or mutates anything. */
    public Snapshot snapshot() {
        int available = Math.min(maxConcurrent, Math.max(0, permits.availablePermits()));
        int active = maxConcurrent - available;
        return new Snapshot(properties.enabled(), maxConcurrent, properties.maxWaitMs(), active,
                available, waiting.get(), admittedTotal.get(), rejectedTotal.get());
    }

    private boolean acquireWithin(long maxWaitMs) {
        try {
            return permits.tryAcquire(maxWaitMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ex) {
            // Restore the flag so the interruption is not swallowed, and leak no permit.
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * Handle for one held permit. {@link #release()} is idempotent: only the winning compare-and-set
     * returns the permit to the semaphore, so the synchronous path, the async listener and the
     * registration-race fallback may all call it at most once effectively.
     */
    public static final class Permit {

        private final Semaphore permits;
        private final AtomicBoolean released = new AtomicBoolean();

        private Permit(Semaphore permits) {
            this.permits = permits;
        }

        public void release() {
            if (released.compareAndSet(false, true)) {
                permits.release();
            }
        }

        public boolean isReleased() {
            return released.get();
        }
    }
}
