package com.example.utiltools.bulkhead;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.example.utiltools.ratelimit.ClientKeyResolver;

/**
 * Process-wide inbound request bulkhead with client-fair admission and a bounded per-client
 * quarantine machine.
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
 * <p>Invariant INV-BULKHEAD-CAP: when {@code utiltools.bulkhead.max-concurrent-per-client} is
 * positive, a normalized client key may hold at most that many permits at once. The bound is decided
 * under the same monitor as global admission: a capped client is refused (when no queueing) or stays
 * parked in its own lane without consuming a permit, and its lane is skipped — not dropped — by the
 * round-robin selector until a permit release lowers its count. The per-client count map holds only
 * clients currently holding a permit, so it is bounded by live permits, never by caller-supplied
 * keys. With {@code 0} (the default) the bound is disabled and the work-conserving behaviour above
 * is unchanged.</p>
 *
 * <p>With {@code utiltools.bulkhead.per-client-fairness=false} every caller is enqueued in a single
 * arrival-ordered lane, which reproduces the previous global FIFO ordering exactly, using the same
 * accounting.</p>
 *
 * <p>Quarantine (INV-Q1..INV-Q9) is a plain field of this class mutated only while the same monitor is
 * held, so a quarantine decision can never race a permit grant and no second lock is introduced. It is
 * keyed by the <em>normalised client key</em> — never by the collapsed {@code *} lane key — so turning
 * fairness off cannot turn one noisy caller into a process-wide quarantine. Only an attempt that
 * entered a wait lane and lost its bounded wait (timeout or interrupt) advances the consecutive-timeout
 * counter; a capacity rejection does not, because it is not evidence about the caller. Every time
 * decision reads the injected {@link Clock}, so cooldown is deterministic under test.</p>
 *
 * <p>The operator drain gate (INV-DRAIN-1..4) is four plain fields of this class mutated only under
 * the same monitor, so a suspend, a permit grant and the parked-waiter sweep share one
 * linearization point and no second lock, collection or thread is introduced. While the gate is
 * closed no admission is granted and no waiter is parked; permits granted before the suspend stay
 * valid and release normally, and the sweep fails every parked waiter as {@code DRAINING} without
 * manufacturing quarantine evidence.</p>
 */
@Component
public class RequestBulkhead {

    private static final Logger log = LoggerFactory.getLogger(RequestBulkhead.class);

    /** Stable error code published on the 429 rejection envelope. */
    public static final String BULKHEAD_FULL = "BULKHEAD_FULL";

    /** Stable error code published when the caller is quarantined after repeated wait losses. */
    public static final String BULKHEAD_CLIENT_QUARANTINED = "BULKHEAD_CLIENT_QUARANTINED";

    /** Stable error code published on the 503 envelope while the operator drain gate is closed. */
    public static final String BULKHEAD_DRAINING = "BULKHEAD_DRAINING";

    /**
     * Lane key used when per-client fairness is disabled: one arrival-ordered lane for every caller,
     * i.e. the previous global FIFO admission order.
     */
    static final String LEGACY_LANE_KEY = "*";

    private final BulkheadProperties properties;
    private final int maxConcurrent;
    private final int maxConcurrentPerClient;
    private final boolean perClientFairness;
    private final Clock clock;
    private final boolean quarantineEnabled;
    private final int quarantineThreshold;
    private final long quarantineCooldownMs;
    private final int quarantineMaxTrackedClients;
    private final int quarantineTransitionLogCapacity;
    private final ReentrantLock lock = new ReentrantLock();
    private final ArrayDeque<Lane> lanes = new ArrayDeque<>();
    /** Permits currently held per normalized client key; entries are removed at zero. */
    private final Map<String, Integer> clientActive = new LinkedHashMap<>();
    private final Map<String, QuarantineEntry> quarantine = new LinkedHashMap<>();
    private final ArrayDeque<BulkheadQuarantineTransition> transitions = new ArrayDeque<>();
    private int active;
    private int waiting;
    private long operatorResetCount;
    /**
     * Operator drain gate (REQ-02): four plain fields, read and written only while {@link #lock} is
     * held, so a suspend, a permit grant and a parked-waiter sweep share one linearization point.
     * No new collection, no second lock: the gate is O(1) state independent of the client count.
     */
    private boolean draining;
    private String drainId;
    private Instant drainedAt;
    private String drainReason;
    private final AtomicLong admittedTotal = new AtomicLong();
    private final AtomicLong rejectedTotal = new AtomicLong();

    /**
     * Spring-wired form: the production clock is {@link Clock#systemUTC()}. Annotated explicitly
     * because the class has a second (test-facing) constructor and component scanning would
     * otherwise find no candidate.
     */
    @Autowired
    public RequestBulkhead(BulkheadProperties properties) {
        this(properties, Clock.systemUTC());
    }

