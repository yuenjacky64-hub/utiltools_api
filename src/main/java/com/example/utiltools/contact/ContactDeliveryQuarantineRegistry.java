package com.example.utiltools.contact;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Per-delivery-identity quarantine state machine (REQ-02 / REQ-04 / REQ-05): a bounded map of the
 * normalized client key to one {@link Entry}, so consecutive current-generation dispatcher failures
 * isolate exactly the failing delivery identity from every other client.
 *
 * <p>This class takes <em>no</em> lock of its own: every method is invoked from inside the service's
 * existing {@code registryLock} critical section, on the same thread that already owns the
 * admission reservation or the terminal transition, so there is no second lock and no lock-order
 * inversion (REQ-05). It is also the only place that knows the client key, and it never emits it:
 * every projection and every exception carries the opaque {@code quarantineId} instead.</p>
 *
 * <p>States: {@code CLOSED} (normal delivery), {@code OPEN} (admissions refused with
 * {@code 429 CONTACT_DELIVERY_QUARANTINED}) and {@code HALF_OPEN} (exactly one probe admission is
 * in flight). A {@code CLOSED -> OPEN} transition re-mints the {@code quarantineId}, so an operator
 * observation taken before the transition can never name the newer quarantine state.</p>
 */
final class ContactDeliveryQuarantineRegistry {

    /** The three quarantine states of the delivery identity. */
    enum State {
        CLOSED,
        OPEN,
        HALF_OPEN
    }

    /**
     * Liveness probe for a claimed probe token: {@code true} when the named attempt still owns a
     * live {@code DISPATCHING} row, i.e. when some path could still deliver its terminal outcome.
     * Used by the gate-time repair so a probe whose release was somehow skipped cannot strand the
     * client forever.
     */
    interface ProbeOwnerLiveness {
        boolean isLive(String submissionId, int generation, long epoch);
    }

    /** Mutable per-client state; every field is guarded by the service's {@code registryLock}. */
    static final class Entry {
        String quarantineId = UUID.randomUUID().toString();
        State state = State.CLOSED;
        int consecutiveFailures;
        Instant openedAt;
        Instant nextProbeAt;
        boolean probeInFlight;
        String probeSubmissionId;
        int probeGeneration;
        long probeEpoch;
        int operatorResetCount;
    }

    private final int threshold;
    private final long cooldownMs;
    private final int maxTrackedClients;
    private final LinkedHashMap<String, Entry> quarantineByClient = new LinkedHashMap<>();
    private long capacityRefusalCount;

    ContactDeliveryQuarantineRegistry(int threshold, long cooldownMs, int maxTrackedClients) {
        this.threshold = threshold;
        this.cooldownMs = cooldownMs;
        this.maxTrackedClients = Math.max(1, maxTrackedClients);
    }

    /** The effective {@code utiltools.contact.delivery-quarantine-threshold} ({@code 0} = disabled). */
    int threshold() {
        return threshold;
    }

    // ------------------------------------------------------------------
    //  Gate (REQ-03)
    // ------------------------------------------------------------------

    /**
     * The admission fence: refuses a non-idempotent admission for a client whose quarantine is
     * {@code OPEN}, or whose {@code HALF_OPEN} probe is already in flight. Throws before any
     * capacity is reserved, so a refusal mutates nothing. When the feature is disabled
     * ({@code threshold == 0}) this is a no-op and no entry is ever created.
     *
     * <p>The gate-time repair runs first: a {@code HALF_OPEN} entry whose probe token no longer
     * owns a live attempt is released with a fresh cooldown before the decision, so no skipped
     * release path can wedge the client.</p>
     */
    void requireAdmissionOpen(String clientKey, Instant now, ProbeOwnerLiveness liveness) {
        if (threshold <= 0 || clientKey == null) {
            return;
        }
        Entry entry = quarantineByClient.get(clientKey);
        if (entry == null || entry.state == State.CLOSED) {
            return;
        }
        if (entry.state == State.HALF_OPEN && entry.probeInFlight
                && (liveness == null || !liveness.isLive(entry.probeSubmissionId,
                        entry.probeGeneration, entry.probeEpoch))) {
            releaseProbe(entry, now);
        }
        if (entry.probeInFlight) {
            throw ContactDeliveryQuarantinedException.quarantined(entry.quarantineId,
                    retryAfterSeconds(entry, now), threshold);
        }
        if (entry.nextProbeAt == null || !now.isBefore(entry.nextProbeAt)) {
            return; // probe-eligible: this admission may claim the single probe slot
        }
        throw ContactDeliveryQuarantinedException.quarantined(entry.quarantineId,
                retryAfterSeconds(entry, now), threshold);
    }

