package com.example.utiltools.contact;

import java.util.Set;

/**
 * States of a contact submission's current dispatch attempt.
 *
 * <p>Legal edges are exactly:</p>
 * <ul>
 *   <li>{@code QUEUED -> DISPATCHING} (worker admission, generation stamped, lease begins)</li>
 *   <li>{@code DISPATCHING -> DELIVERED} (dispatcher returned normally)</li>
 *   <li>{@code DISPATCHING -> FAILED} (dispatcher threw, or the execution lease expired and the
 *       reaper terminalized the attempt)</li>
 *   <li>{@code QUEUED -> CANCELLED} (shutdown drain)</li>
 *   <li>{@code QUEUED -> PAUSED} (operator pause, {@code POST /{id}/pause})</li>
 *   <li>{@code DISPATCHING -> PAUSED} (operator pause of a pre-dispatch attempt: only while
 *       {@code dispatchStarted} is false, the same runtime fence pre-dispatch cancellation uses)</li>
 *   <li>{@code PAUSED -> DISPATCHING} (operator resume, {@code POST /{id}/resume}: the same
 *       attempt continues with a fresh execution lease and a fresh dispatch epoch)</li>
 *   <li>{@code PAUSED -> CANCELLED} ({@code DELETE /{id}} or the shutdown drain)</li>
 *   <li>{@code PAUSED -> FAILED} (expiry only: the deadline sweep or a resume that finds
 *       {@code deadlineAt} at or before now fails it with {@code CONTACT_DEADLINE_EXCEEDED},
 *       while the pause-expiry sweep or a resume that finds {@code pausedAt +
 *       utiltools.contact.max-pause-seconds} at or before now fails it with
 *       {@code CONTACT_PAUSE_EXPIRED} — deadline precedence decides when both bounds lapse)</li>
 *   <li>{@code DISPATCHING -> CANCELLED} (pre-dispatch withdrawal: only reachable before the
 *       worker enters the dispatcher — the service's {@code dispatchStarted} fence is the runtime
 *       witness; an in-flight dispatch still terminalizes {@code DELIVERED}/{@code FAILED})</li>
 *   <li>{@code FAILED -> QUEUED} (bounded retry: only while the attempt counter is below
 *       {@code maxAttempts}; increments the counter, so {@code QUEUED} is reachable this way only.
 *       The same edge is taken by the operator deadline extension
 *       ({@code POST /{id}/deadline/extend}), which is legal only for a
 *       {@code CONTACT_DEADLINE_EXCEEDED} failure, extends {@code maxAttempts} to
 *       {@code attempt + 1} and moves {@code deadlineAt} strictly forward, bounded by
 *       {@code utiltools.contact.max-deadline-extensions})</li>
 *   <li>{@code DISPATCHING -> DEAD_LETTERED} (a retryable {@code CONTACT_DISPATCH_FAILED} or
 *       {@code CONTACT_DELIVERY_LEASE_EXPIRED} failure that has reached {@code maxAttempts}:
 *       the attempt-ceiling failure is quarantined instead of staying {@code FAILED} forever; or
 *       an operator abort ({@code POST /{id}/abort}) of exactly one in-flight generation, which
 *       quarantines the attempt with the bounded error {@code CONTACT_OPERATOR_ABORTED})</li>
 *   <li>{@code DEAD_LETTERED -> QUEUED} (operator redrive, bounded by
 *       {@code utiltools.contact.max-redrives}; extends {@code maxAttempts} to {@code attempt + 1},
 *       so {@code QUEUED} is reachable this way only)</li>
 * </ul>
 *
 * <p>{@code DELIVERED} and {@code CANCELLED} are terminal: no edge leaves them.
 * {@code PAUSED} is <em>not</em> terminal: it retains the submission's per-client active quota
 * charge, but it owns no {@code pendingAttempts} slot, no lane entry, no worker, no heartbeat and
 * no execution lease.
 * {@code DEAD_LETTERED} has exactly one outgoing edge — the operator-only redrive — and is
 * otherwise terminal: {@code cancel()} and {@code retry()} both refuse it with
 * {@code CONTACT_TRANSITION_CONFLICT} (409), and the automatic retry scanner never scans it.
 * Any edge not listed is illegal and must leave the submission, its attempt counter, and its
 * idempotency mapping untouched while surfacing a {@code CONTACT_TRANSITION_CONFLICT} error
 * (409).</p>
 */
public enum ContactStatus {

    QUEUED,
    DISPATCHING,
    DELIVERED,
    FAILED,
    CANCELLED,
    /**
     * Operator-paused: the row is held out of the dispatch pool without spending an attempt, so a
     * later resume continues the <em>same</em> attempt. It holds the per-client quota charge (the
     * client may not park unlimited rows) but no {@code pendingAttempts} slot, no lane entry, no
     * worker, no heartbeat and no execution lease. Non-terminal: only a resume, a cancellation
     * (operator {@code DELETE} or the shutdown drain), deadline expiry
     * ({@code CONTACT_DEADLINE_EXCEEDED}) or pause-window expiry
     * ({@code CONTACT_PAUSE_EXPIRED}, bounded by {@code utiltools.contact.max-pause-seconds})
     * leaves it.
     */
    PAUSED,
    /** Quarantined: either a retryable attempt-ceiling failure ({@code CONTACT_DISPATCH_FAILED} /
     *  {@code CONTACT_DELIVERY_LEASE_EXPIRED}) or an operator abort of an in-flight generation
     *  ({@code CONTACT_OPERATOR_ABORTED}). Both origins are ordinary {@code DEAD_LETTERED} rows
     *  for {@code /redrive} (bounded by {@code utiltools.contact.max-redrives}) and {@code /purge},
     *  and only an operator {@code /redrive} leaves this state. */
    DEAD_LETTERED;

    private static final Set<ContactStatus> TERMINAL =
            Set.of(DELIVERED, CANCELLED);

    /**
     * @return true when no *automatic* edge leaves this state; the operator-only redrive edge
     *         leaves {@code DEAD_LETTERED}, and a bounded operator retry re-enters
     *         {@code QUEUED} from {@code FAILED}
     */
    public boolean isTerminal() {
        return TERMINAL.contains(this);
    }

    /**
     * @param from the current state
     * @param to the requested next state
     * @return true when {@code from -> to} is one of the legal edges listed in the class javadoc
     */
    public boolean allows(ContactStatus from, ContactStatus to) {
        return switch (from) {
            case QUEUED -> to == DISPATCHING || to == CANCELLED || to == PAUSED;
            case DISPATCHING -> to == DELIVERED || to == FAILED || to == DEAD_LETTERED
                    || to == CANCELLED || to == PAUSED; // PAUSED only while dispatchStarted is false
            case PAUSED -> to == DISPATCHING || to == CANCELLED || to == FAILED; // FAILED: expiry only
            case FAILED -> to == QUEUED; // bounded retry, enforced by the service's attempt counter
            case DEAD_LETTERED -> to == QUEUED; // operator redrive, bounded by max-redrives
            case DELIVERED, CANCELLED -> false;
        };
    }
}
