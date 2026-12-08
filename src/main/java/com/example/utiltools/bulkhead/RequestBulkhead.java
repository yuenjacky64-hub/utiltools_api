package com.example.utiltools.bulkhead;

import java.util.ArrayDeque;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

import org.springframework.stereotype.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.example.utiltools.ratelimit.ClientKeyResolver;

/**
 * Process-wide inbound request bulkhead with client-fair admission.
 *
 * <p>Admission decisions depend on <em>which</em> client is waiting, so a {@link java.util.concurrent.Semaphore}
 * cannot be the decision point: {@code release()} hands the permit to a waiter chosen by the
 * semaphore's own queue, and a single caller holding every permit could then keep a deep global
 * backlog in front of every other caller. Instead this class owns one {@link ReentrantLock}, an
 * explicit {@code active} permit count, bounded per-client FIFO wait lanes and a round-robin selector
 * that is the sole author of every grant.</p>
 *
 * <p>Invariant INV-BULKHEAD-FAIR: a served lane is rotated to the tail, so while two or more client
 * lanes are waiting no client gets a second admission before every other waiting client has had a
 * turn; when it is the only non-empty lane it is always the head, so one active client may hold every
 * free permit (work-conserving). A lane exists only while its queue is non-empty, so per-client state
 * is bounded by the number of threads actually waiting, never by caller-supplied keys.</p>
 *
 * <p>With {@code utiltools.bulkhead.per-client-fairness=false} every caller is enqueued in a single
 * arrival-ordered lane, which reproduces the previous global FIFO ordering exactly, using the same
 * accounting.</p>
 */
@Component
public class RequestBulkhead {

    private static final Logger log = LoggerFactory.getLogger(RequestBulkhead.class);

    /** Stable error code published on the 429 rejection envelope. */
    public static final String BULKHEAD_FULL = "BULKHEAD_FULL";

    /**
     * Lane key used when per-client fairness is disabled: one arrival-ordered lane for every caller,
     * i.e. the previous global FIFO admission order.
     */
    static final String LEGACY_LANE_KEY = "*";

    private final BulkheadProperties properties;
    private final int maxConcurrent;
    private final boolean perClientFairness;
    private final ReentrantLock lock = new ReentrantLock();
    private final ArrayDeque<Lane> lanes = new ArrayDeque<>();
    private int active;
    private int waiting;
    private final AtomicLong admittedTotal = new AtomicLong();
    private final AtomicLong rejectedTotal = new AtomicLong();

    public RequestBulkhead(BulkheadProperties properties) {
        this.properties = properties;
        this.maxConcurrent = properties.maxConcurrent();
        this.perClientFairness = properties.perClientFairness();
    }

    /**
     * Admission attempt without a client identity: treated as {@link ClientKeyResolver#UNKNOWN_CLIENT}.
     *
     * @return a permit when admitted, or empty when rejected or timed out
     */
    public Optional<Permit> tryAdmit() {
        return tryAdmit(ClientKeyResolver.UNKNOWN_CLIENT);
    }