    /**
     * Whole seconds the caller must wait before the client may be admitted again: the ceiling of
     * the remaining cooldown, never less than {@code 1} and always bounded by the cooldown (the
     * probe deadline is stamped from the cooldown, so a refusal during a probe is bounded too).
     */
    private int retryAfterSeconds(Entry entry, Instant now) {
        Instant deadline = entry.nextProbeAt == null ? now : entry.nextProbeAt;
        long millis = Duration.between(now, deadline).toMillis();
        if (millis < 1L) {
            millis = 1L;
        }
        long seconds = (millis + 999L) / 1000L;
        if (seconds > Integer.MAX_VALUE) {
            seconds = Integer.MAX_VALUE;
        }
        return (int) Math.max(1L, seconds);
    }

    // ------------------------------------------------------------------
    //  Probe claim (REQ-04)
    // ------------------------------------------------------------------

    /**
     * Claims the single {@code HALF_OPEN} probe for an admission that already holds every other
     * reservation, and records the probe token {@code (submissionId, generation, epoch)}. A no-op
     * unless the entry is quarantined, has no probe in flight and is at or past
     * {@code nextProbeAt}, so a concurrent admission can never claim a second probe.
     */
    void claimProbe(String clientKey, String submissionId, int generation, long epoch,
            Instant now) {
        if (threshold <= 0 || clientKey == null) {
            return;
        }
        Entry entry = quarantineByClient.get(clientKey);
        if (entry == null || entry.state == State.CLOSED || entry.probeInFlight) {
            return;
        }
        if (entry.nextProbeAt != null && now.isBefore(entry.nextProbeAt)) {
            return;
        }
        entry.state = State.HALF_OPEN;
        entry.probeInFlight = true;
        entry.probeSubmissionId = submissionId;
        entry.probeGeneration = generation;
        entry.probeEpoch = epoch;
        // The probe deadline is stamped from the cooldown, so every refusal while the probe is in
        // flight carries a bounded Retry-After instead of an unbounded one.
        entry.nextProbeAt = now.plusMillis(cooldownMs);
    }

    // ------------------------------------------------------------------
    //  Outcomes (REQ-02 / REQ-05)
    // ------------------------------------------------------------------

    /**
     * A current-generation {@code DELIVERED} outcome: a probe success closes the entry with the
     * failure streak reset to zero, and any other delivery clears the streak without closing an
     * {@code OPEN} quarantine. A completion that does not own the entry's probe token mutates
     * nothing, so a late or superseded attempt can never close a newly opened quarantine.
     */
    void recordSuccess(String clientKey, String submissionId, int generation, long epoch,
            Instant now) {
        if (threshold <= 0 || clientKey == null) {
            return;
        }
        Entry entry = quarantineByClient.get(clientKey);
        if (entry == null) {
            return;
        }
        if (entry.state == State.HALF_OPEN) {
            if (entry.probeInFlight && !ownsProbe(entry, submissionId, generation, epoch)) {
                return; // stale or foreign completion: the probe owner is untouched
            }
            entry.state = State.CLOSED;
            entry.consecutiveFailures = 0;
            entry.openedAt = null;
            entry.nextProbeAt = null;
            clearProbe(entry);
            return;
        }
        entry.consecutiveFailures = 0;
    }