    /**
     * @param properties bulkhead configuration
     * @param clock      clock used for every quarantine time decision; injected so cooldown and
     *                   {@code Retry-After} are deterministic under test
     */
    public RequestBulkhead(BulkheadProperties properties, Clock clock) {
        this.properties = properties;
        this.maxConcurrent = properties.maxConcurrent();
        this.maxConcurrentPerClient = properties.maxConcurrentPerClient();
        this.perClientFairness = properties.perClientFairness();
        this.clock = Objects.requireNonNull(clock, "clock");
        this.quarantineEnabled = properties.quarantineEnabled();
        this.quarantineThreshold = properties.quarantineThreshold();
        this.quarantineCooldownMs = properties.quarantineCooldownMs();
        this.quarantineMaxTrackedClients = properties.quarantineMaxTrackedClients();
        this.quarantineTransitionLogCapacity = properties.quarantineTransitionLogCapacity();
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
     * Client-fair admission attempt preserving the original {@link Optional} contract.
     *
     * @param clientKey identity of the caller, resolved from the same rule the rate limiter uses; a
     *                  {@code null} or blank key is normalized to {@link ClientKeyResolver#UNKNOWN_CLIENT}
     * @return a permit when admitted, or empty when the bounded wait expires, the caller is
     *         interrupted, the bulkhead is full and does not queue, or the caller is quarantined
     */
    public Optional<Permit> tryAdmit(String clientKey) {
        Admission admission = admit(clientKey);
        return admission.outcome() == Admission.Outcome.ADMITTED
                ? Optional.of(admission.permit())
                : Optional.empty();
    }

    /**
     * Admission attempt that reports <em>why</em> it did or did not admit.
     *
     * @param clientKey identity of the caller; a {@code null} or blank key is normalized to
     *                  {@link ClientKeyResolver#UNKNOWN_CLIENT}
     * @return {@code ADMITTED} with a permit, {@code FULL} when no permit was available, or
     *         {@code CLIENT_QUARANTINED} with the opaque id, the retry delay and the threshold
     */
    public Admission admit(String clientKey) {
        String quarantineKey = quarantineKey(clientKey);
        String laneKey = laneKey(clientKey);
        long maxWaitNanos = TimeUnit.MILLISECONDS.toNanos(properties.maxWaitMs());
        Instant now = quarantineEnabled ? clock.instant() : null;
        lock.lock();
        try {
            // INV-DRAIN-1: the drain gate is the FIRST statement after the monitor is taken, ahead of
            // the quarantine lookup, the capacity decision and the wait lane. A closed gate therefore
            // never grants a permit, never parks a waiter and never manufactures quarantine evidence.
            if (draining) {
                rejectedTotal.incrementAndGet();
                return Admission.draining();
            }
            QuarantineEntry entry = quarantineEnabled ? quarantine.get(quarantineKey) : null;
            boolean probeEligible = false;
            if (entry != null) {
                if (entry.state == BulkheadQuarantineState.HALF_OPEN) {
                    // Exactly one probe is live: every other attempt fails fast for the remaining cooldown.
                    rejectedTotal.incrementAndGet();
                    return Admission.quarantined(entry.quarantineId,
                            retryAfterSeconds(entry.nextProbeAt, now), quarantineThreshold);
                }
                if (entry.state == BulkheadQuarantineState.OPEN) {
                    if (entry.nextProbeAt != null && now.isBefore(entry.nextProbeAt)) {
                        rejectedTotal.incrementAndGet();
                        return Admission.quarantined(entry.quarantineId,
                                retryAfterSeconds(entry.nextProbeAt, now), quarantineThreshold);
                    }
                    probeEligible = true;
                }
            }

            if (maxWaitNanos <= 0L) {
                // Reject-instead-of-park path: never inserts a lane, never queues.
                if (active < maxConcurrent && clientBelowCap(quarantineKey)) {
                    active++;
                    clientActive.merge(quarantineKey, 1, Integer::sum);
                    admittedTotal.incrementAndGet();
                    if (probeEligible) {
                        long generation = beginProbe(entry, now);
                        closeAfterSucceededProbe(entry, generation, clock.instant());
                    } else if (entry != null && entry.state == BulkheadQuarantineState.CLOSED
                            && entry.consecutiveFailures > 0) {
                        entry.consecutiveFailures = 0;
                    }
                    return Admission.admitted(new Permit(this, quarantineKey));
                }
                rejectedTotal.incrementAndGet();
                return Admission.full();
            }

            long probeGeneration = probeEligible ? beginProbe(entry, now) : 0L;
            Waiter waiter = new Waiter(laneFor(laneKey), lock.newCondition(), quarantineKey,
                    probeGeneration);
            waiter.lane.queue.addLast(waiter);
            waiting++;
            drain();
            if (waiter.state == State.GRANTED) {
                return Admission.admitted(waiter.grantedPermit);
            }

            long remainingNanos = maxWaitNanos;
            for (;;) {
                // A grant that lands exactly at the deadline wins: state is tested before the clock.
                if (waiter.state == State.GRANTED) {
                    return Admission.admitted(waiter.grantedPermit);
                }
                if (waiter.state == State.DRAINED) {
                    // A suspend swept this waiter: it was already counted and signalled there, so the
                    // wait-loss path (cancel/onWaitLoss) must not run a second time.
                    return Admission.draining();
                }
                if (remainingNanos <= 0L) {
                    cancel(waiter);
                    return Admission.full();
                }
                try {
                    remainingNanos = waiter.signal.awaitNanos(remainingNanos);
                } catch (InterruptedException ex) {
                    if (waiter.state == State.GRANTED) {
                        // The grant won the race: the permit is ours, so never remove the waiter.
                        Thread.currentThread().interrupt();
                        return Admission.admitted(waiter.grantedPermit);
                    }
                    if (waiter.state == State.DRAINED) {
                        // Same rule as above: the sweep owns the accounting for this waiter.
                        Thread.currentThread().interrupt();
                        return Admission.draining();
                    }
                    cancel(waiter);
                    Thread.currentThread().interrupt();
                    return Admission.full();
                }
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * Read-only snapshot of the bulkhead.
     *
     * @return current counters, the number of client lanes currently waiting, and the quarantine
     *         aggregates
     */
    public Snapshot snapshot() {
        lock.lock();
        try {
            int available = maxConcurrent - active;
            if (available < 0) {
                // The bulkhead never admits past maxConcurrent, so a negative figure is a bug. Stay
                // honest, but make the violation audible instead of hiding it behind a clamp.
                log.warn("bulkhead active permits ({}) exceed maxConcurrent ({}); available clamped to 0",
                        active, maxConcurrent);
                available = 0;
            }
            int quarantinedClients = 0;
            int halfOpenClients = 0;
            for (QuarantineEntry entry : quarantine.values()) {
                if (entry.state == BulkheadQuarantineState.OPEN) {
                    quarantinedClients++;
                } else if (entry.state == BulkheadQuarantineState.HALF_OPEN) {
                    halfOpenClients++;
                }
            }
            return new Snapshot(properties.enabled(), maxConcurrent, properties.maxWaitMs(), active,
                    available, waiting, admittedTotal.get(), rejectedTotal.get(), lanes.size(),
                    perClientFairness, quarantinedClients, halfOpenClients, quarantine.size(),
                    operatorResetCount, maxConcurrentPerClient, draining, drainId, drainedAt,
                    drainReason);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Read-only view of the operator drain gate plus the live admission counts (REQ-01).
     *
     * <p>Mutates nothing, consumes nothing and grants nothing, so the operator route is safe to poll
     * during an incident.</p>
     *
     * @return the live gate ({@code draining}, {@code drainId}, {@code drainedAt}, {@code reason})
     *         with {@code active}, {@code waiting} and {@code maxConcurrent}
     */
    public BulkheadDrainGateResponse drainGate() {
        lock.lock();
        try {
            return gateResponse();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Closes the drain gate and fails every parked waiter quarantine-safely (REQ-02, REQ-03).
     *
     * <p>Under the one monitor: the gate is set, then every parked waiter is removed from its lane,
     * counted once in {@code rejectedTotal} and signalled to return {@code DRAINING}. The wait-loss
     * path is deliberately not called: a drain is an operator decision, not evidence about the
     * caller, so no {@code consecutiveFailures} counter moves, no quarantine opens and no timeout
     * transition is journalled. A waiter that had claimed the {@code HALF_OPEN} probe returns its
     * entry to the exact pre-probe {@code OPEN} state.</p>
     *
     * @param reason the operator's reason, already validated as 1..200 printable characters
     * @return the closed gate snapshot (with the one-time {@code drainId}) and the live counts
     * @throws BulkheadDrainConflictException with {@code ALREADY_DRAINING} when a gate is active
     */
    public BulkheadDrainGateResponse suspendDrain(String reason) {
        lock.lock();
        try {
            if (draining) {
                throw BulkheadDrainConflictException.alreadyDraining(drainedAt);
            }
            draining = true;
            drainId = UUID.randomUUID().toString();
            drainedAt = clock.instant();
            drainReason = reason;
            // INV-DRAIN-3: the sweep empties every lane, so no waiter can be parked while closed.
            // Draining the lane list head-first disturbs no surviving state: nothing survives.
            while (!lanes.isEmpty()) {
                Lane lane = lanes.pollFirst();
                Waiter waiter;
                while ((waiter = lane.queue.pollFirst()) != null) {
                    waiter.state = State.DRAINED;
                    waiting--;
                    rejectedTotal.incrementAndGet();
                    restoreProbeFence(waiter);
                    waiter.signal.signal();
                }
            }
            return gateResponse();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Reopens the drain gate with the one-time token handed out by {@link #suspendDrain(String)}
     * (REQ-04).
     *
     * <p>The token is retired with the gate, so replaying it answers {@code NOT_DRAINING}; a resume
     * that does not match the live token answers {@code TOKEN_MISMATCH}. Both refusals mutate
     * nothing. A success clears the gate and touches neither the active permits, the quarantine
     * registry nor any counter: admission reopens immediately.</p>
     *
     * @param drainId the live one-time token
     * @return the released gate snapshot with the live counts
     * @throws BulkheadDrainConflictException with {@code NOT_DRAINING} or {@code TOKEN_MISMATCH}
     */
    public BulkheadDrainGateResponse resumeDrain(String drainId) {
        lock.lock();
        try {
            if (!draining) {
                throw BulkheadDrainConflictException.notDraining();
            }
            if (drainId == null || this.drainId == null || !this.drainId.equals(drainId)) {
                throw BulkheadDrainConflictException.tokenMismatch(drainedAt);
            }
            draining = false;
            this.drainId = null;
            drainedAt = null;
            drainReason = null;
            // Defensive: INV-DRAIN-3 guarantees no lane can be non-empty here, so this grants nothing.
            drain();
            return gateResponse();
        } finally {
            lock.unlock();
        }
    }

    /** The gate projection; called only under {@link #lock}. */
    private BulkheadDrainGateResponse gateResponse() {
        return new BulkheadDrainGateResponse(draining, drainId, drainedAt, drainReason, active,
                waiting, maxConcurrent);
    }

    /**
     * Returns a swept {@code HALF_OPEN} probe waiter's entry to its exact pre-probe {@code OPEN}
     * state: the probe generation is orphaned so its late outcome is ignored, while
     * {@code quarantineId}, {@code openedAt}, {@code nextProbeAt} and {@code consecutiveFailures}
     * stay byte-identical. Called only under {@link #lock} from the suspend sweep; no transition is
     * journalled because a drain makes no quarantine decision.
     */
    private void restoreProbeFence(Waiter waiter) {
        if (!quarantineEnabled || waiter.probeGeneration <= 0L) {
            return;
        }
        QuarantineEntry entry = quarantine.get(waiter.quarantineKey);
        if (entry == null) {
            return;
        }
        if (entry.state == BulkheadQuarantineState.HALF_OPEN
                && entry.halfOpenGeneration == waiter.probeGeneration) {
            entry.state = BulkheadQuarantineState.OPEN;
            entry.halfOpenGeneration = 0L;
            entry.probeGeneration++;
        }
    }

    /**
     * Package-private test seam: a copy of the per-client active permit counts.
     *
     * @return immutable view of the per-client active counts, keyed by normalized client key; never
     *         an empty-valued entry, and its values sum to {@link Snapshot#active()}
     */
    Map<String, Integer> clientActiveCounts() {
        lock.lock();
        try {
            return Map.copyOf(clientActive);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Bounded, read-only view of the quarantine registry and its transition log.
     *
     * @return quarantined clients newest-open first plus the newest-first transition log; mutates
     *         nothing, so the operator route is safe to poll during an incident
     */
    public BulkheadQuarantineListResponse quarantineListing() {
        lock.lock();
        try {
            List<BulkheadQuarantineEntry> entries = new ArrayList<>();
            int quarantinedClients = 0;
            int halfOpenClients = 0;
            for (QuarantineEntry entry : quarantine.values()) {
                if (entry.state == BulkheadQuarantineState.OPEN) {
                    quarantinedClients++;
                } else if (entry.state == BulkheadQuarantineState.HALF_OPEN) {
                    halfOpenClients++;
                }
                if (entry.state != BulkheadQuarantineState.CLOSED) {
                    entries.add(new BulkheadQuarantineEntry(entry.quarantineId, entry.state,
                            entry.consecutiveFailures, entry.openedAt, entry.nextProbeAt,
                            entry.halfOpenGeneration != 0L));
                }
            }
            entries.sort(Comparator.comparing(BulkheadQuarantineEntry::openedAt,
                    Comparator.nullsLast(Comparator.reverseOrder())));
            return new BulkheadQuarantineListResponse(quarantine.size(), quarantinedClients,
                    halfOpenClients, quarantineThreshold, quarantineCooldownMs, operatorResetCount,
                    List.copyOf(entries), List.copyOf(new ArrayList<>(transitions)));
        } finally {
            lock.unlock();
        }
    }

    /**
     * Fenced operator reset of one quarantine entry.
     *
     * <p>The fence order is id, state, counter, then live probe. Any refusal leaves the entry, the
     * counters, the probe generation and the transition log untouched. A successful reset retires the
     * id, so replaying the same request is a {@code 404} rather than a second success.</p>
     *
     * @param quarantineId                opaque id from the listing
     * @param expectedState               state the operator believes is live
     * @param expectedConsecutiveFailures counter the operator believes is live
     * @return the reset outcome
     * @throws BulkheadQuarantineNotFoundException when the id resolves to no live quarantine
     * @throws BulkheadQuarantineConflictException when the state, the counter or a live probe refuses
     */
    public BulkheadQuarantineResetResponse resetQuarantine(String quarantineId,
                                                           BulkheadQuarantineState expectedState,
                                                           int expectedConsecutiveFailures) {
        lock.lock();
        try {
            QuarantineEntry entry = findLiveEntry(quarantineId);
            if (entry == null) {
                throw new BulkheadQuarantineNotFoundException(quarantineId);
            }
            if (expectedState == null || entry.state != expectedState) {
                throw new BulkheadQuarantineConflictException(quarantineId, entry.state,
                        entry.consecutiveFailures, expectedConsecutiveFailures,
                        BulkheadQuarantineConflictException.Reason.STATE_MISMATCH);
            }
            if (entry.consecutiveFailures != expectedConsecutiveFailures) {
                throw new BulkheadQuarantineConflictException(quarantineId, entry.state,
                        entry.consecutiveFailures, expectedConsecutiveFailures,
                        BulkheadQuarantineConflictException.Reason.COUNT_MISMATCH);
            }
            if (entry.halfOpenGeneration != 0L) {
                throw new BulkheadQuarantineConflictException(quarantineId, entry.state,
                        entry.consecutiveFailures, expectedConsecutiveFailures,
                        BulkheadQuarantineConflictException.Reason.LIVE_PROBE);
            }
            Instant now = clock.instant();
            BulkheadQuarantineState previousState = entry.state;
            entry.state = BulkheadQuarantineState.CLOSED;
            entry.consecutiveFailures = 0;
            entry.quarantineId = null;
            entry.openedAt = null;
            entry.nextProbeAt = null;
            entry.halfOpenGeneration = 0L;
            // Orphan any in-flight probe outcome: a late grant or a late loss must not resurrect state.
            entry.probeGeneration++;
            operatorResetCount++;
            record(previousState, BulkheadQuarantineState.CLOSED,
                    BulkheadQuarantineTrigger.OPERATOR_RESET, quarantineId, 0, now);
            return new BulkheadQuarantineResetResponse(quarantineId, previousState,
                    BulkheadQuarantineState.CLOSED, 0, operatorResetCount, now);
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

    /**
     * Quarantine key: the normalised client key, never the collapsed {@code *} lane key.
     */
    private String quarantineKey(String clientKey) {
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

    /** Whether the normalized client key may be granted another permit right now. */
    private boolean clientBelowCap(String clientKey) {
        return maxConcurrentPerClient <= 0
                || clientActive.getOrDefault(clientKey, 0) < maxConcurrentPerClient;
    }

    /**
     * The next grantable waiter of one lane: the head when no per-client cap is configured,
     * otherwise the first waiter whose client is below the cap. With fairness on every waiter in a
     * lane shares one client key, so this is the head or nothing; with fairness off it lifts a capped
     * client's waiter out of the shared {@code *} lane's way without removing it from the queue.
     */
    private Waiter eligibleWaiter(Lane lane) {
        if (maxConcurrentPerClient <= 0) {
            return lane.queue.peekFirst();
        }
        for (Waiter waiter : lane.queue) {
            if (clientBelowCap(waiter.quarantineKey)) {
                return waiter;
            }
        }
        return null;
    }

    /**
     * The single grant site: called only under {@link #lock}.
     *
     * <p>One iteration admits at most one waiter, so one release can never admit two waiters for the
     * same permit, and the loop stops the moment {@code active} reaches {@code maxConcurrent}.</p>
     *
     * <p>Each outer iteration probes every live lane at most once, in the existing round-robin
     * order. A lane whose client is at the per-client cap is rotated to the tail without dropping its
     * waiters, so the loop returns with permits still free rather than spinning or stealing the lane's
     * place in the queue; the release that lowers the cap re-runs this method and admits it.</p>
     */
    private void drain() {
        if (draining) {
            // INV-DRAIN-2 defence only: INV-DRAIN-3 keeps every lane empty while the gate is closed,
            // so a release during a drain grants nothing.
            return;
        }
        while (active < maxConcurrent && !lanes.isEmpty()) {
            int probeBudget = lanes.size();
            boolean granted = false;
            while (probeBudget-- > 0) {
                Lane lane = lanes.pollFirst();
                if (lane.queue.isEmpty()) {
                    // Empty lanes never live in `lanes`; defensive only.
                    continue;
                }
                Waiter waiter = eligibleWaiter(lane);
                if (waiter == null) {
                    // Client at the per-client cap: keep its waiters parked, keep its turn.
                    lanes.addLast(lane);
                    continue;
                }
                // The granted waiter leaves its lane; a capped client's waiter skipped over inside the
                // shared "*" lane stays queued in arrival order.
                lane.queue.remove(waiter);
                waiter.state = State.GRANTED;
                active++;
                clientActive.merge(waiter.quarantineKey, 1, Integer::sum);
                admittedTotal.incrementAndGet();
                waiting--;
                if (!lane.queue.isEmpty()) {
                    // Rotate: a served lane cannot be selected again until every other lane had a turn.
                    lanes.addLast(lane);
                }
                waiter.grantedPermit = new Permit(this, waiter.quarantineKey);
                onPermitGranted(waiter);
                waiter.signal.signal();
                granted = true;
                break;
            }
            if (!granted) {
                // No eligible lane: stop, permits may remain free for a client at its cap.
                return;
            }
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
        onWaitLoss(waiter);
    }

    /**
     * A permit was granted: a live probe closes the entry, otherwise a {@code CLOSED} entry's loss
     * streak ends. Called only under {@link #lock}.
     */
    private void onPermitGranted(Waiter waiter) {
        if (!quarantineEnabled) {
            return;
        }
        QuarantineEntry entry = quarantine.get(waiter.quarantineKey);
        if (entry == null) {
            return;
        }
        if (waiter.probeGeneration > 0L) {
            if (entry.state == BulkheadQuarantineState.HALF_OPEN
                    && entry.halfOpenGeneration == waiter.probeGeneration) {
                closeAfterSucceededProbe(entry, waiter.probeGeneration, clock.instant());
            }
            // A stale probe generation is ignored: the permit is still released normally.
            return;
        }
        if (entry.state == BulkheadQuarantineState.CLOSED && entry.consecutiveFailures > 0) {
            entry.consecutiveFailures = 0;
        }
    }

    /**
     * A bounded wait was lost (timeout or interrupt after the lane node existed): count it, and open or
     * re-open the quarantine at the threshold. Called only under {@link #lock}.
     */
    private void onWaitLoss(Waiter waiter) {
        if (!quarantineEnabled) {
            return;
        }
        Instant now = clock.instant();
        QuarantineEntry entry = quarantine.get(waiter.quarantineKey);
        if (waiter.probeGeneration > 0L) {
            if (entry != null && entry.state == BulkheadQuarantineState.HALF_OPEN
                    && entry.halfOpenGeneration == waiter.probeGeneration) {
                entry.consecutiveFailures = saturatedIncrement(entry.consecutiveFailures);
                entry.state = BulkheadQuarantineState.OPEN;
                entry.openedAt = now;
                entry.nextProbeAt = now.plusMillis(quarantineCooldownMs);
                entry.probeGeneration++;
                entry.halfOpenGeneration = 0L;
                record(BulkheadQuarantineState.HALF_OPEN, BulkheadQuarantineState.OPEN,
                        BulkheadQuarantineTrigger.PROBE_TIMED_OUT, entry.quarantineId,
                        entry.consecutiveFailures, now);
            }
            // A stale probe generation is ignored: no state change, no row, no counter change.
            return;
        }
        if (entry == null) {
            entry = register(waiter.quarantineKey);
            if (entry == null) {
                // Registry refused the registration: fail open on tracking, never on admission.
                return;
            }
        }
        if (entry.state != BulkheadQuarantineState.CLOSED) {
            return;
        }
        entry.consecutiveFailures = saturatedIncrement(entry.consecutiveFailures);
        if (entry.consecutiveFailures >= quarantineThreshold) {
            openQuarantine(entry, now);
        }
    }

    /** Registers a fresh {@code CLOSED} entry, evicting the oldest {@code CLOSED} one if needed. */
    private QuarantineEntry register(String key) {
        if (quarantine.size() >= quarantineMaxTrackedClients) {
            Iterator<Map.Entry<String, QuarantineEntry>> iterator = quarantine.entrySet().iterator();
            while (iterator.hasNext()) {
                Map.Entry<String, QuarantineEntry> candidate = iterator.next();
                if (candidate.getValue().state == BulkheadQuarantineState.CLOSED) {
                    iterator.remove();
                    break;
                }
            }
            if (quarantine.size() >= quarantineMaxTrackedClients) {
                // Every tracked client is quarantined: never evict live quarantine state.
                return null;
            }
        }
        QuarantineEntry entry = new QuarantineEntry();
        quarantine.put(key, entry);
        return entry;
    }

    private void openQuarantine(QuarantineEntry entry, Instant now) {
        entry.state = BulkheadQuarantineState.OPEN;
        entry.quarantineId = UUID.randomUUID().toString();
        entry.openedAt = now;
        entry.nextProbeAt = now.plusMillis(quarantineCooldownMs);
        entry.probeGeneration++;
        entry.halfOpenGeneration = 0L;
        record(BulkheadQuarantineState.CLOSED, BulkheadQuarantineState.OPEN,
                BulkheadQuarantineTrigger.TIMEOUT_THRESHOLD, entry.quarantineId,
                entry.consecutiveFailures, now);
    }

    private long beginProbe(QuarantineEntry entry, Instant now) {
        entry.state = BulkheadQuarantineState.HALF_OPEN;
        entry.probeGeneration++;
        entry.halfOpenGeneration = entry.probeGeneration;
        record(BulkheadQuarantineState.OPEN, BulkheadQuarantineState.HALF_OPEN,
                BulkheadQuarantineTrigger.PROBE_GRANTED, entry.quarantineId,
                entry.consecutiveFailures, now);
        return entry.halfOpenGeneration;
    }

    private void closeAfterSucceededProbe(QuarantineEntry entry, long generation, Instant now) {
        if (entry.state != BulkheadQuarantineState.HALF_OPEN
                || entry.halfOpenGeneration != generation) {
            return;
        }
        String quarantineId = entry.quarantineId;
        entry.state = BulkheadQuarantineState.CLOSED;
        entry.consecutiveFailures = 0;
        entry.quarantineId = null;
        entry.openedAt = null;
        entry.nextProbeAt = null;
        entry.halfOpenGeneration = 0L;
        record(BulkheadQuarantineState.HALF_OPEN, BulkheadQuarantineState.CLOSED,
                BulkheadQuarantineTrigger.PROBE_SUCCEEDED, quarantineId, 0, now);
    }

    private QuarantineEntry findLiveEntry(String quarantineId) {
        if (quarantineId == null || quarantineId.isBlank()) {
            return null;
        }
        for (QuarantineEntry entry : quarantine.values()) {
            if (entry.state != BulkheadQuarantineState.CLOSED
                    && quarantineId.equals(entry.quarantineId)) {
                return entry;
            }
        }
        return null;
    }

    private void record(BulkheadQuarantineState fromState, BulkheadQuarantineState toState,
                        BulkheadQuarantineTrigger trigger, String quarantineId,
                        int consecutiveFailures, Instant at) {
        transitions.addFirst(new BulkheadQuarantineTransition(fromState, toState, trigger,
                quarantineId, consecutiveFailures, at));
        while (transitions.size() > quarantineTransitionLogCapacity) {
            transitions.removeLast();
        }
    }

    private static int saturatedIncrement(int value) {
        return value == Integer.MAX_VALUE ? Integer.MAX_VALUE : value + 1;
    }

    /** {@code Math.max(1, ceilDiv(nextProbeAt - now, 1000))}: always a positive integer. */
    private static long retryAfterSeconds(Instant nextProbeAt, Instant now) {
        if (nextProbeAt == null || now == null) {
            return 1L;
        }
        long millis = Duration.between(now, nextProbeAt).toMillis();
        if (millis <= 0L) {
            return 1L;
        }
        return Math.max(1L, (millis + 999L) / 1000L);
    }

    /** Releases one held permit and lets the selector admit the next eligible client. */
    private void releasePermit(String clientKey) {
        lock.lock();
        try {
            if (active > 0) {
                active--;
            } else {
                // The bound is kept, but an underflow means a permit was released without ever
                // being counted: surface it at debug level instead of hiding the accounting bug.
                log.debug("bulkhead permit released with no active permit held; active stays {}", active);
            }
            Integer held = clientActive.get(clientKey);
            if (held != null && held > 0) {
                if (held == 1) {
                    clientActive.remove(clientKey);
                } else {
                    clientActive.put(clientKey, held - 1);
                }
            } else {
                // Same principle per client: never go negative, never retain a zero-valued entry.
                log.debug("bulkhead permit released for a client with no active permit held; count stays 0");
            }
            drain();
        } finally {
            lock.unlock();
        }
    }

    private enum State {
        WAITING, GRANTED, CANCELLED, DRAINED
    }

    /** One client's FIFO wait lane; exists in {@code lanes} only while its queue is non-empty. */
    private static final class Lane {

        private final String key;
        private final ArrayDeque<Waiter> queue = new ArrayDeque<>();

        private Lane(String key) {
            this.key = key;
        }
    }

    /**
     * One queued admission attempt. {@code GRANTED}, {@code CANCELLED} and {@code DRAINED} are
     * terminal; {@code DRAINED} is distinct from {@code CANCELLED} so the waiting thread can tell an
     * operator drain from its own timeout or interrupt.
     *
     * <p>{@code probeGeneration} is {@code 0} for a normal attempt and the live probe generation for a
     * {@code HALF_OPEN} probe, so a late grant or a late loss can be fenced on
     * {@code halfOpenGeneration == probeGeneration}.</p>
     */
    private static final class Waiter {

        private final Lane lane;
        private final Condition signal;
        private final String quarantineKey;
        private final long probeGeneration;
        private State state = State.WAITING;
        private Permit grantedPermit;

        private Waiter(Lane lane, Condition signal, String quarantineKey, long probeGeneration) {
            this.lane = lane;
            this.signal = signal;
            this.quarantineKey = quarantineKey;
            this.probeGeneration = probeGeneration;
        }
    }

    /** Mutable per-client quarantine registration; mutated only under the bulkhead monitor. */
    private static final class QuarantineEntry {

        private BulkheadQuarantineState state = BulkheadQuarantineState.CLOSED;
        private String quarantineId;
        private int consecutiveFailures;
        private Instant openedAt;
        private Instant nextProbeAt;
        private long probeGeneration;
        private long halfOpenGeneration;
    }

    /**
     * Why an admission attempt did or did not admit.
     *
     * @param outcome           {@code ADMITTED}, {@code FULL}, {@code CLIENT_QUARANTINED} or
     *                          {@code DRAINING}
     * @param permit            the granted permit, non-null iff {@code outcome == ADMITTED}
     * @param quarantineId      opaque quarantine id, populated iff {@code CLIENT_QUARANTINED}
     * @param retryAfterSeconds positive retry delay, populated iff {@code CLIENT_QUARANTINED}
     * @param threshold         effective consecutive-timeout threshold, populated iff {@code CLIENT_QUARANTINED}
     */
    public record Admission(Outcome outcome, Permit permit, String quarantineId,
                            long retryAfterSeconds, int threshold) {

        /** Admission outcomes a caller can observe. */
        public enum Outcome {
            /** A permit was granted. */
            ADMITTED,
            /** No permit was available within the bounded wait, or the pool does not queue. */
            FULL,
            /** The caller is quarantined: the attempt never enqueued a lane and never consumed a permit. */
            CLIENT_QUARANTINED,
            /**
             * The operator drain gate is closed: no permit was granted and, for a swept waiter, no
             * quarantine failure was charged.
             */
            DRAINING
        }

        static Admission admitted(Permit permit) {
            return new Admission(Outcome.ADMITTED, permit, null, 0L, 0);
        }

        static Admission full() {
            return new Admission(Outcome.FULL, null, null, 0L, 0);
        }

        static Admission quarantined(String quarantineId, long retryAfterSeconds, int threshold) {
            return new Admission(Outcome.CLIENT_QUARANTINED, null, quarantineId,
                    retryAfterSeconds, threshold);
        }

        static Admission draining() {
            return new Admission(Outcome.DRAINING, null, null, 0L, 0);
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
     * @param quarantinedClients clients currently in {@code OPEN}
     * @param halfOpenClients  clients currently in {@code HALF_OPEN}
     * @param trackedClients   clients the quarantine registry currently tracks
     * @param operatorResetCount successful fenced operator resets since start-up
     * @param maxConcurrentPerClient configured per-client cap; 0 means no per-client cap
     * @param draining         whether the operator drain gate is closed
     * @param drainId          one-time release token; {@code null} while the gate is open
     * @param drainedAt        when the gate was closed; {@code null} while the gate is open
     * @param drainReason      the operator's reason; {@code null} while the gate is open
     */
    public record Snapshot(boolean enabled, int maxConcurrent, long maxWaitMs, int active,
                           int available, int waiting, long admittedTotal, long rejectedTotal,
                           int waitingClients, boolean perClientFairness, int quarantinedClients,
                           int halfOpenClients, int trackedClients, long operatorResetCount,
                           int maxConcurrentPerClient, boolean draining, String drainId,
                           Instant drainedAt, String drainReason) {
    }

    /**
     * A granted admission. {@link #release()} is idempotent: at most one {@code active--} and at most
     * one selector wake-up happen per permit, whatever the completion path. The permit carries the
     * normalized client key it was granted to so the release decrements that client's count too.
     */
    public static final class Permit {

        private final RequestBulkhead bulkhead;
        private final String clientKey;
        private final AtomicBoolean released = new AtomicBoolean();

        private Permit(RequestBulkhead bulkhead, String clientKey) {
            this.bulkhead = bulkhead;
            this.clientKey = clientKey;
        }

        /** Releases the permit; later calls are no-ops. */
        public void release() {
            if (released.compareAndSet(false, true)) {
                bulkhead.releasePermit(clientKey);
            }
        }

        /** @return whether this permit has already been released */
        public boolean isReleased() {
            return released.get();
        }
    }
}