    /**
     * Client-fair admission attempt.
     *
     * @param clientKey identity of the caller, resolved from the same rule the rate limiter uses; a
     *                  {@code null} or blank key is normalized to {@link ClientKeyResolver#UNKNOWN_CLIENT}
     * @return a permit when admitted, or empty when the bounded wait expires, the caller is
     *         interrupted, or the bulkhead is full and does not queue
     */
    public Optional<Permit> tryAdmit(String clientKey) {
        String laneKey = laneKey(clientKey);
        long maxWaitNanos = TimeUnit.MILLISECONDS.toNanos(properties.maxWaitMs());
        lock.lock();
        try {
            if (maxWaitNanos <= 0L) {
                // Reject-instead-of-park path: never inserts a lane, never queues.
                if (active < maxConcurrent) {
                    active++;
                    admittedTotal.incrementAndGet();
                    return Optional.of(new Permit(this));
                }
                rejectedTotal.incrementAndGet();
                return Optional.empty();
            }

            Waiter waiter = new Waiter(laneFor(laneKey), lock.newCondition());
            waiter.lane.queue.addLast(waiter);
            waiting++;
            drain();
            if (waiter.state == State.GRANTED) {
                return Optional.of(new Permit(this));
            }

            long remainingNanos = maxWaitNanos;
            for (;;) {
                // A grant that lands exactly at the deadline wins: state is tested before the clock.
                if (waiter.state == State.GRANTED) {
                    return Optional.of(new Permit(this));
                }
                if (remainingNanos <= 0L) {
                    cancel(waiter);
                    return Optional.empty();
                }
                try {
                    remainingNanos = waiter.signal.awaitNanos(remainingNanos);
                } catch (InterruptedException ex) {
                    if (waiter.state == State.GRANTED) {
                        // The grant won the race: the permit is ours, so never remove the waiter.
                        Thread.currentThread().interrupt();
                        return Optional.of(new Permit(this));
                    }
                    cancel(waiter);
                    Thread.currentThread().interrupt();
                    return Optional.empty();
                }
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * Read-only snapshot of the bulkhead.
     *
     * @return current counters plus the number of client lanes currently waiting
     */
    public Snapshot snapshot() {
        lock.lock();
        try {
            int available = maxConcurrent - active;
            if (available < 0) {
                // An over-admission is an accounting bug: keep the documented non-negative field
                // honest, but make the violation audible instead of hiding it behind a clamp.
                log.warn("bulkhead active permits ({}) exceed maxConcurrent ({}); available clamped to 0",
                        active, maxConcurrent);
                available = 0;
            }
            return new Snapshot(properties.enabled(), maxConcurrent, properties.maxWaitMs(), active,
                    available, waiting, admittedTotal.get(), rejectedTotal.get(), lanes.size(),
                    perClientFairness);
        } finally {
            lock.unlock();
        }
    }

    private String laneKey(String clientKey) {
        if (!perClientFairness) {
            return LEGACY_LANE_KEY;
        }
        return clientKey == null || clientKey.isBlank()
                ? ClientKeyResolver.UNKNOWN_CLIENT
                : clientKey;
    }

    private Lane laneFor(String key) {
        for (Lane lane : lanes) {
            if (lane.key.equals(key)) {
                return lane;
            }
        }
        Lane lane = new Lane(key);
        lanes.addLast(lane);
        return lane;
    }

    /**
     * The single grant site: called only under {@link #lock}.
     *
     * <p>One iteration admits at most one waiter, so one release can never admit two waiters for the
     * same permit, and the loop stops the moment {@code active} reaches {@code maxConcurrent}.</p>
     */
    private void drain() {
        while (active < maxConcurrent && !lanes.isEmpty()) {
            Lane lane = lanes.pollFirst();
            Waiter waiter = lane.queue.pollFirst();
            if (waiter == null) {
                // Empty lanes never live in `lanes`; defensive only.
                continue;
            }
            waiter.state = State.GRANTED;
            active++;
            admittedTotal.incrementAndGet();
            waiting--;
            if (!lane.queue.isEmpty()) {
                // Rotate: a served lane cannot be selected again until every other lane had a turn.
                lanes.addLast(lane);
            }
            waiter.signal.signal();
        }
    }

    /** Removes a still-waiting waiter from its lane exactly once; called only under {@link #lock}. */
    private void cancel(Waiter waiter) {
        if (waiter.state != State.WAITING) {
            // A granted waiter is already out of its lane and owns a permit: never remove it.
            return;
        }
        waiter.state = State.CANCELLED;
        Lane lane = waiter.lane;
        lane.queue.remove(waiter);
        if (lane.queue.isEmpty()) {
            lanes.remove(lane);
        }
        waiting--;
        rejectedTotal.incrementAndGet();
    }

    /** Releases one held permit and lets the selector admit the next eligible client. */
    private void releasePermit() {
        lock.lock();
        try {
            if (active > 0) {
                active--;
            } else {
                // The bound is kept, but an underflow means a permit was released without ever
                // being counted: surface it at debug level instead of hiding the accounting bug.
                log.debug("bulkhead permit released with no active permit held; active stays {}", active);
            }
            drain();
        } finally {
            lock.unlock();
        }
    }

    private enum State {
        WAITING, GRANTED, CANCELLED
    }

    /** One client's FIFO wait lane; exists in {@code lanes} only while its queue is non-empty. */
    private static final class Lane {

        private final String key;
        private final ArrayDeque<Waiter> queue = new ArrayDeque<>();

        private Lane(String key) {
            this.key = key;
        }
    }

    /** One queued admission attempt. {@code GRANTED} and {@code CANCELLED} are terminal. */
    private static final class Waiter {

        private final Lane lane;
        private final Condition signal;
        private State state = State.WAITING;

        private Waiter(Lane lane, Condition signal) {
            this.lane = lane;
            this.signal = signal;
        }
    }

    /**
     * Aggregate, identity-free view of the bulkhead.
     *
     * @param enabled          whether the gate is switched on
     * @param maxConcurrent    configured instantaneous admission bound
     * @param maxWaitMs        configured bounded wait for a permit
     * @param active           permits held right now
     * @param available        permits free right now ({@code maxConcurrent - active})
     * @param waiting          admission attempts currently waiting for a permit
     * @param admittedTotal    admissions granted since start-up
     * @param rejectedTotal    admissions refused since start-up
     * @param waitingClients   number of client lanes currently waiting (a count, never keys)
     * @param perClientFairness whether the round-robin selector is active
     */
    public record Snapshot(boolean enabled, int maxConcurrent, long maxWaitMs, int active,
                           int available, int waiting, long admittedTotal, long rejectedTotal,
                           int waitingClients, boolean perClientFairness) {
    }

    /**
     * A granted admission. {@link #release()} is idempotent: at most one {@code active--} and at most
     * one selector wake-up happen per permit, whatever the completion path.
     */
    public static final class Permit {

        private final RequestBulkhead bulkhead;
        private final AtomicBoolean released = new AtomicBoolean();

        private Permit(RequestBulkhead bulkhead) {
            this.bulkhead = bulkhead;
        }

        /** Releases the permit; later calls are no-ops. */
        public void release() {
            if (released.compareAndSet(false, true)) {
                bulkhead.releasePermit();
            }
        }

        /** @return whether this permit has already been released */
        public boolean isReleased() {
            return released.get();
        }
    }
}