    /**
     * A current-generation countable failure ({@code CONTACT_DISPATCH_FAILED} or
     * {@code CONTACT_DELIVERY_LEASE_EXPIRED}): increments the streak and opens the quarantine once
     * it reaches the threshold, or reopens it with a fresh cooldown when the failing attempt owned
     * the {@code HALF_OPEN} probe. A completion that does not own the probe token mutates nothing.
     *
     * <p>When the entry is new and the bounded map holds nothing but live entries, the failure is
     * dropped and counted in {@code capacityRefusalCount}: live state is never evicted and
     * quarantine bookkeeping never fails a delivery.</p>
     */
    void recordFailure(String clientKey, String submissionId, int generation, long epoch,
            Instant now) {
        if (threshold <= 0 || clientKey == null) {
            return;
        }
        Entry entry = quarantineByClient.get(clientKey);
        if (entry == null) {
            entry = admitEntry(clientKey);
            if (entry == null) {
                return; // bounded map is full of live entries: drop the bookkeeping, not the delivery
            }
        }
        if (entry.state == State.HALF_OPEN) {
            if (entry.probeInFlight && !ownsProbe(entry, submissionId, generation, epoch)) {
                return; // stale or foreign completion: the probe owner is untouched
            }
            entry.state = State.OPEN;
            entry.consecutiveFailures = 1;
            entry.openedAt = now;
            entry.nextProbeAt = now.plusMillis(cooldownMs);
            clearProbe(entry);
            return;
        }
        entry.consecutiveFailures++;
        if (entry.state == State.CLOSED && entry.consecutiveFailures >= threshold) {
            entry.state = State.OPEN;
            // A stale operator observation must never name the newer quarantine state.
            entry.quarantineId = UUID.randomUUID().toString();
            entry.openedAt = now;
            entry.nextProbeAt = now.plusMillis(cooldownMs);
            clearProbe(entry);
        }
    }

    /**
     * Releases a probe exactly once: a no-op unless the entry is {@code HALF_OPEN} with an
     * in-flight probe owned by {@code (submissionId, generation, epoch)}. When it fires, the probe
     * is cleared and the entry reopens with a fresh cooldown, so a probe refused by quota, pending
     * budget, queue or a gate never burns the probe slot and never wedges the client.
     */
    void releaseProbe(String clientKey, String submissionId, int generation, long epoch,
            Instant now) {
        if (threshold <= 0 || clientKey == null) {
            return;
        }
        Entry entry = quarantineByClient.get(clientKey);
        if (entry == null || entry.state != State.HALF_OPEN || !entry.probeInFlight) {
            return;
        }
        if (!ownsProbe(entry, submissionId, generation, epoch)) {
            return;
        }
        releaseProbe(entry, now);
    }

    private void releaseProbe(Entry entry, Instant now) {
        entry.state = State.OPEN;
        entry.openedAt = now;
        entry.nextProbeAt = now.plusMillis(cooldownMs);
        clearProbe(entry);
    }

    private static boolean ownsProbe(Entry entry, String submissionId, int generation, long epoch) {
        return entry.probeSubmissionId != null
                && entry.probeSubmissionId.equals(submissionId)
                && entry.probeGeneration == generation
                && entry.probeEpoch == epoch;
    }

    private static void clearProbe(Entry entry) {
        entry.probeInFlight = false;
        entry.probeSubmissionId = null;
        entry.probeGeneration = 0;
        entry.probeEpoch = 0L;
    }

    // ------------------------------------------------------------------
    //  Bounded registry pressure (REQ-05)
    // ------------------------------------------------------------------

    /**
     * Admits a new client entry under {@code maxTrackedClients}: when the map is full, {@code
     * CLOSED} entries are pruned oldest-first (a closed entry carries no live state; entries whose
     * streak is already zero go first) and the freed slot is reused. {@code OPEN} and {@code
     * HALF_OPEN} entries are never victims: if every tracked entry is live the new failure is not
     * tracked at all, {@code capacityRefusalCount} is incremented and the delivery proceeds.
     */
    private Entry admitEntry(String clientKey) {
        if (quarantineByClient.size() >= maxTrackedClients) {
            pruneClosedEntries(0);
        }
        if (quarantineByClient.size() >= maxTrackedClients) {
            pruneClosedEntries(1);
        }
        if (quarantineByClient.size() >= maxTrackedClients) {
            capacityRefusalCount++;
            return null;
        }
        Entry entry = new Entry();
        quarantineByClient.put(clientKey, entry);
        return entry;
    }

    /**
     * Prunes {@code CLOSED} entries oldest-first until the map is below its bound. {@code pass 0}
     * only considers closed entries with a zero failure streak, {@code pass 1} any closed entry.
     * Live entries are skipped, never evicted.
     */
    private void pruneClosedEntries(int pass) {
        Iterator<Map.Entry<String, Entry>> it = quarantineByClient.entrySet().iterator();
        while (quarantineByClient.size() >= maxTrackedClients && it.hasNext()) {
            Entry candidate = it.next().getValue();
            if (candidate.state != State.CLOSED || candidate.probeInFlight) {
                continue;
            }
            if (pass == 0 && candidate.consecutiveFailures != 0) {
                continue;
            }
            it.remove();
        }
    }

    // ------------------------------------------------------------------
    //  Operator projection and reset (REQ-06)
    // ------------------------------------------------------------------

    /** The read-only operator projection; read-only and payload-free by construction. */
    ContactDeliveryQuarantineStatusResponse status() {
        List<ContactDeliveryQuarantineEntryResponse> entries =
                new ArrayList<>(quarantineByClient.size());
        int openCount = 0;
        int halfOpenCount = 0;
        int probeInFlightCount = 0;
        for (Entry entry : quarantineByClient.values()) {
            if (entry.state == State.OPEN) {
                openCount++;
            } else if (entry.state == State.HALF_OPEN) {
                halfOpenCount++;
                if (entry.probeInFlight) {
                    probeInFlightCount++;
                }
            }
            entries.add(projection(entry));
        }
        return new ContactDeliveryQuarantineStatusResponse(threshold, cooldownMs,
                maxTrackedClients, entries.size(), openCount, halfOpenCount, probeInFlightCount,
                capacityRefusalCount, List.copyOf(entries));
    }

    /**
     * Applies the operator reset: {@code 404} for an id that is not tracked (unknown, evicted, or
     * every id while the feature is disabled), {@code 409 PROBE_IN_FLIGHT} while a {@code
     * HALF_OPEN} probe owns the entry, {@code 409 NOT_QUARANTINED} for a {@code CLOSED} entry, and
     * otherwise closes the entry, zeroes the streak, clears the timestamps and increments
     * {@code operatorResetCount}. Every refusal leaves the entry byte-identical.
     */
    ContactDeliveryQuarantineEntryResponse reset(String quarantineId) {
        Entry entry = threshold <= 0 || quarantineId == null ? null : byQuarantineId(quarantineId);
        if (entry == null) {
            throw new ContactDeliveryQuarantineNotFoundException();
        }
        if (entry.state == State.HALF_OPEN && entry.probeInFlight) {
            throw ContactDeliveryQuarantineConflictException.probeInFlight(quarantineId);
        }
        if (entry.state == State.CLOSED) {
            throw ContactDeliveryQuarantineConflictException.notQuarantined(quarantineId);
        }
        entry.state = State.CLOSED;
        entry.consecutiveFailures = 0;
        entry.openedAt = null;
        entry.nextProbeAt = null;
        clearProbe(entry);
        entry.operatorResetCount++;
        return projection(entry);
    }

    private Entry byQuarantineId(String quarantineId) {
        for (Entry candidate : quarantineByClient.values()) {
            if (candidate.quarantineId.equals(quarantineId)) {
                return candidate;
            }
        }
        return null;
    }

    private static ContactDeliveryQuarantineEntryResponse projection(Entry entry) {
        return new ContactDeliveryQuarantineEntryResponse(entry.quarantineId, entry.state.name(),
                entry.consecutiveFailures, entry.openedAt, entry.nextProbeAt,
                entry.state == State.HALF_OPEN, entry.probeInFlight, entry.operatorResetCount);
    }
}
