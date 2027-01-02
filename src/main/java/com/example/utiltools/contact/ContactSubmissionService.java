package com.example.utiltools.contact;

import com.example.utiltools.audit.model.AuditEntry;
import com.example.utiltools.audit.model.OperationType;
import com.example.utiltools.audit.service.AuditJournalService;
import com.example.utiltools.common.RequestContext;
import com.example.utiltools.ratelimit.ClientKeyResolver;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import com.example.utiltools.scheduling.MaintenancePassGuard;
import com.example.utiltools.scheduling.MaintenancePass;
import java.time.Instant;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.HexFormat;

/**
 * Bounded, thread-safe intake for the contact form's network seam (REQ-01..REQ-08).
 *
 * <p>Shape mirrors {@code jobs}' {@code BatchHashJobService}: one registry
 * ({@link LinkedHashMap} insertion-ordered, bounded by the retention/cap sweep) guarded by a
 * single lock, a strict admission gate ({@code workerCount + queueCapacity} pending attempts), a
 * {@link ThreadPoolExecutor} with {@link ThreadPoolExecutor.AbortPolicy}, a package-private reaper
 * that a Spring {@code @Scheduled} cadence drives, and package-private {@code submit} /
 * {@code get} / {@code list} / {@code retry} entry points that are also the Spring routes —
 * {@code ContactController} delegates straight through to them.</p>
 *
 * <h2>Invariants</h2>
 * <ul>
 *   <li>INV-C1: every snapshot field is stamped under the registry lock; an {@link
 *       ContactSubmissionResponse} is a frozen copy, so readers never observe a half-written
 *       attempt; worker writes (admission, terminal, reap) take the same lock and re-check the
 *       generation fence before mutating (REQ-06 / REQ-07).</li>
 *   <li>INV-C2: the only place an attempt's journal entry is closed is a
 *       {@code succeedQuietly} / {@code failQuietly} call that removes the entry id first; a
 *       generation that no longer owns the row (superseded by a retry, reaped, or already
 *       closed) is a no-op, so each attempt's entry closes exactly once (REQ-08).</li>
 *   <li>INV-C3: {@code dispatch} failures surface only the bounded
 *       {@code CONTACT_DISPATCH_FAILED} code and reaper terminalizations only
 *       {@code CONTACT_DELIVERY_LEASE_EXPIRED}; dispatcher text and Java exception messages never
 *       reach a snapshot, an error field, or the journal (REQ-07).</li>
 *   <li>INV-C4: a {@link ContactQueueFullException} rolls back under the same lock the admission
 *       took, so a saturated queue leaves no row, no idempotency mapping, and no attempt
 *       correlation behind — a later submission with the same key is accepted again (REQ-05).</li>
 *   <li>INV-C5: a same-key resubmission either returns the existing row's snapshot with no second
 *       dispatch, or throws {@link ContactIdempotencyConflictException} with the row left
 *       untouched (REQ-04); the key→row index drops the key only when its row is evicted.</li>
 *   <li>INV-C6: the registry is bounded: terminal rows older than {@code retentionSeconds} are
 *       evicted by the periodic cleanup sweep and {@code maxRetainedSubmissions} caps the live
 *       rows, so a form flood cannot grow memory without bound.</li>
 *   <li>INV-C10: every {@code CONTACT_SUBMIT} entry carries the request id captured on the
 *       caller thread when its attempt was admitted ({@link RequestContext#get()} under the
 *       registry lock), or {@link #AUTO_RETRY_REQUEST_ID} for a scanner-admitted attempt; the id
 *       is installed on the worker thread around {@code dispatch} and cleared afterwards, so a
 *       reused pool thread never carries another attempt's id, and a closed entry never changes
 *       the id it was opened with (REQ-01..REQ-04 of UTILTOOLS-170).</li>
 * </ul>
 */
@Service
public class ContactSubmissionService {

    private static final Logger log = LoggerFactory.getLogger(ContactSubmissionService.class);

    /** Bounded error code stamped when a dispatcher call fails; never the dispatcher's text. */
    public static final String CONTACT_DISPATCH_FAILED = "CONTACT_DISPATCH_FAILED";

    /** Bounded error code the reaper stamps when an attempt's execution lease lapses. */
    public static final String CONTACT_DELIVERY_LEASE_EXPIRED = "CONTACT_DELIVERY_LEASE_EXPIRED";

    /** Bounded code stamped on the attempts a shutdown drain cancels or force-fails. */
    public static final String CONTACT_SUBMISSION_CANCELLED = "CONTACT_SUBMISSION_CANCELLED";

    /** Bounded code an admission refused by the per-client quota gate is journaled under. */
    public static final String CONTACT_QUOTA_EXCEEDED = "CONTACT_QUOTA_EXCEEDED";

    /** Bounded code an admission refused by the per-client pending budget is journaled under. */
    public static final String CONTACT_PENDING_LIMIT_EXCEEDED = "CONTACT_PENDING_LIMIT_EXCEEDED";

    /** Bounded code an admission refused by the global dispatch gate is journaled under. */
    public static final String CONTACT_QUEUE_FULL = "CONTACT_QUEUE_FULL";

    /** Bounded error code the deadline sweep stamps when a submission outlived its total-life
     *  bound ({@code deadlineSeconds} or {@code utiltools.contact.default-deadline-seconds}). */
    public static final String CONTACT_DEADLINE_EXCEEDED = "CONTACT_DEADLINE_EXCEEDED";

    /**
     * REQ-02 (this task): bounded error code the pause-expiry sweep stamps when an abandoned
     * {@code PAUSED} row outlived {@code utiltools.contact.max-pause-seconds}. The boundary is
     * inclusive ({@code pausedAt + max-pause-seconds <= now}) and only an actual {@code PAUSED}
     * row is eligible; the deadline sweep runs first, so a row past both bounds fails with
     * {@link #CONTACT_DEADLINE_EXCEEDED} (deadline precedence). The transition carries
     * {@code nextRetryAt = null} and closes the generation's {@code CONTACT_SUBMIT} entry and the
     * per-client quota charge exactly once; manual {@code /retry} stays governed by the existing
     * retry rules.
     */
    public static final String CONTACT_PAUSE_EXPIRED = "CONTACT_PAUSE_EXPIRED";

    /** Audit failure detail stamped when an attempt-ceiling failure is quarantined as
     *  {@code DEAD_LETTERED}: it closes the attempt's {@code CONTACT_SUBMIT} entry exactly
     *  once (INV-C2), distinct from the bounded row error the attempt already carries. */
    public static final String CONTACT_DEAD_LETTERED = "CONTACT_DEAD_LETTERED";

    /** Bounded error code stamped when an operator aborts an in-flight {@code DISPATCHING}
     *  attempt ({@code POST /{id}/abort}): the row is quarantined {@code DEAD_LETTERED} with this
     *  code instead of the retryable {@code CONTACT_DISPATCH_FAILED} /
     *  {@code CONTACT_DELIVERY_LEASE_EXPIRED}, so the quarantine origin stays distinguishable and
     *  the row is still a normal {@code DEAD_LETTERED} row for {@code /redrive} and
     *  {@code /purge}. */
    public static final String CONTACT_OPERATOR_ABORTED = "CONTACT_OPERATOR_ABORTED";

    /**
     * REQ-03 (this task): the one fixed, bounded request id every scanner-admitted attempt and
     * every scanner-side rejection is journaled under. The automatic-retry scanner runs on a
     * scheduling thread that carries no caller request, so it must never inherit whatever
     * ambient {@link RequestContext} that thread happens to hold.
     */
    public static final String AUTO_RETRY_REQUEST_ID = "contact-auto-retry";

    /** REQ-01 (this task): longest operator suspend reason, mirrored by the request record. */
    public static final int MAX_DISPATCH_SUSPENSION_REASON_LENGTH = 200;
    /** REQ-01 (this task): longest operator abort reason, mirrored by the request record. */
    public static final int MAX_ABORT_REASON_LENGTH = 200;
    /** REQ-02 (this task): longest operator pause reason, mirrored by the request record. */
    public static final int MAX_PAUSE_REASON_LENGTH = 200;
    /** REQ-01 (this task): longest suspend/resume token, mirrored by the request record. */
    public static final int MAX_DISPATCH_SUSPENSION_ID_LENGTH = 64;
    /** REQ-01 (this task): longest operator-supplied selector submissionId (bounded like the tokens). */
    public static final int MAX_CLIENT_SELECTOR_ID_LENGTH = 64;
    /** REQ-05 (this task): default capacity of the per-client dispatch gate map. */
    public static final int DEFAULT_MAX_CLIENT_DISPATCH_GATES = 100;

    static final int MAX_ERROR_TEXT = 200;
    public static final int DEFAULT_LIST_LIMIT = 20;
    public static final int MAX_LIST_LIMIT = 100;
    private static final int DEFAULT_MAX_RETAINED_SUBMISSIONS = 1000;
    private static final int DEFAULT_CLEANUP_INTERVAL_MS = 60_000;
    private static final int DEFAULT_RETRY_BACKOFF_BASE_MS = 1000;
    private static final int DEFAULT_RETRY_BACKOFF_MAX_MS = 60_000;
    private static final int DEFAULT_RETRY_SCAN_INTERVAL_MS = 1000;
    private static final int DEFAULT_MAX_REDRIVES = 3;
    /** REQ-02 default server-side total-life bound; {@code 0} disables it. */
    private static final int DEFAULT_DEFAULT_DEADLINE_SECONDS = 0;
    /** Hard ceiling of the total-life bound, mirrored by the request's {@code @Max(3600)}. */
    static final int MAX_DEADLINE_SECONDS = 3600;
    /** REQ-02 default per-client cap on non-terminal ({@code QUEUED}/{@code DISPATCHING}) rows. */
    public static final int DEFAULT_MAX_ACTIVE_SUBMISSIONS_PER_CLIENT = 20;
    /** REQ-01 default per-client cap on in-flight {@code DISPATCHING} attempts; {@code 0} disables
     *  the cap entirely and reproduces the unlimited execution share. */
    public static final int DEFAULT_MAX_DISPATCHING_PER_CLIENT = 0;
    /** REQ-01 (this task) default per-client ceiling on rows holding a pending dispatch slot;
     *  {@code 0} disables the budget and reproduces the pre-existing global-gate behaviour. */
    public static final int DEFAULT_MAX_PENDING_SUBMISSIONS_PER_CLIENT = 0;
    /**
     * REQ-01 (this task) default per-client delivery-quarantine threshold; {@code 0} disables the
     * feature entirely (nothing is tracked, nothing is refused) and reproduces the pre-existing
     * behaviour.
     */
    public static final int DEFAULT_DELIVERY_QUARANTINE_THRESHOLD = 0;
    /** REQ-01 (this task) upper bound of the delivery-quarantine threshold. */
    public static final int MAX_DELIVERY_QUARANTINE_THRESHOLD = 100;
    /** REQ-01 (this task) default cooldown before the single HALF_OPEN probe is eligible. */
    public static final long DEFAULT_DELIVERY_QUARANTINE_COOLDOWN_MS = 30000L;
    /** REQ-01 (this task) upper bound of the delivery-quarantine cooldown. */
    public static final long MAX_DELIVERY_QUARANTINE_COOLDOWN_MS = 3600000L;
    /** REQ-01 (this task) default bound on the number of tracked delivery identities. */
    public static final int DEFAULT_DELIVERY_QUARANTINE_MAX_TRACKED_CLIENTS = 1024;
    /** REQ-01 (this task) upper bound on the number of tracked delivery identities. */
    public static final int MAX_DELIVERY_QUARANTINE_MAX_TRACKED_CLIENTS = 100000;
    /** REQ-06 (this task): longest operator-supplied quarantineId. */
    public static final int MAX_QUARANTINE_ID_LENGTH = 64;
    /** REQ-06 (this task): longest operator quarantine reset reason. */
    public static final int MAX_QUARANTINE_REASON_LENGTH = 200;
    /** REQ-04 default capacity of the in-process purge tombstone log (newest first). */
    public static final int DEFAULT_PURGE_TOMBSTONE_CAPACITY = 100;
    /** REQ-05 (this task): fixed capacity of the in-process abort log (newest first); the oldest
     *  record is evicted past this bound, so the log cannot grow with a form flood. */
    public static final int ABORT_LOG_CAPACITY = 100;
    /** REQ-01 (this task): longest operator deadline-extension reason, mirrored by the request
     *  record. */
    public static final int MAX_DEADLINE_EXTENSION_REASON_LENGTH = 200;
    /** REQ-05 (this task): fixed capacity of the in-process deadline-extension log (newest
     *  first); the oldest record is evicted past this bound, so the log cannot grow with a flood
     *  of extensions. */
    public static final int DEADLINE_EXTENSION_LOG_CAPACITY = 100;
    /** REQ-02 (this task) default per-submission deadline-extension budget; {@code 0} disables
     *  the route and a negative value fails startup. */
    private static final int DEFAULT_MAX_DEADLINE_EXTENSIONS = 1;
    /**
     * REQ-01 (this task) default bound on how long a submission may stay {@code PAUSED};
     * {@code 0} disables pause expiry entirely and leaves a {@code PAUSED} row untouched at any
     * age, while a negative value fails startup naming the property.
     */
    public static final int DEFAULT_MAX_PAUSE_SECONDS = 0;
    private static final long DRAIN_AWAIT_SECONDS = 30;

    private final ContactDispatcher dispatcher;
    private final ThreadPoolExecutor executor;
    private final ScheduledExecutorService cleanup;
    private final int workerCount;
    private final int queueCapacity;
    private final int maxAttempts;
    private final int maxRetainedSubmissions;
    private final long retentionSeconds;
    private final long executionLeaseSeconds;
    private final int retryBackoffBaseMs;
    private final int retryBackoffMaxMs;
    private final int retryScanIntervalMs;
    /** Bounded operator redrive budget per submission; {@code 0} disables redrive. */
    private final int maxRedrives;
    private final int maxActiveSubmissionsPerClient;
    /** REQ-01 per-client cap on attempts handed to a worker and not yet returned; {@code 0}
     *  disables the cap. */
    private final int maxDispatchingPerClient;
    /** REQ-01 (this task) per-client ceiling on submissions holding a pending dispatch slot;
     *  {@code 0} disables the budget. */
    private final int maxPendingSubmissionsPerClient;
    /**
     * REQ-02 / REQ-04 (this task): the bounded per-delivery-identity quarantine state machine. It
     * takes no lock of its own — every call happens under {@link #registryLock}, in the same
     * critical section as the admission reservation or the terminal transition it belongs to — and
     * it never emits the client key it is keyed by.
     */
    private final ContactDeliveryQuarantineRegistry deliveryQuarantine;
    /** REQ-02 (this task) bounded per-submission deadline-extension budget; {@code 0} disables
     *  {@link #extendDeadline} entirely. */
    private final int maxDeadlineExtensions;
    /**
     * REQ-01 (this task) bound on how long a submission may stay {@code PAUSED}: {@code 0}
     * disables pause expiry (a {@code PAUSED} row is never expired by age), a positive value lets
     * {@link #reapExpiredPauses()} close an abandoned pause as {@code FAILED} /
     * {@link #CONTACT_PAUSE_EXPIRED} at the inclusive boundary
     * {@code pausedAt + max-pause-seconds <= now}.
     */
    private final int maxPauseSeconds;
    /** REQ-04 bounded capacity of the payload-free purge tombstone log. */
    private final int purgeTombstoneCapacity;
    /** Server-side total-life bound applied when a request omits {@code deadlineSeconds};
     *  {@code 0} disables it (REQ-02). */
    private final int defaultDeadlineSeconds;
    /** REQ-05 bounded capacity of the per-client dispatch gate map. */
    private final int maxClientDispatchGates;
    private final Clock clock;
    /** Optional audit journal; stays absent in test slices and direct construction. */
    private volatile AuditJournalService journal;
    /** Flipped by {@link #shutdown()}: after it the retry scanner admits nothing more (REQ-05). */
    private volatile boolean shutdownRefused;

    /**
     * REQ-01 / REQ-04 (this task): the process-wide admission suspension gate; {@code null} means
     * the gate is released. Read and written only under {@link #registryLock}, so a gate check and
     * the admission reservation it guards are one and the same atomic step.
     */
    private DispatchSuspension dispatchSuspension;

    /** The active gate state (REQ-01): one release token, one instant, one bounded reason. */
    private record DispatchSuspension(String suspensionId, Instant suspendedAt, String reason) {
    }

    /**
     * REQ-01 (this task): one live per-client gate. Keyed in
     * {@link #clientDispatchSuspensions} by the normalized client key, which is never emitted: the
     * operator sees only the opaque {@code suspensionId} and the selector {@code submissionId} it
     * was opened through.
     */
    private record ClientDispatchSuspension(String suspensionId, String selectorSubmissionId,
            Instant suspendedAt, String reason) {
    }

    /**
     * Composite idempotency identity: (normalized client identity, caller-supplied key). Record
     * equality is injective on the pair, so no delimiter can forge one caller's mapping from
     * another's (REQ-01); the client component is the same normalized value the quota, gate and
     * charge accounting use (INV-CSK-1). Neither component is ever logged or echoed.
     */
    record ClientScopedKey(String clientKey, String idempotencyKey) {
        ClientScopedKey {
            Objects.requireNonNull(clientKey, "clientKey");
            Objects.requireNonNull(idempotencyKey, "idempotencyKey");
        }
    }

    /** Per-pass quarantine; a real guard with the documented defaults outside Spring (REQ-03). */
    private MaintenancePassGuard guard = MaintenancePassGuard.defaults();

    @Autowired(required = false)
    void setMaintenancePassGuard(MaintenancePassGuard guard) {
        if (guard != null) {
            this.guard = guard;
        }
    }

    /**
     * Registry: insertion-ordered (admission order), bounded by the retention/cap sweep. All
     * attempt-mutable state lives inside the row and is touched only under {@link
     * #registryLock} (INV-C1).
     */
    private final LinkedHashMap<String, MutableSubmission> submissions = new LinkedHashMap<>();
    /**
     * REQ-01 / REQ-05 (this task): normalized client key -> live per-client gate, insertion
     * ordered (oldest first) and bounded by {@link #maxClientDispatchGates}. Read and written only
     * under {@link #registryLock}, so a per-client gate move and the admission it fences are one
     * atomic step (INV-PC1).
     */
    private final Map<String, ClientDispatchSuspension> clientDispatchSuspensions =
            new LinkedHashMap<>();
    /**
     * (normalized client identity, idempotency key) -> submission id; only live rows (INV-C5).
     * Guarded by {@link #registryLock}. Scoped by the caller identity (REQ-01), so one caller's key
     * can never resolve to, conflict with or shadow another caller's submission.
     */
    private final Map<ClientScopedKey, String> idempotencyIndex = new HashMap<>();
    /** Monotone admission order; the {@code list} newest-first sort key. */
    private final AtomicLong admissionOrder = new AtomicLong();
    private final Object registryLock = new Object();
    /** Attempts currently QUEUED or DISPATCHING; the dispatch admission gate (REQ-05). */
    private int pendingAttempts;
    /** Normalized client key -> non-terminal (QUEUED/DISPATCHING) submissions (REQ-02). */
    private final Map<String, Integer> activeSubmissions = new HashMap<>();
    /** Normalized client key -> FIFO lane of admitted attempts awaiting a dispatch slot (REQ-03). */
    private final Map<String, Deque<LaneEntry>> lanes = new HashMap<>();
    /** Round-robin ring over the non-empty lanes; an emptied lane drops its slot (INV-CQ4). */
    private final Deque<String> laneOrder = new ArrayDeque<>();
    /** Ring positions already served in the current round - the round barrier (INV-CQ3). */
    private final Set<String> servedThisRound = new HashSet<>();
    /**
     * REQ-02 (this task): normalized client key the automatic-retry scanner's rotation stands on —
     * the last client the previous scan admitted, or, when a scan admitted nobody, the client whose
     * candidate it refused. The next scan starts its client order immediately after this key.
     * Guarded by {@link #registryLock}; cleared when a scan finds nothing due and by
     * {@link #shutdown()}, so it holds at most one client key and never grows with the client
     * population (INV-RR1).
     */
    private String retryRotationCursor;
    /** Attempts handed to a worker that have not returned yet; capped at {@code workerCount}. */
    private int dispatchedInFlight;
    /**
     * REQ-02 (this task): normalized client key -> attempts handed to a worker and not yet
     * returned. Read and written only under {@link #registryLock}, written only on a hand-off
     * reservation, and its zero entries are removed on release, so it stays bounded by the
     * clients with a live worker and never holds a waiting lane entry (INV-CQ6).
     */
    private final Map<String, Integer> dispatchingByClient = new HashMap<>();
    /**
     * Test seam (DOD-03): how many round-robin sweeps {@link #pollNextLocked()} has run, so a
     * parked dispatcher can be proven idle instead of busy-spinning.
     */
    private final AtomicLong pollSweeps = new AtomicLong();
    /** Set by {@link #shutdown()}: the daemon dispatcher hands off what it holds, then exits. */
    private boolean shutdownRequested;
    /** The single daemon dispatcher that serves the lanes round-robin (REQ-03). */
    private final Thread fairDispatcher;
    /**
     * REQ-04 purge tombstones, newest first, bounded by {@link #purgeTombstoneCapacity}. Guarded
     * by {@link #registryLock}, like the registry it audits.
     */
    private final Deque<ContactPurgeRecord> purgeLog = new ArrayDeque<>();
    /**
     * REQ-05 abort records, newest first, bounded by {@link #ABORT_LOG_CAPACITY}. Guarded
     * exclusively by {@link #registryLock}, like the registry it audits; the rows are payload-free
     * ({@link ContactAbortRecord}), so the log can never widen the exposure of a submission.
     */
    private final Deque<ContactAbortRecord> abortLog = new ArrayDeque<>();
    /**
     * REQ-05 (this task) deadline-extension records, newest first, bounded by
     * {@link #DEADLINE_EXTENSION_LOG_CAPACITY}. Guarded by {@link #registryLock} exactly like the
     * abort log above.
     */
    private final Deque<ContactDeadlineExtensionRecord> deadlineExtensionLog = new ArrayDeque<>();

    /**
     * Production wiring: a bounded pool per the {@code utiltools.contact.*} properties and the
     * out-of-scope no-op dispatcher seam (the package owns the contract; delivery wiring is
     * future work). The optional {@link AuditJournalService} is injected afterwards so auditing
     * stays absent in test slices and direct construction (exactly like the jobs' journal field).
     */
    @Autowired
    public ContactSubmissionService(
            @Value("${utiltools.contact.worker-count:2}") int workerCount,
            @Value("${utiltools.contact.queue-capacity:100}") int queueCapacity,
            @Value("${utiltools.contact.retention-seconds:300}") long retentionSeconds,
            @Value("${utiltools.contact.max-attempts:3}") int maxAttempts,
            @Value("${utiltools.contact.execution-lease-seconds:30}") long executionLeaseSeconds,
            @Value("${utiltools.contact.max-retained-submissions:1000}") int maxRetainedSubmissions,
            @Value("${utiltools.contact.cleanup-interval-ms:60000}") int cleanupIntervalMs,
            @Value("${utiltools.contact.retry-backoff-base-ms:1000}") int retryBackoffBaseMs,
            @Value("${utiltools.contact.retry-backoff-max-ms:60000}") int retryBackoffMaxMs,
            @Value("${utiltools.contact.retry-scan-interval-ms:1000}") int retryScanIntervalMs,
            @Value("${utiltools.contact.max-redrives:3}") int maxRedrives,
            @Value("${utiltools.contact.max-active-submissions-per-client:20}")
            int maxActiveSubmissionsPerClient,
            @Value("${utiltools.contact.purge-tombstone-capacity:100}") int purgeTombstoneCapacity,
            @Value("${utiltools.contact.default-deadline-seconds:0}") int defaultDeadlineSeconds,
            @Value("${utiltools.contact.max-client-dispatch-gates:100}")
            int maxClientDispatchGates,
            Clock clock,
            @Value("${utiltools.contact.max-dispatching-per-client:0}")
            int maxDispatchingPerClient,
            @Value("${utiltools.contact.max-deadline-extensions:1}")
            int maxDeadlineExtensions,
            @Value("${utiltools.contact.max-pending-submissions-per-client:0}")
            int maxPendingSubmissionsPerClient,
            @Value("${utiltools.contact.delivery-quarantine-threshold:0}")
            int deliveryQuarantineThreshold,
            @Value("${utiltools.contact.delivery-quarantine-cooldown-ms:30000}")
            long deliveryQuarantineCooldownMs,
            @Value("${utiltools.contact.delivery-quarantine-max-tracked-clients:1024}")
            int deliveryQuarantineMaxTrackedClients,
            @Value("${utiltools.contact.max-pause-seconds:0}") int maxPauseSeconds) {
        // Delivery (mailing-list / SMTP / API fan-out) is out of scope: the seam is a no-op.
        this((submissionId, generation) -> { },
                Math.max(1, workerCount),
                Math.max(1, queueCapacity),
                retentionSeconds,
                Math.max(1, maxAttempts),
                executionLeaseSeconds,
                Math.max(1, maxRetainedSubmissions),
                cleanupIntervalMs,
                clock,
                retryBackoffBaseMs,
                retryBackoffMaxMs,
                retryScanIntervalMs,
                maxRedrives,
                maxActiveSubmissionsPerClient,
                purgeTombstoneCapacity,
                defaultDeadlineSeconds,
                maxClientDispatchGates,
                maxDispatchingPerClient,
                maxDeadlineExtensions,
                maxPendingSubmissionsPerClient,
                deliveryQuarantineThreshold,
                deliveryQuarantineCooldownMs,
                deliveryQuarantineMaxTrackedClients,
                maxPauseSeconds);
    }

    /**
     * Test-visible constructor: everything is constructor-injected so the machine, fencing, and
     * reaper are fully controllable — {@code retentionSeconds == 0} disables the retention
     * eviction path, the {@code dispatcher} is a stand-in for a real sender, and the journal
     * starts null so auditing is absent until {@link #setAuditJournal}.
     */
    public ContactSubmissionService(ContactDispatcher dispatcher, int workerCount, int queueCapacity,
            long retentionSeconds, int maxAttempts, long executionLeaseSeconds, Clock clock) {
        this(dispatcher, workerCount, queueCapacity, retentionSeconds, maxAttempts,
                executionLeaseSeconds, DEFAULT_MAX_RETAINED_SUBMISSIONS, DEFAULT_CLEANUP_INTERVAL_MS,
                clock, DEFAULT_RETRY_BACKOFF_BASE_MS, DEFAULT_RETRY_BACKOFF_MAX_MS,
                DEFAULT_RETRY_SCAN_INTERVAL_MS, DEFAULT_MAX_REDRIVES,
                DEFAULT_MAX_ACTIVE_SUBMISSIONS_PER_CLIENT);
    }

    /**
     * Test-visible constructor with retention cap and cleanup interval explicit (the
     * {@code jobs}' construction pattern): {@code cleanupIntervalMs == 0} skips the periodic
     * cleanup sweep entirely.
     */
    public ContactSubmissionService(ContactDispatcher dispatcher, int workerCount, int queueCapacity,
            long retentionSeconds, int maxAttempts, long executionLeaseSeconds,
            int maxRetainedSubmissions, int cleanupIntervalMs, Clock clock,
            int retryBackoffBaseMs, int retryBackoffMaxMs, int retryScanIntervalMs) {
        this(dispatcher, workerCount, queueCapacity, retentionSeconds, maxAttempts,
                executionLeaseSeconds, maxRetainedSubmissions, cleanupIntervalMs, clock,
                retryBackoffBaseMs, retryBackoffMaxMs, retryScanIntervalMs, DEFAULT_MAX_REDRIVES,
                DEFAULT_MAX_ACTIVE_SUBMISSIONS_PER_CLIENT);
    }

    /**
     * Test-visible constructor with the redrive budget explicit: {@code maxRedrives} bounds the
     * per-submission operator {@link #redrive} path (REQ-04); a negative value is rejected at
     * construction like the backoff configuration.
     */
    public ContactSubmissionService(ContactDispatcher dispatcher, int workerCount, int queueCapacity,
            long retentionSeconds, int maxAttempts, long executionLeaseSeconds,
            int maxRetainedSubmissions, int cleanupIntervalMs, Clock clock,
            int retryBackoffBaseMs, int retryBackoffMaxMs, int retryScanIntervalMs,
            int maxRedrives) {
        this(dispatcher, workerCount, queueCapacity, retentionSeconds, maxAttempts,
                executionLeaseSeconds, maxRetainedSubmissions, cleanupIntervalMs, clock,
                retryBackoffBaseMs, retryBackoffMaxMs, retryScanIntervalMs, maxRedrives,
                DEFAULT_MAX_ACTIVE_SUBMISSIONS_PER_CLIENT);
    }

    /**
     * Test-visible constructor with the per-client admission quota explicit (REQ-02):
     * {@code maxActiveSubmissionsPerClient} bounds how many non-terminal submissions one client
     * may hold at once; a non-positive value fails construction, exactly like the startup
     * property validation.
     */
    public ContactSubmissionService(ContactDispatcher dispatcher, int workerCount, int queueCapacity,
            long retentionSeconds, int maxAttempts, long executionLeaseSeconds,
            int maxRetainedSubmissions, int cleanupIntervalMs, Clock clock,
            int retryBackoffBaseMs, int retryBackoffMaxMs, int retryScanIntervalMs,
            int maxRedrives, int maxActiveSubmissionsPerClient) {
        this(dispatcher, workerCount, queueCapacity, retentionSeconds, maxAttempts,
                executionLeaseSeconds, maxRetainedSubmissions, cleanupIntervalMs, clock,
                retryBackoffBaseMs, retryBackoffMaxMs, retryScanIntervalMs, maxRedrives,
                maxActiveSubmissionsPerClient, DEFAULT_PURGE_TOMBSTONE_CAPACITY);
    }

    /**
     * Test-visible constructor with the purge tombstone capacity explicit (REQ-04):
     * {@code purgeTombstoneCapacity} bounds how many {@link ContactPurgeRecord} tombstones the
     * in-process log retains before the oldest is dropped; a non-positive value fails
     * construction, exactly like the startup property validation.
     */
    public ContactSubmissionService(ContactDispatcher dispatcher, int workerCount, int queueCapacity,
            long retentionSeconds, int maxAttempts, long executionLeaseSeconds,
            int maxRetainedSubmissions, int cleanupIntervalMs, Clock clock,
            int retryBackoffBaseMs, int retryBackoffMaxMs, int retryScanIntervalMs,
            int maxRedrives, int maxActiveSubmissionsPerClient, int purgeTombstoneCapacity) {
        this(dispatcher, workerCount, queueCapacity, retentionSeconds, maxAttempts,
                executionLeaseSeconds, maxRetainedSubmissions, cleanupIntervalMs, clock,
                retryBackoffBaseMs, retryBackoffMaxMs, retryScanIntervalMs, maxRedrives,
                maxActiveSubmissionsPerClient, purgeTombstoneCapacity,
                DEFAULT_DEFAULT_DEADLINE_SECONDS);
    }

    /**
     * Test-visible constructor with the server-side default total-life bound explicit (REQ-02):
     * {@code defaultDeadlineSeconds} is the bound applied when a request omits
     * {@code deadlineSeconds}; {@code 0} disables it and anything outside {@code 0..3600} fails
     * construction, exactly like the startup property validation.
     */
    public ContactSubmissionService(ContactDispatcher dispatcher, int workerCount, int queueCapacity,
            long retentionSeconds, int maxAttempts, long executionLeaseSeconds,
            int maxRetainedSubmissions, int cleanupIntervalMs, Clock clock,
            int retryBackoffBaseMs, int retryBackoffMaxMs, int retryScanIntervalMs,
            int maxRedrives, int maxActiveSubmissionsPerClient, int purgeTombstoneCapacity,
            int defaultDeadlineSeconds) {
        this(dispatcher, workerCount, queueCapacity, retentionSeconds, maxAttempts,
                executionLeaseSeconds, maxRetainedSubmissions, cleanupIntervalMs, clock,
                retryBackoffBaseMs, retryBackoffMaxMs, retryScanIntervalMs, maxRedrives,
                maxActiveSubmissionsPerClient, purgeTombstoneCapacity, defaultDeadlineSeconds,
                DEFAULT_MAX_CLIENT_DISPATCH_GATES);
    }

    /**
     * Test-visible constructor with the per-client dispatch gate capacity explicit (REQ-05):
     * {@code maxClientDispatchGates} bounds how many per-client gates may be live at once; a
     * non-positive value fails construction, exactly like the startup property validation. The
     * per-client dispatch concurrency cap is left at its disabled default
     * ({@link #DEFAULT_MAX_DISPATCHING_PER_CLIENT}).
     */
    public ContactSubmissionService(ContactDispatcher dispatcher, int workerCount, int queueCapacity,
            long retentionSeconds, int maxAttempts, long executionLeaseSeconds,
            int maxRetainedSubmissions, int cleanupIntervalMs, Clock clock,
            int retryBackoffBaseMs, int retryBackoffMaxMs, int retryScanIntervalMs,
            int maxRedrives, int maxActiveSubmissionsPerClient, int purgeTombstoneCapacity,
            int defaultDeadlineSeconds, int maxClientDispatchGates) {
        this(dispatcher, workerCount, queueCapacity, retentionSeconds, maxAttempts,
                executionLeaseSeconds, maxRetainedSubmissions, cleanupIntervalMs, clock,
                retryBackoffBaseMs, retryBackoffMaxMs, retryScanIntervalMs, maxRedrives,
                maxActiveSubmissionsPerClient, purgeTombstoneCapacity, defaultDeadlineSeconds,
                maxClientDispatchGates, DEFAULT_MAX_DISPATCHING_PER_CLIENT);
    }

    /**
     * Test-visible constructor with the per-client dispatch concurrency cap explicit (REQ-01):
     * {@code maxDispatchingPerClient} is the per-client ceiling on attempts handed to a worker and
     * not yet returned; {@code 0} disables the cap and any value outside
     * {@code 0..maxActiveSubmissionsPerClient} fails construction, exactly like the startup
     * property validation.
     */
    public ContactSubmissionService(ContactDispatcher dispatcher, int workerCount, int queueCapacity,
            long retentionSeconds, int maxAttempts, long executionLeaseSeconds,
            int maxRetainedSubmissions, int cleanupIntervalMs, Clock clock,
            int retryBackoffBaseMs, int retryBackoffMaxMs, int retryScanIntervalMs,
            int maxRedrives, int maxActiveSubmissionsPerClient, int purgeTombstoneCapacity,
            int defaultDeadlineSeconds, int maxClientDispatchGates,
            int maxDispatchingPerClient) {
        this(dispatcher, workerCount, queueCapacity, retentionSeconds, maxAttempts,
                executionLeaseSeconds, maxRetainedSubmissions, cleanupIntervalMs, clock,
                retryBackoffBaseMs, retryBackoffMaxMs, retryScanIntervalMs, maxRedrives,
                maxActiveSubmissionsPerClient, purgeTombstoneCapacity, defaultDeadlineSeconds,
                maxClientDispatchGates, maxDispatchingPerClient,
                DEFAULT_MAX_DEADLINE_EXTENSIONS);
    }

    /**
     * Test-visible constructor with the per-submission deadline-extension budget explicit
     * (REQ-02, this task): {@code maxDeadlineExtensions} bounds how many times
     * {@link #extendDeadline} may revive one deadline-failed row; {@code 0} disables the route and
     * a negative value fails construction, exactly like the startup property validation.
     */
    public ContactSubmissionService(ContactDispatcher dispatcher, int workerCount, int queueCapacity,
            long retentionSeconds, int maxAttempts, long executionLeaseSeconds,
            int maxRetainedSubmissions, int cleanupIntervalMs, Clock clock,
            int retryBackoffBaseMs, int retryBackoffMaxMs, int retryScanIntervalMs,
            int maxRedrives, int maxActiveSubmissionsPerClient, int purgeTombstoneCapacity,
            int defaultDeadlineSeconds, int maxClientDispatchGates,
            int maxDispatchingPerClient, int maxDeadlineExtensions) {
        this(dispatcher, workerCount, queueCapacity, retentionSeconds, maxAttempts,
                executionLeaseSeconds, maxRetainedSubmissions, cleanupIntervalMs, clock,
                retryBackoffBaseMs, retryBackoffMaxMs, retryScanIntervalMs, maxRedrives,
                maxActiveSubmissionsPerClient, purgeTombstoneCapacity, defaultDeadlineSeconds,
                maxClientDispatchGates, maxDispatchingPerClient, maxDeadlineExtensions,
                DEFAULT_MAX_PENDING_SUBMISSIONS_PER_CLIENT);
    }

    /**
     * Test-visible constructor with the per-client pending budget explicit (REQ-01, this task):
     * {@code maxPendingSubmissionsPerClient} is the per-client ceiling on submissions that hold a
     * pending dispatch slot; {@code 0} disables the budget and any value outside
     * {@code 0..maxActiveSubmissionsPerClient} fails construction, exactly like the startup
     * property validation.
     */
    public ContactSubmissionService(ContactDispatcher dispatcher, int workerCount, int queueCapacity,
            long retentionSeconds, int maxAttempts, long executionLeaseSeconds,
            int maxRetainedSubmissions, int cleanupIntervalMs, Clock clock,
            int retryBackoffBaseMs, int retryBackoffMaxMs, int retryScanIntervalMs,
            int maxRedrives, int maxActiveSubmissionsPerClient, int purgeTombstoneCapacity,
            int defaultDeadlineSeconds, int maxClientDispatchGates,
            int maxDispatchingPerClient, int maxDeadlineExtensions,
            int maxPendingSubmissionsPerClient) {
        this(dispatcher, workerCount, queueCapacity, retentionSeconds, maxAttempts,
                executionLeaseSeconds, maxRetainedSubmissions, cleanupIntervalMs, clock,
                retryBackoffBaseMs, retryBackoffMaxMs, retryScanIntervalMs, maxRedrives,
                maxActiveSubmissionsPerClient, purgeTombstoneCapacity, defaultDeadlineSeconds,
                maxClientDispatchGates, maxDispatchingPerClient, maxDeadlineExtensions,
                maxPendingSubmissionsPerClient, DEFAULT_DELIVERY_QUARANTINE_THRESHOLD,
                DEFAULT_DELIVERY_QUARANTINE_COOLDOWN_MS,
                DEFAULT_DELIVERY_QUARANTINE_MAX_TRACKED_CLIENTS);
    }

    /**
     * Test-visible constructor with the per-client delivery quarantine explicit (REQ-01, this
     * task): {@code deliveryQuarantineThreshold} is the consecutive current-generation dispatcher
     * failure count that opens a client's delivery quarantine ({@code 0} disables the feature, so
     * no entry is ever created and nothing is refused), {@code deliveryQuarantineCooldownMs} is
     * the wait before the single {@code HALF_OPEN} probe admission becomes eligible, and
     * {@code deliveryQuarantineMaxTrackedClients} bounds how many delivery identities may be
     * tracked at once. Any out-of-range value fails construction naming the offending property,
     * exactly like the startup property validation.
     *
     * <p>REQ-01 (this task): {@code maxPauseSeconds} is the {@code utiltools.contact.
     * max-pause-seconds} bound on how long a submission may stay {@code PAUSED} ({@code 0}
     * disables pause expiry, a negative value fails construction naming the property). This
     * 23-argument overload keeps the pre-existing meaning and passes
     * {@link #DEFAULT_MAX_PAUSE_SECONDS}, so every existing call site means "pause expiry
     * disabled"; the 24-argument overload below takes the bound explicitly.
     */
    public ContactSubmissionService(ContactDispatcher dispatcher, int workerCount, int queueCapacity,
            long retentionSeconds, int maxAttempts, long executionLeaseSeconds,
            int maxRetainedSubmissions, int cleanupIntervalMs, Clock clock,
            int retryBackoffBaseMs, int retryBackoffMaxMs, int retryScanIntervalMs,
            int maxRedrives, int maxActiveSubmissionsPerClient, int purgeTombstoneCapacity,
            int defaultDeadlineSeconds, int maxClientDispatchGates,
            int maxDispatchingPerClient, int maxDeadlineExtensions,
            int maxPendingSubmissionsPerClient, int deliveryQuarantineThreshold,
            long deliveryQuarantineCooldownMs, int deliveryQuarantineMaxTrackedClients) {
        this(dispatcher, workerCount, queueCapacity, retentionSeconds, maxAttempts,
                executionLeaseSeconds, maxRetainedSubmissions, cleanupIntervalMs, clock,
                retryBackoffBaseMs, retryBackoffMaxMs, retryScanIntervalMs, maxRedrives,
                maxActiveSubmissionsPerClient, purgeTombstoneCapacity, defaultDeadlineSeconds,
                maxClientDispatchGates, maxDispatchingPerClient, maxDeadlineExtensions,
                maxPendingSubmissionsPerClient, deliveryQuarantineThreshold,
                deliveryQuarantineCooldownMs, deliveryQuarantineMaxTrackedClients,
                DEFAULT_MAX_PAUSE_SECONDS);
    }

    /**
     * REQ-01 (this task): the full constructor with the {@code utiltools.contact.
     * max-pause-seconds} bound explicit. {@code maxPauseSeconds == 0} disables pause expiry, a
     * positive value bounds how long a row may stay {@code PAUSED} at the inclusive boundary
     * {@code pausedAt + max-pause-seconds <= now}, and a negative value fails construction with a
     * message naming the property.
     */
    public ContactSubmissionService(ContactDispatcher dispatcher, int workerCount, int queueCapacity,
            long retentionSeconds, int maxAttempts, long executionLeaseSeconds,
            int maxRetainedSubmissions, int cleanupIntervalMs, Clock clock,
            int retryBackoffBaseMs, int retryBackoffMaxMs, int retryScanIntervalMs,
            int maxRedrives, int maxActiveSubmissionsPerClient, int purgeTombstoneCapacity,
            int defaultDeadlineSeconds, int maxClientDispatchGates,
            int maxDispatchingPerClient, int maxDeadlineExtensions,
            int maxPendingSubmissionsPerClient, int deliveryQuarantineThreshold,
            long deliveryQuarantineCooldownMs, int deliveryQuarantineMaxTrackedClients,
            int maxPauseSeconds) {
        this.dispatcher = dispatcher;
        this.workerCount = Math.max(1, workerCount);
        this.queueCapacity = Math.max(1, queueCapacity);
        this.retentionSeconds = retentionSeconds;
        this.maxAttempts = Math.max(1, maxAttempts);
        this.executionLeaseSeconds = executionLeaseSeconds;
        this.maxRetainedSubmissions = Math.max(1, maxRetainedSubmissions);
        this.retryBackoffBaseMs = retryBackoffBaseMs;
        this.retryBackoffMaxMs = retryBackoffMaxMs;
        this.retryScanIntervalMs = retryScanIntervalMs;
        this.maxRedrives = maxRedrives;
        this.maxActiveSubmissionsPerClient = maxActiveSubmissionsPerClient;
        this.maxDispatchingPerClient = maxDispatchingPerClient;
        this.maxPendingSubmissionsPerClient = maxPendingSubmissionsPerClient;
        this.maxDeadlineExtensions = maxDeadlineExtensions;
        this.maxPauseSeconds = maxPauseSeconds;
        this.purgeTombstoneCapacity = purgeTombstoneCapacity;
        this.defaultDeadlineSeconds = defaultDeadlineSeconds;
        this.maxClientDispatchGates = maxClientDispatchGates;
        // REQ-02: fail startup on a non-positive quota instead of silently disabling the bound.
        if (maxActiveSubmissionsPerClient <= 0) {
            throw new IllegalStateException(
                    "invalid contact admission configuration: utiltools.contact."
                            + "max-active-submissions-per-client=" + maxActiveSubmissionsPerClient
                            + " must be positive");
        }
        // REQ-01: the execution-share cap is either disabled (0) or a positive ceiling inside the
        // per-client admission quota; an out-of-range value fails startup instead of silently
        // disabling or over-committing the bound.
        if (maxDispatchingPerClient < 0 || maxDispatchingPerClient > maxActiveSubmissionsPerClient) {
            throw new IllegalStateException(
                    "invalid contact dispatch concurrency configuration: utiltools.contact."
                            + "max-dispatching-per-client=" + maxDispatchingPerClient
                            + " must be 0 (no per-client dispatch cap) or between 1 and "
                            + maxActiveSubmissionsPerClient);
        }
        // REQ-01 (this task): the per-client pending budget is either disabled (0) or a positive
        // ceiling inside the per-client admission quota; an out-of-range value fails startup
        // instead of silently disabling or over-committing the bound.
        if (maxPendingSubmissionsPerClient < 0
                || (maxPendingSubmissionsPerClient > 0
                    && maxPendingSubmissionsPerClient > maxActiveSubmissionsPerClient)) {
            throw new IllegalStateException(
                    "invalid contact pending admission configuration: utiltools.contact."
                            + "max-pending-submissions-per-client="
                            + maxPendingSubmissionsPerClient
                            + " must be 0 (no per-client pending cap) or between 1 and "
                            + maxActiveSubmissionsPerClient);
        }
        // REQ-01 (this task): the per-client delivery quarantine is either disabled
        // (threshold 0) or bounded. One property per check, so a multi-property misconfiguration
        // names the first offending key and fails startup instead of silently disabling the bound.
        if (deliveryQuarantineThreshold < 0
                || deliveryQuarantineThreshold > MAX_DELIVERY_QUARANTINE_THRESHOLD) {
            throw new IllegalStateException(
                    "invalid contact delivery quarantine configuration: utiltools.contact."
                            + "delivery-quarantine-threshold=" + deliveryQuarantineThreshold
                            + " must be 0 (disabled) or between 1 and "
                            + MAX_DELIVERY_QUARANTINE_THRESHOLD);
        }
        if (deliveryQuarantineCooldownMs < 0
                || deliveryQuarantineCooldownMs > MAX_DELIVERY_QUARANTINE_COOLDOWN_MS) {
            throw new IllegalStateException(
                    "invalid contact delivery quarantine configuration: utiltools.contact."
                            + "delivery-quarantine-cooldown-ms=" + deliveryQuarantineCooldownMs
                            + " must be between 0 and " + MAX_DELIVERY_QUARANTINE_COOLDOWN_MS);
        }
        if (deliveryQuarantineMaxTrackedClients < 1
                || deliveryQuarantineMaxTrackedClients
                        > MAX_DELIVERY_QUARANTINE_MAX_TRACKED_CLIENTS) {
            throw new IllegalStateException(
                    "invalid contact delivery quarantine configuration: utiltools.contact."
                            + "delivery-quarantine-max-tracked-clients="
                            + deliveryQuarantineMaxTrackedClients + " must be between 1 and "
                            + MAX_DELIVERY_QUARANTINE_MAX_TRACKED_CLIENTS);
        }
        this.deliveryQuarantine = new ContactDeliveryQuarantineRegistry(
                deliveryQuarantineThreshold, deliveryQuarantineCooldownMs,
                deliveryQuarantineMaxTrackedClients);
        if (retryBackoffBaseMs <= 0 || retryBackoffMaxMs < retryBackoffBaseMs
                || retryScanIntervalMs <= 0) {
            throw new IllegalArgumentException(
                    "invalid contact retry backoff configuration: base=" + retryBackoffBaseMs
                            + ", max=" + retryBackoffMaxMs + ", scanInterval="
                            + retryScanIntervalMs);
        }
        if (maxRedrives < 0) {
            throw new IllegalArgumentException(
                    "invalid contact redrive configuration: utiltools.contact.max-redrives="
                            + maxRedrives + " must be non-negative");
        }
        // REQ-02 (this task): a negative extension budget is a configuration error rather than a
        // silently disabled route; 0 stays legal and means "extensions disabled".
        if (maxDeadlineExtensions < 0) {
            throw new IllegalStateException(
                    "invalid contact deadline extension configuration: utiltools.contact."
                            + "max-deadline-extensions=" + maxDeadlineExtensions
                            + " must be non-negative");
        }
        // REQ-01 (this task): a negative pause bound is a configuration error rather than a
        // silently disabled feature; 0 stays legal and means "pause expiry disabled".
        if (maxPauseSeconds < 0) {
            throw new IllegalStateException(
                    "invalid contact pause configuration: utiltools.contact."
                            + "max-pause-seconds=" + maxPauseSeconds
                            + " must be non-negative");
        }
        // REQ-04: a non-positive tombstone capacity would silently disable the audit trail.
        if (purgeTombstoneCapacity <= 0) {
            throw new IllegalStateException(
                    "invalid contact purge configuration: utiltools.contact."
                            + "purge-tombstone-capacity=" + purgeTombstoneCapacity
                            + " must be positive");
        }
        // REQ-02: an out-of-range server default fails startup instead of silently disabling or
        // mis-bounding every submission's total life.
        if (defaultDeadlineSeconds < 0 || defaultDeadlineSeconds > MAX_DEADLINE_SECONDS) {
            throw new IllegalStateException(
                    "invalid contact deadline configuration: utiltools.contact."
                            + "default-deadline-seconds=" + defaultDeadlineSeconds
                            + " must be within 0.." + MAX_DEADLINE_SECONDS);
        }
        // REQ-05: a non-positive per-client gate capacity would silently disable the bound.
        if (maxClientDispatchGates <= 0) {
            throw new IllegalStateException(
                    "invalid contact dispatch gate configuration: utiltools.contact."
                            + "max-client-dispatch-gates=" + maxClientDispatchGates
                            + " must be positive");
        }
        this.clock = clock;
        this.executor = new ThreadPoolExecutor(workerCount, workerCount, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(this.queueCapacity),
                r -> {
                    Thread thread = new Thread(r,
                            "contact-dispatch-" + ThreadLocalRandom.current().nextInt(1_000_000));
                    thread.setDaemon(true);
                    return thread;
                },
                new ThreadPoolExecutor.AbortPolicy());
        this.cleanup = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "contact-submission-cleanup");
            thread.setDaemon(true);
            return thread;
        });
        if (cleanupIntervalMs > 0) {
            cleanup.scheduleAtFixedRate(this::evictExpiredSubmissionsSafe,
                    cleanupIntervalMs, cleanupIntervalMs, TimeUnit.MILLISECONDS);
        } else {
            // The sweep is a test-only kill switch; leave the (daemon) executor inert.
            cleanup.shutdown();
        }
        // REQ-03: one daemon dispatcher owns every hand-off to the pool, so the lanes — not the
        // pool queue — decide which client's attempt takes the next worker slot.
        this.fairDispatcher = new Thread(this::dispatchLoop, "contact-fair-dispatcher");
        this.fairDispatcher.setDaemon(true);
        this.fairDispatcher.start();
    }

    /** Optional journal injection; auditing stays best effort (INV-C2 / INV-C3). */
    @Autowired(required = false)
    public void setAuditJournal(AuditJournalService journal) {
        this.journal = journal;
    }

    /**
     * REQ-01: the live snapshot of the process-wide dispatch suspension gate. Read under
     * {@link #registryLock} so it can never observe a half-applied suspend or resume; the read
     * mutates nothing and opens and closes no journal entry (INV-G2).
     *
     * @return {@code suspended = false} with all detail components {@code null} while released, or
     *         the active {@code suspensionId}, {@code suspendedAt} and reason while closed
     */
    public ContactDispatchGateResponse dispatchGate() {
        synchronized (registryLock) {
            return gateSnapshotLocked();
        }
    }

    /**
     * REQ-01 / REQ-04: closes the process-wide admission gate under {@link #registryLock}. Every
     * admission that takes the same lock afterwards — a submit, a retry, a redrive and a due
     * automatic retry — is refused with {@code 409 CONTACT_DISPATCH_SUSPENDED} before it reserves
     * capacity, so once this returns no submission can enter {@code DISPATCHING}. Already-admitted
     * {@code QUEUED} / {@code DISPATCHING} attempts keep dispatching, heartbeat, cancel and be
     * reaped, and no submission row field is rewritten here.
     *
     * @param reason the operator's bounded reason (already validated as 1..200 printable chars)
     * @return the newly closed gate snapshot, including the release token
     * @throws ContactDispatchGateConflictException when the gate is already closed; the active
     *         suspension is left untouched
     */
    public ContactDispatchGateResponse suspendDispatch(String reason) {
        synchronized (registryLock) {
            // REQ-01: the controller's bean validation already answered 400 for a malformed reason;
            // the service re-checks the bound so a direct caller cannot publish an unbounded reason.
            if (reason == null || reason.isBlank()
                    || reason.length() > MAX_DISPATCH_SUSPENSION_REASON_LENGTH) {
                throw new IllegalArgumentException("reason must be 1..200 printable characters");
            }
            if (dispatchSuspension != null) {
                throw ContactDispatchGateConflictException
                        .alreadySuspended(dispatchSuspension.suspendedAt());
            }
            dispatchSuspension = new DispatchSuspension(UUID.randomUUID().toString(),
                    clock.instant(), reason);
            return gateSnapshotLocked();
        }
    }

    /**
     * REQ-01 / REQ-04: reopens the gate only for the exact active {@code suspensionId}. A stale or
     * unknown token and a resume with no gate active are both a
     * {@link ContactDispatchGateConflictException} that changes nothing — the release token is
     * dropped on the successful resume, so it can never be replayed. No submission row is
     * rewritten and no journal entry is opened or closed (INV-G2).
     *
     * @param suspensionId the release token handed out by {@link #suspendDispatch(String)}
     * @return the released gate snapshot ({@code suspended = false}, no token retained)
     */
    public ContactDispatchGateResponse resumeDispatch(String suspensionId) {
        synchronized (registryLock) {
            if (dispatchSuspension == null) {
                throw ContactDispatchGateConflictException.notSuspended();
            }
            if (!dispatchSuspension.suspensionId().equals(suspensionId)) {
                throw ContactDispatchGateConflictException
                        .tokenMismatch(dispatchSuspension.suspendedAt());
            }
            // REQ-01: the released interval is echoed once, then dropped, so the token can never be
            // replayed and the next GET reports suspended=false with no components.
            DispatchSuspension released = dispatchSuspension;
            dispatchSuspension = null;
            return new ContactDispatchGateResponse(false, released.suspensionId(),
                    released.suspendedAt(), released.reason());
        }
    }

    /** REQ-01: the gate snapshot projection, always read under {@link #registryLock}. */
    private ContactDispatchGateResponse gateSnapshotLocked() {
        DispatchSuspension gate = dispatchSuspension;
        return gate == null
                ? new ContactDispatchGateResponse(false, null, null, null)
                : new ContactDispatchGateResponse(true, gate.suspensionId(), gate.suspendedAt(),
                        gate.reason());
    }

    /**
     * REQ-01 / REQ-02 / REQ-05 (this task): opens one per-client admission gate. The selector
     * {@code submissionId} resolves to its normalized client key under {@link #registryLock}, so no
     * raw client key is an input, and the returned snapshot carries only the opaque
     * {@code suspensionId}, the selector and the bounded reason — never the key (A-01).
     *
     * <p>Checks run in a fixed order so a refusal mutates nothing (INV-PC2): unknown or purged
     * selector ({@code 404 CONTACT_SUBMISSION_NOT_FOUND}), a live process-wide gate
     * ({@code 409} kind {@code PROCESS_WIDE_GATE_ACTIVE}), a client that is already gated
     * ({@code 409} kind {@code ALREADY_SUSPENDED}), then the bounded gate map
     * ({@code 409} kind {@code CLIENT_GATE_CAPACITY_EXCEEDED}, no eviction). Opening the gate
     * rewrites no submission row, stops none of that client's already-admitted attempts and writes
     * no audit journal entry (INV-PC4 / INV-PC6).</p>
     *
     * @param submissionId the operator-supplied selector submission id (1..64 printable chars)
     * @param reason       the operator's bounded reason (1..200 printable chars)
     * @return the newly opened per-client gate snapshot, including the release token
     */
    public ContactClientDispatchGateResponse suspendClientDispatch(String submissionId,
            String reason) {
        synchronized (registryLock) {
            // The controller's bean validation already answered 400 for a malformed body; the
            // service re-checks the bounds so a direct caller cannot publish unbounded text.
            if (submissionId == null || submissionId.isBlank()
                    || submissionId.length() > MAX_CLIENT_SELECTOR_ID_LENGTH) {
                throw new IllegalArgumentException("submissionId must be 1..64 printable characters");
            }
            if (reason == null || reason.isBlank()
                    || reason.length() > MAX_DISPATCH_SUSPENSION_REASON_LENGTH) {
                throw new IllegalArgumentException("reason must be 1..200 printable characters");
            }
            MutableSubmission selector = requireSubmissionLocked(submissionId);
            if (dispatchSuspension != null) {
                // REQ-05: the process-wide gate overlays every client, so no per-client gate may be
                // opened while it is active.
                throw ContactDispatchGateConflictException
                        .processWideGateActive(dispatchSuspension.suspendedAt());
            }
            String clientKey = normalizeClientKey(selector.clientKey);
            ClientDispatchSuspension live = clientDispatchSuspensions.get(clientKey);
            if (live != null) {
                // REQ-02: single-winner transition - the live gate is left exactly as it is.
                throw ContactDispatchGateConflictException.alreadySuspended(live.suspendedAt());
            }
            if (clientDispatchSuspensions.size() >= maxClientDispatchGates) {
                // REQ-05: bounded state - refuse at the bound instead of evicting a live gate.
                throw ContactDispatchGateConflictException
                        .clientGateCapacityExceeded(maxClientDispatchGates);
            }
            ClientDispatchSuspension gate = new ClientDispatchSuspension(UUID.randomUUID().toString(),
                    selector.submissionId, clock.instant(), reason);
            clientDispatchSuspensions.put(clientKey, gate);
            return clientGateSnapshot(gate);
        }
    }

    /**
     * REQ-01 (this task): the live per-client gates, oldest first. Pure read under
     * {@link #registryLock}: nothing is gated, no row is rewritten and no journal entry is opened.
     * The list is bounded by {@code utiltools.contact.max-client-dispatch-gates} and carries no
     * normalized client key (A-01).
     *
     * @return the live per-client gate snapshots in insertion order
     */
    public List<ContactClientDispatchGateResponse> clientDispatchGates() {
        synchronized (registryLock) {
            List<ContactClientDispatchGateResponse> gates = new ArrayList<>();
            for (ClientDispatchSuspension gate : clientDispatchSuspensions.values()) {
                gates.add(clientGateSnapshot(gate));
            }
            return gates;
        }
    }

    /**
     * REQ-02 (this task): retires one per-client gate only for the exact live {@code suspensionId}.
     * No live gate at all answers {@code 409} kind {@code NOT_SUSPENDED}; a stale or foreign token
     * answers {@code 409} kind {@code TOKEN_MISMATCH} and leaves every live gate in place. The
     * retired token is removed from the map, so a late replay can never release another client's
     * gate (A-02). Both refusals pass {@code suspendedAt = null}: a per-client gate instant belongs
     * to an unnamed third party and is not disclosed (INV-PC3).
     *
     * @param suspensionId the release token handed out by
     *        {@link #suspendClientDispatch(String, String)}
     * @return the retired gate echoed once with {@code suspended = false}
     */
    public ContactClientDispatchGateResponse resumeClientDispatch(String suspensionId) {
        synchronized (registryLock) {
            if (suspensionId == null || suspensionId.isBlank()
                    || suspensionId.length() > MAX_DISPATCH_SUSPENSION_ID_LENGTH) {
                throw new IllegalArgumentException("suspensionId must be 1..64 printable characters");
            }
            if (clientDispatchSuspensions.isEmpty()) {
                throw ContactDispatchGateConflictException.notSuspended();
            }
            String matchedKey = null;
            for (Map.Entry<String, ClientDispatchSuspension> entry
                    : clientDispatchSuspensions.entrySet()) {
                if (entry.getValue().suspensionId().equals(suspensionId)) {
                    matchedKey = entry.getKey();
                    break;
                }
            }
            if (matchedKey == null) {
                throw ContactDispatchGateConflictException.tokenMismatch(null);
            }
            ClientDispatchSuspension released = clientDispatchSuspensions.remove(matchedKey);
            return new ContactClientDispatchGateResponse(false, released.suspensionId(),
                    released.selectorSubmissionId(), released.suspendedAt(), released.reason());
        }
    }

    /**
     * REQ-06 (this task): the read-only delivery-quarantine projection. One {@link #registryLock}
     * section, no journal entry and no counter change, so polling it cannot advance a submission
     * or a quarantine. Entries are keyed only by the opaque {@code quarantineId} — never by the
     * client key, never by a submission payload — and are bounded by
     * {@code delivery-quarantine-max-tracked-clients}.
     *
     * @return the effective threshold, cooldown and bound, the bounded aggregates and the entries
     */
    public ContactDeliveryQuarantineStatusResponse deliveryQuarantineStatus() {
        synchronized (registryLock) {
            return deliveryQuarantine.status();
        }
    }

    /**
     * REQ-06 (this task): the one bounded operator exit from a quarantine. Both fields are
     * validated here as well, before the map is touched, so a malformed id can never be used as an
     * existence oracle; the controller's bean validation answers the same bounds with 400 first.
     * The reset itself answers 404 for an unknown or evicted id (and for every id while the
     * feature is disabled), 409 {@code PROBE_IN_FLIGHT} while a {@code HALF_OPEN} probe owns the
     * entry, 409 {@code NOT_QUARANTINED} for a {@code CLOSED} entry, and otherwise closes the
     * entry and increments {@code operatorResetCount}. No journal entry is opened or closed.
     *
     * @param quarantineId the opaque id observed on the status route
     * @param reason       the bounded operator reason (1..200 printable characters)
     * @return the closed entry projection
     */
    public ContactDeliveryQuarantineEntryResponse resetDeliveryQuarantine(String quarantineId,
            String reason) {
        synchronized (registryLock) {
            if (quarantineId == null || quarantineId.isBlank()
                    || quarantineId.length() > MAX_QUARANTINE_ID_LENGTH) {
                throw new IllegalArgumentException("quarantineId must be 1.."
                        + MAX_QUARANTINE_ID_LENGTH + " printable characters");
            }
            if (reason == null || reason.isBlank()
                    || reason.length() > MAX_QUARANTINE_REASON_LENGTH) {
                throw new IllegalArgumentException("reason must be 1.."
                        + MAX_QUARANTINE_REASON_LENGTH + " printable characters");
            }
            return deliveryQuarantine.reset(quarantineId);
        }
    }

    /** REQ-01: the per-client gate projection, always read under {@link #registryLock}. */
    private ContactClientDispatchGateResponse clientGateSnapshot(ClientDispatchSuspension gate) {
        return new ContactClientDispatchGateResponse(true, gate.suspensionId(),
                gate.selectorSubmissionId(), gate.suspendedAt(), gate.reason());
    }

    /**
     * REQ-01 / REQ-06: the one client-identity normalization this task adds - the same rule
     * {@code enqueueLocked} already applies, so a legacy null-key row is gated as
     * {@code unknown} and never as a distinct bucket.
     */
    private static String normalizeClientKey(String clientKey) {
        return clientKey == null ? ClientKeyResolver.UNKNOWN_CLIENT : clientKey;
    }

    /**
     * REQ-01: the qualified idempotency identity of a submission. The client component goes through
     * {@link #normalizeClientKey(String)}, i.e. exactly the normalization the quota, gate and charge
     * accounting use (INV-CSK-1), and a missing caller key still means "no idempotency"
     * ({@code null}, never registered).
     */
    private static ClientScopedKey scopedKey(String clientKey, String idempotencyKey) {
        return idempotencyKey == null
                ? null
                : new ClientScopedKey(normalizeClientKey(clientKey), idempotencyKey);
    }

    /** Row overload: the mapping this row owns, or {@code null} when it carries no key. */
    private static ClientScopedKey scopedKey(MutableSubmission submission) {
        return scopedKey(submission.clientKey, submission.idempotencyKey);
    }

    /**
     * REQ-02 / REQ-03 / REQ-04: the admission fence. Called at the top of every admission
     * critical section — submit, retry, redrive and the automatic-retry admission — before any
     * capacity is reserved, so a refusal mutates nothing at all: no attempt, no {@code DISPATCHING}
     * status, no execution lease, no journal entry, no {@code maxAttempts} extension, no redrive
     * spent, no idempotency mapping and no quota charge (INV-CQ1). Because the check and the
     * reservation share {@link #registryLock}, a suspend that has returned can never be overtaken
     * by an admission.
     */
    private void requireDispatchGateOpenLocked(String clientKey) {
        DispatchSuspension gate = dispatchSuspension;
        if (gate != null) {
            throw ContactDispatchSuspendedException.suspended(gate.suspendedAt());
        }
        // REQ-03 (this task): the per-client gate is checked by the same fence, in the same
        // registryLock section, so precedence is explicit - the process-wide gate always wins
        // (INV-PC5) and a per-client refusal reuses 409 CONTACT_DISPATCH_SUSPENDED exactly.
        ClientDispatchSuspension clientGate =
                clientDispatchSuspensions.get(normalizeClientKey(clientKey));
        if (clientGate != null) {
            throw ContactDispatchSuspendedException.suspended(clientGate.suspendedAt());
        }
    }

    /**
     * REQ-03 (this task): the per-delivery-identity quarantine fence. Called from the same
     * admission sites the dispatch fence above already guards, immediately after it and before any
     * capacity is reserved, so the frozen precedence holds (process-wide gate, per-client gate,
     * delivery quarantine, then quota / pending budget / queue) and a refusal mutates nothing at
     * all: no row, idempotency mapping, attempt generation, journal entry, quota charge, pending
     * slot, redrive budget, lane entry or quarantine entry.
     *
     * <p>Called only under {@link #registryLock}, so the gate and the probe claim it authorises are
     * one atomic decision. The client key is normalized exactly as the quota and gate accounting
     * normalize it, and it is never surfaced by the refusal.</p>
     */
    private void requireDeliveryQuarantineOpenLocked(String clientKey) {
        deliveryQuarantine.requireAdmissionOpen(normalizeClientKey(clientKey),
                Instant.now(clock), this::probeOwnerLiveLocked);
    }

    /**
     * REQ-05 (this task): liveness of a claimed probe token, read under {@link #registryLock}. The
     * token still owns a live attempt only while the row exists, is still at that generation and
     * epoch, and is still {@code DISPATCHING}: anything else means no path can deliver its outcome,
     * so the gate-time repair may release the probe instead of stranding the client.
     */
    private boolean probeOwnerLiveLocked(String submissionId, int generation, long epoch) {
        MutableSubmission owner = submissionId == null ? null : submissions.get(submissionId);
        return owner != null && owner.attempt == generation
                && owner.dispatchEpoch == epoch
                && owner.status == ContactStatus.DISPATCHING;
    }

    /**
     * REQ-04 (this task): claims the client's single {@code HALF_OPEN} probe for an admission that
     * has already reserved every other resource, keyed by the {@code (submissionId, generation,
     * epoch)} token the row already carries. A no-op unless the entry is quarantined, holds no
     * probe and is at or past {@code nextProbeAt}, so of many simultaneous admissions at cooldown
     * expiry exactly one becomes the probe and the rest are refused by the fence. Called only under
     * {@link #registryLock}, from inside the same lock section as the admission.
     */
    private void claimProbeLocked(String clientKey, String submissionId, int generation) {
        MutableSubmission row = submissions.get(submissionId);
        if (row == null) {
            return;
        }
        deliveryQuarantine.claimProbe(normalizeClientKey(clientKey), submissionId, generation,
                row.dispatchEpoch, Instant.now(clock));
    }

    /**
     * REQ-04 (this task): releases a probe whose admission was rolled back or whose attempt ended
     * without a delivery outcome (cancel, pause, deadline expiry, reaping, operator abort), exactly
     * once and only for the current owner. A no-op when this row owns no probe, so a double release
     * or a stale token can never clear another attempt's probe. Called only under
     * {@link #registryLock}.
     */
    private void releaseProbeLocked(MutableSubmission submission, int generation, long epoch) {
        deliveryQuarantine.releaseProbe(normalizeClientKey(submission.clientKey),
                submission.submissionId, generation, epoch, Instant.now(clock));
    }

    /**
     * REQ-02 / REQ-05 (this task): the one dispatch terminal funnel into the quarantine state
     * machine. Only a current-generation countable failure ({@code CONTACT_DISPATCH_FAILED} or
     * {@code CONTACT_DELIVERY_LEASE_EXPIRED}) increments the streak; a {@code DELIVERED} outcome
     * resets it (and closes the entry when it owned the probe). Every other outcome — a cancel, a
     * pause, a deadline expiry, a reap, an operator abort — is a probe rollback, never a failure.
     * The {@code (submissionId, generation, epoch)} token fences a late completion from a reaped,
     * superseded or post-probe attempt, which therefore cannot change the current state. Called
     * only under {@link #registryLock}, after the row's own terminal fields are final.
     */
    private void recordDeliveryOutcomeLocked(MutableSubmission submission, int generation,
            long epoch, ContactStatus target, String error, Instant now) {
        String clientKey = normalizeClientKey(submission.clientKey);
        if (target == ContactStatus.DELIVERED) {
            deliveryQuarantine.recordSuccess(clientKey, submission.submissionId, generation, epoch,
                    now);
            return;
        }
        if (CONTACT_DISPATCH_FAILED.equals(error)
                || CONTACT_DELIVERY_LEASE_EXPIRED.equals(error)) {
            deliveryQuarantine.recordFailure(clientKey, submission.submissionId, generation, epoch,
                    now);
            return;
        }
        deliveryQuarantine.releaseProbe(clientKey, submission.submissionId, generation, epoch, now);
    }

    /**
     * Registers a submission and queues its first attempt (REQ-01 / REQ-02 / REQ-04 / REQ-05).
     *
     * <p>Same key + same normalized payload returns the existing snapshot without a second
     * dispatch; the same key + a different payload answers 409
     * {@code CONTACT_IDEMPOTENCY_CONFLICT} and leaves the original row untouched; a saturated
     * registry answers 429 {@code CONTACT_QUEUE_FULL}, and a client that already holds its quota
     * of non-terminal submissions answers 429 {@code CONTACT_QUOTA_EXCEEDED} — both with the
     * admission fully rolled back.</p>
     *
     * @return a snapshot of the accepted submission: {@code DISPATCHING} (the attempt is
     *         admitted and its execution lease stamped the moment its pool slot is reserved)
     */
    public ContactSubmissionResponse submit(ContactSubmissionRequest request) {
        return submit(request, ClientKeyResolver.UNKNOWN_CLIENT);
    }

    /**
     * Registers a submission on behalf of one client (REQ-01 / REQ-02 / REQ-03).
     *
     * <p>The non-terminal submissions of {@code clientKey} are counted against
     * {@code utiltools.contact.max-active-submissions-per-client}, and the admitted attempt waits
     * on that client's lane until the fair dispatcher serves it, so one caller can no longer occupy
     * every worker slot and head-of-line-block the others.</p>
     *
     * @param request   the submission payload
     * @param clientKey the caller identity from {@link ClientKeyResolver} (normalized)
     * @return a snapshot of the accepted submission
     */
    public ContactSubmissionResponse submit(ContactSubmissionRequest request, String clientKey) {
        String resolvedClient = clientKey == null ? ClientKeyResolver.UNKNOWN_CLIENT : clientKey;
        String name = request.name().trim();
        String email = request.email().trim();
        String message = request.message().trim();
        String key = normalizeKey(request.idempotencyKey());
        // REQ-02: the effective bound is resolved exactly once per submission - the request's own
        // deadlineSeconds when supplied, otherwise the server default - and frozen below as
        // admittedAt + effectiveSeconds (final on the row, so retry / redrive / heartbeat and both
        // sweeps can only read it).
        int effectiveDeadlineSeconds = request.deadlineSeconds() != null
                ? request.deadlineSeconds() : defaultDeadlineSeconds;
        // REQ-03: the value actually used participates in the fingerprint, so the same key with the
        // same payload and the same effective deadline replays while a different deadline conflicts.
        String fingerprint = fingerprint(name, email, message, effectiveDeadlineSeconds);
        synchronized (registryLock) {
            Instant admittedAt = Instant.now(clock);
            Instant deadlineAt = effectiveDeadlineSeconds > 0
                    ? admittedAt.plusSeconds(effectiveDeadlineSeconds) : null;
            evictExpiredLocked(admittedAt);
            // REQ-01: looked up and registered under the same composite, so the index is per client
            // and only the caller's own key can hit its row.
            ClientScopedKey scoped = scopedKey(resolvedClient, key);
            if (scoped != null) {
                String existingId = idempotencyIndex.get(scoped);
                if (existingId != null) {
                    MutableSubmission existing = submissions.get(existingId);
                    if (existing == null) {
                        // Row already evicted: drop the dangling mapping so the key is usable again
                        // (INV-C5).
                        idempotencyIndex.remove(scoped);
                    } else {
                        if (existing.fingerprint.equals(fingerprint)) {
                            // Idempotent duplicate: no second dispatch and no second charge
                            // (REQ-04) — the existing row keeps its single quota slot.
                            return snapshot(existing);
                        }
                        throw new ContactIdempotencyConflictException(key, existing.submissionId);
                    }
                }
            }
            // REQ-02 (this task): a new submission is refused while the operator gate is closed,
            // before any capacity, row, index entry, charge or journal entry exists. An idempotent
            // replay of an existing row already returned above and is therefore still served.
            requireDispatchGateOpenLocked(resolvedClient);
            // REQ-03 (this task): the quarantine fence sits directly behind the two dispatch
            // gates, inside the same registryLock section, before capacity is reserved.
            requireDeliveryQuarantineOpenLocked(resolvedClient);
            reserveAdmissionLocked(resolvedClient);
            MutableSubmission submission = new MutableSubmission(UUID.randomUUID().toString(), name,
                    email, message, key, fingerprint, admittedAt,
                    admissionOrder.incrementAndGet(), maxAttempts, deadlineAt);
            submission.clientKey = resolvedClient;
            submissions.put(submission.submissionId, submission);
            if (scoped != null) {
                idempotencyIndex.put(scoped, submission.submissionId);
            }
            try {
                // REQ-02 / REQ-04: the row is charged before it can be dispatched, so the release
                // on its terminal transition is exactly one slot.
                // REQ-01 (this task): the caller's request id is captured with the row, before the
                // attempt is handed to the executor, so a pooled worker can never mislabel it.
                submission.attemptRequestIds.put(1, RequestContext.get());
                markChargedLocked(submission);
                admitAttemptLocked(submission, 1);
                enqueueLocked(submission.submissionId, 1, resolvedClient);
                // REQ-04 (this task): every reservation succeeded, so this admission may now
                // claim the client's single HALF_OPEN probe slot (a no-op unless the entry is
                // probe-eligible). The token is the (id, generation, epoch) already stamped on
                // the row, so no new field is needed.
                claimProbeLocked(resolvedClient, submission.submissionId, 1);
            } catch (RuntimeException e) {
                // INV-C4: atomic rollback — close the opened journal entry, drop the row and its
                // lane entry, release the reserved charge. The code is taken from the failure
                // itself (quota vs. global gate) rather than assumed to be saturation.
                failQuietly(submission, 1, admissionErrorCode(e, CONTACT_QUEUE_FULL));
                rollbackAdmissionLocked(submission);
                throw e;
            }
            return snapshot(submission);
        }
    }

    /**
     * Reads one submission's current snapshot (REQ-01); unknown ids answer 404
     * {@code CONTACT_SUBMISSION_NOT_FOUND}.
     *
     * @param submissionId the submission id
     * @return the submission's current snapshot
     */
    public ContactSubmissionResponse get(String submissionId) {
        synchronized (registryLock) {
            return snapshot(requireSubmissionLocked(submissionId));
        }
    }

    /**
     * Newest-first submission snapshots (REQ-01); a row's position is fixed at admission, so a
     * retry never bumps it.
     *
     * @param limit an optional limit clamped to {@code [1, MAX_LIST_LIMIT]}; {@code null} falls
     *        back to {@code DEFAULT_LIST_LIMIT}
     * @return at most {@code limit} snapshots, newest first
     */
    public List<ContactSubmissionResponse> list(Integer limit) {
        int clamped = clampLimit(limit);
        synchronized (registryLock) {
            evictExpiredLocked(Instant.now(clock));
            List<ContactSubmissionResponse> result = new ArrayList<>();
            submissions.values().stream()
                    .sorted(Comparator.comparingLong((MutableSubmission s) -> s.admissionOrder)
                            .reversed().thenComparing(s -> s.submissionId))
                    .limit(clamped)
                    .map(this::snapshot)
                    .forEach(result::add);
            return result;
        }
    }

    /**
     * Read-only aggregate of the dead-letter/redrive budgets (REQ-03), the contact-side sibling of
     * the audit journal's quarantine status.
     *
     * <p>One {@code registryLock} section reads the whole registry, so the counts are one registry
     * instant: {@code deadLetteredCount} counts the {@link ContactStatus#DEAD_LETTERED} rows,
     * {@code redriveExhaustedCount} the subset whose redrive budget is spent
     * ({@code redrives == maxRedrives} — {@code redrive} refuses at {@code redrives >= maxRedrives},
     * so the equality is complete), {@code pendingCount} the {@code QUEUED} and {@code DISPATCHING}
     * rows, and {@code pendingDispatchGate} the {@code workerCount + queueCapacity} admission gate
     * they are bounded by.</p>
     *
     * <p>REQ-05 (this task): a {@code PAUSED} row is retained and quota-holding but <em>not</em>
     * pending — {@code pendingCount} keeps counting only {@code QUEUED} and {@code DISPATCHING},
     * while {@code retainedSubmissionCount} ({@code submissions.size()}) includes the paused rows, so the
     * capacity lie (T-PR-1) is visible in both directions.</p>
     *
     * <p>Pure read (INV-QS-C3): nothing is dispatched or enqueued, {@code pendingAttempts} is not
     * touched, no row or lease field is written, the clock is not read for eviction and no
     * {@code CONTACT_SUBMIT} journal entry is opened, so polling it cannot advance a submission.
     * Counts only — no name, email, message or id appears in the response.</p>
     *
     * <p>{@code registryLock} alone is enough here (unlike the jobs projection, which also takes the
     * per-row monitor): every writer of a submission row — admit, dispatch, complete, fail, redrive —
     * mutates its row only inside {@code synchronized (registryLock)}, so a single lock section sees a
     * consistent point-in-time view and no row monitor has to be acquired.</p>
     *
     * @return one point-in-time aggregate of the configured redrive budget and the current counts
     */
    public ContactQuarantineStatusResponse quarantineStatus() {
        synchronized (registryLock) {
            int deadLettered = 0;
            int redriveExhausted = 0;
            int pending = 0;
            for (MutableSubmission submission : submissions.values()) {
                if (submission.status == ContactStatus.DEAD_LETTERED) {
                    deadLettered++;
                    if (submission.redrives == maxRedrives) {
                        redriveExhausted++;
                    }
                }
                if (submission.status == ContactStatus.QUEUED
                        || submission.status == ContactStatus.DISPATCHING) {
                    pending++;
                }
            }
            return new ContactQuarantineStatusResponse(maxRedrives, deadLettered, redriveExhausted,
                    pending, workerCount + queueCapacity, submissions.size(),
                    maxActiveSubmissionsPerClient, maxDispatchingPerClient,
                    maxPendingSubmissionsPerClient, purgeLog.size(), maxPauseSeconds);
        }
    }

    /**
     * The operator-only removal path for a quarantined submission (REQ-01 / REQ-02 / REQ-03):
     * removes exactly one {@link ContactStatus#DEAD_LETTERED} row whose generation still equals
     * {@code expectedAttempt}, releases its quota charge and its idempotency mapping, and appends
     * exactly one payload-free {@link ContactPurgeRecord} tombstone.
     *
     * <p>Every refusal happens before the first mutation and leaves the row, the idempotency index,
     * the quota counters and the tombstone log byte-identical: an unknown id answers 404 via
     * {@link ContactSubmissionNotFoundException}, and a live or retryable status ({@code QUEUED},
     * {@code DISPATCHING}, {@code FAILED}, {@code DELIVERED}, {@code CANCELLED}) or a stale
     * generation answers {@link ContactTransitionConflictException} (409). A second purge of the
     * same id therefore answers 404 and writes no second tombstone (REQ-06).</p>
     *
     * <p>Unlike {@link #redrive}, which re-opens the attempt budget, a purge ends the submission:
     * the row and its payload leave the registry, and only the tombstone — submission id, attempt,
     * prior status, redrive count and purge instant — remains, so a name, email, message or
     * fingerprint is never retained by this path (REQ-03).</p>
     *
     * @param submissionId   the submission id
     * @param expectedAttempt the generation the caller believes it is reclaiming (1-based)
     * @return the tombstone appended for the purged generation
     */
    public ContactPurgeRecord purge(String submissionId, int expectedAttempt) {
        synchronized (registryLock) {
            MutableSubmission submission = requireSubmissionLocked(submissionId);
            if (submission.status != ContactStatus.DEAD_LETTERED) {
                throw new ContactTransitionConflictException(submission.submissionId, submission.status,
                        submission.attempt, submission.maxAttempts,
                        "may only be purged while DEAD_LETTERED");
            }
            if (submission.attempt != expectedAttempt) {
                throw new ContactTransitionConflictException(submission.submissionId, submission.status,
                        submission.attempt, submission.maxAttempts,
                        "has moved to attempt " + submission.attempt
                                + ", the request fences attempt " + expectedAttempt);
            }
            // REQ-03: stamp the tombstone from the row's own fields before the row is dropped, so
            // the audit record is exactly the generation that was fenced.
            ContactPurgeRecord tombstone = new ContactPurgeRecord(submission.submissionId,
                    submission.attempt, submission.status, submission.redrives,
                    Instant.now(clock));
            // The row, its conditional idempotency mapping and its quota slot leave exactly as a
            // retention eviction would drop them, so the key is immediately reusable (INV-C5).
            dropRowLocked(submission);
            // REQ-03 belt-and-braces: the sweep above already withdrew this generation's lane
            // entry (a DEAD_LETTERED row owns none anyway); re-sweeping means an orphaned entry
            // for the purged generation can never be dispatched late.
            withdrawLaneEntryLocked(submission.submissionId, submission.attempt);
            if (laneEntryExistsLocked(submission.submissionId, submission.attempt)) {
                log.warn("contact purge left a lane entry for purged generation {} of {}",
                        submission.attempt, submission.submissionId);
            }
            // REQ-04: newest first, bounded by the configured capacity (the operator-log pattern).
            purgeLog.addFirst(tombstone);
            while (purgeLog.size() > purgeTombstoneCapacity) {
                purgeLog.removeLast();
            }
            return tombstone;
        }
    }

    /**
     * Read-only, payload-free listing of the purge tombstone log (REQ-04), newest first, clamped
     * to {@code [1, MAX_LIST_LIMIT]} exactly like {@link #list}.
     *
     * <p>Pure read: the registry, the quota counters, the lane ring and the tombstone log are all
     * untouched, so repeated polling cannot advance a submission or append a record. The rows
     * carry no name, email, message or fingerprint.</p>
     *
     * @param limit an optional limit clamped to {@code [1, MAX_LIST_LIMIT]}; {@code null} falls
     *              back to {@link #DEFAULT_LIST_LIMIT}
     * @return the newest tombstones with the effective limit and the configured capacity
     */
    public ContactPurgeLogResponse purgeLog(Integer limit) {
        int clamped = clampLimit(limit);
        synchronized (registryLock) {
            List<ContactPurgeRecord> purges = new ArrayList<>();
            for (ContactPurgeRecord record : purgeLog) {
                if (purges.size() >= clamped) {
                    break;
                }
                purges.add(record);
            }
            return new ContactPurgeLogResponse(List.copyOf(purges), clamped,
                    purgeTombstoneCapacity);
        }
    }

    /** REQ-04/REQ-05: the tombstone count the quarantine projection reconciles against. */
    public int purgeLogSize() {
        synchronized (registryLock) {
            return purgeLog.size();
        }
    }

    /**
     * Operator-fenced abort-to-quarantine (REQ-01..REQ-05): the post-dispatch escape for a
     * submission stuck in {@code DISPATCHING} behind a live, heartbeated lease. It moves
     * <em>exactly one</em> in-flight generation to {@code DEAD_LETTERED} with the bounded error
     * {@link #CONTACT_OPERATOR_ABORTED}, through the single terminalization funnel
     * ({@link #terminalizeLocked}), so the lane entry withdrawal, the charge and
     * {@code pendingAttempts} release and the {@code CONTACT_SUBMIT} journal close stay
     * exactly-once (INV-C1 / INV-C2). The abort opens no journal entry of its own and declares no
     * new {@code OperationType}.
     *
     * <p>The gates run in the fixed order of the design table, under {@link #registryLock} and
     * before the first mutation, so every refusal leaves the row, the counters, the lane ring and
     * the journal untouched (INV-AB-2): an unknown id is {@link ContactSubmissionNotFoundException}
     * (404); a repeat abort of an <em>operator-aborted</em> {@code DEAD_LETTERED} row at the same
     * attempt is idempotent and answers the existing snapshot with no write and no second abort
     * record; any other non-{@code DISPATCHING} row (pre-dispatch rows belong to {@link #cancel},
     * delivered/failed rows are terminal, an auto-quarantined row keeps its retryable error) is a
     * {@link ContactTransitionConflictException} (409); a stale generation
     * ({@code submission.attempt != attempt}) is the same bounded 409.</p>
     *
     * <p>The captured worker thread is interrupted at most once, best-effort, inside the lock —
     * the abort never joins, sleeps or otherwise blocks on it while holding
     * {@link #registryLock} (INV-C11). Exactly one payload-free {@link ContactAbortRecord} is
     * appended to the bounded abort log for the winning abort, and the eviction keeps the log at
     * {@link #ABORT_LOG_CAPACITY} records, oldest first dropped.</p>
     *
     * @param submissionId the submission id
     * @param attempt      the in-flight generation the operator believes it is quarantining
     * @param reason       the validated operator reason (1..200 printable characters)
     * @return a {@code DEAD_LETTERED} snapshot carrying {@code CONTACT_OPERATOR_ABORTED}
     */
    public ContactSubmissionResponse abort(String submissionId, int attempt, String reason) {
        synchronized (registryLock) {
            MutableSubmission submission = requireSubmissionLocked(submissionId);
            // Gate 3: an idempotent repeat of a winning abort writes nothing, closes nothing and
            // appends no second record (REQ-04).
            if (submission.status == ContactStatus.DEAD_LETTERED
                    && CONTACT_OPERATOR_ABORTED.equals(submission.error)
                    && submission.attempt == attempt) {
                return snapshot(submission);
            }
            // Gate 4: only an in-flight attempt is abortable; DELETE owns the pre-dispatch rows
            // and an auto-quarantined row keeps its retryable error (REQ-02).
            if (submission.status != ContactStatus.DISPATCHING) {
                throw new ContactTransitionConflictException(submission.submissionId, submission.status,
                        submission.attempt, submission.maxAttempts,
                        "may only be aborted while DISPATCHING");
            }
            // Gate 5: the generation fence - a stale operator view cannot quarantine attempt+1.
            if (submission.attempt != attempt) {
                throw new ContactTransitionConflictException(submission.submissionId, submission.status,
                        submission.attempt, submission.maxAttempts, "stale attempt generation");
            }
            Instant now = Instant.now(clock);
            // REQ-03: read the worker handle before the funnel clears it, so the interrupt below
            // can still name this generation's thread.
            DispatchWorker captured = submission.dispatchWorker;
            terminalizeLocked(submission, ContactStatus.DEAD_LETTERED, CONTACT_OPERATOR_ABORTED, now);
            // INV-C11: at most one interrupt, best-effort, never joining or sleeping under the lock.
            if (captured != null && captured.generation() == attempt
                    && captured.thread() != Thread.currentThread()) {
                captured.thread().interrupt();
            }
            // REQ-05: exactly one payload-free record per winning abort, newest first, bounded.
            abortLog.addFirst(new ContactAbortRecord(submission.submissionId, attempt,
                    ContactStatus.DISPATCHING, ContactStatus.DEAD_LETTERED, submission.redrives,
                    reason, now));
            while (abortLog.size() > ABORT_LOG_CAPACITY) {
                abortLog.removeLast();
            }
            return snapshot(submission);
        }
    }

    /**
     * Read-only, payload-free listing of the abort log (REQ-06), newest first, clamped to
     * {@code [1, MAX_LIST_LIMIT]} exactly like {@link #list} and {@link #purgeLog}.
     *
     * <p>Pure read: the registry, the quota counters, the lane ring, the journal and the abort log
     * are all untouched, so repeated polling cannot advance a submission or append a record. The
     * rows carry no name, email, message, message length, idempotency key or client key.</p>
     *
     * @param limit an optional limit clamped to {@code [1, MAX_LIST_LIMIT]}; {@code null} falls
     *              back to {@link #DEFAULT_LIST_LIMIT}
     * @return the newest abort records with the effective limit and the fixed capacity
     */
    public ContactAbortLogResponse abortLog(Integer limit) {
        int clamped = clampLimit(limit);
        synchronized (registryLock) {
            List<ContactAbortRecord> aborts = new ArrayList<>();
            for (ContactAbortRecord record : abortLog) {
                if (aborts.size() >= clamped) {
                    break;
                }
                aborts.add(record);
            }
            return new ContactAbortLogResponse(List.copyOf(aborts), clamped, ABORT_LOG_CAPACITY);
        }
    }

    /**
     * Bounded operator deadline extension (REQ-01..REQ-05, this task): the only exit from a
     * deadline-failed submission. Legal only from {@code FAILED} carrying
     * {@code CONTACT_DEADLINE_EXCEEDED}, only at the row's current {@code attempt} (the generation
     * fence), only once the total-life bound has actually passed, and only while the per-submission
     * budget {@code utiltools.contact.max-deadline-extensions} has room left.
     *
     * <p>One {@code registryLock} critical section runs the gates of the design table in order —
     * unknown id (404), not {@code FAILED}, a different {@code FAILED} error, a stale generation, a
     * still-live deadline, a spent budget (all 409), a closed process-wide or per-client dispatch
     * gate (409 {@code CONTACT_DISPATCH_SUSPENDED}, raised outside the {@code try} so no journal
     * entry is written), the per-client quota (429 {@code CONTACT_QUOTA_EXCEEDED}) and the
     * pending-attempt cap (429 {@code CONTACT_QUEUE_FULL}) — before the first mutation, so a
     * refusal leaves the snapshot, the idempotency mapping, the quota counters, the lane ring, the
     * journal and the extension log byte-identical (INV-EX1).</p>
     *
     * <p>A winning call moves the deadline strictly forward ({@code extendDeadline} is the only
     * writer of {@code deadlineAt} outside admission; INV-D1 amended, INV-EX3), admits the row as
     * {@code attempt + 1} / {@code QUEUED} through the same {@link #reserveAdmissionLocked(String)}
     * → {@link #admitAttemptLocked} → {@link #enqueueLocked} machinery {@link #redrive} uses (so
     * exactly one new {@code CONTACT_SUBMIT} journal entry is opened, with no new
     * {@code OperationType}), increments {@code deadlineExtensions} once and appends exactly one
     * payload-free {@link ContactDeadlineExtensionRecord} (INV-EX2). A refused admission restores
     * the exact pre-call {@code FAILED} snapshot, including the original {@code deadlineAt} and the
     * extension count, and releases the reserved slot exactly once (REQ-04).</p>
     *
     * @param submissionId     the submission id
     * @param attempt          the deadline-failed generation the operator is extending
     * @param extensionSeconds the validated extension in seconds ({@code 1..3600})
     * @param reason           the validated operator reason (1..200 printable characters)
     * @return a snapshot of the re-admitted submission: {@code DISPATCHING} with
     *         {@code attempt == previousAttempt + 1} and the fresh future {@code deadlineAt}
     */
    public ContactSubmissionResponse extendDeadline(String submissionId, int attempt,
            int extensionSeconds, String reason) {
        synchronized (registryLock) {
            MutableSubmission submission = requireSubmissionLocked(submissionId);
            // Gate 3: only the deadline-failed population of FAILED rows is extendable (REQ-02).
            if (submission.status != ContactStatus.FAILED) {
                throw new ContactTransitionConflictException(submission.submissionId, submission.status,
                        submission.attempt, submission.maxAttempts,
                        "may only be extended while FAILED");
            }
            // Gate 4: a different FAILED error is a real dispatch failure, not a lapsed bound.
            if (submission.error == null || !CONTACT_DEADLINE_EXCEEDED.equals(submission.error)) {
                throw new ContactTransitionConflictException(submission.submissionId, submission.status,
                        submission.attempt, submission.maxAttempts,
                        "has not failed with CONTACT_DEADLINE_EXCEEDED");
            }
            // Gate 5: the generation fence - a stale operator view cannot extend attempt+1.
            if (submission.attempt != attempt) {
                throw new ContactTransitionConflictException(submission.submissionId, submission.status,
                        submission.attempt, submission.maxAttempts, "stale attempt generation");
            }
            Instant now = Instant.now(clock);
            // Gate 6: nothing to extend while the bound is still live (the same at-or-before
            // predicate as pastDeadline).
            if (submission.deadlineAt == null || submission.deadlineAt.isAfter(now)) {
                throw new ContactTransitionConflictException(submission.submissionId, submission.status,
                        submission.attempt, submission.maxAttempts,
                        "has not passed its total-life deadline");
            }
            // Gate 7: the bounded per-submission budget; with max-deadline-extensions=0 this
            // always fires, so the route is disabled rather than silently unlimited.
            if (submission.deadlineExtensions >= maxDeadlineExtensions) {
                throw new ContactTransitionConflictException(submission.submissionId, submission.status,
                        submission.attempt, submission.maxAttempts,
                        "has exhausted its " + maxDeadlineExtensions + " deadline extensions");
            }
            // Gate 8 (REQ-04): a closed process-wide or per-client gate refuses before any
            // mutation and outside the try below, so the refusal opens and closes no journal entry
            // (INV-G2).
            requireDispatchGateOpenLocked(submission.clientKey);
            // REQ-03 (this task): the delivery-quarantine fence sits directly behind the dispatch
            // gates, in the same registryLock section and before any capacity is reserved, so a
            // refusal mutates nothing and writes no journal entry.
            requireDeliveryQuarantineOpenLocked(submission.clientKey);
            int previousAttempt = submission.attempt;
            int previousMaxAttempts = submission.maxAttempts;
            Instant previousDeadlineAt = submission.deadlineAt;
            String previousError = submission.error;
            Instant previousCompletedAt = submission.completedAt;
            Instant previousStartedAt = submission.startedAt;
            Instant previousHeartbeatAt = submission.lastHeartbeatAt;
            Instant previousLeaseExpiresAt = submission.executionLeaseExpiresAt;
            Instant previousNextRetryAt = submission.nextRetryAt;
            int previousDeadlineExtensions = submission.deadlineExtensions;
            int nextAttempt = previousAttempt + 1;
            // The extending caller's request id is captured here, under the lock, before the
            // attempt is handed to the executor.
            String requestId = RequestContext.get();
            boolean reserved = false;
            try {
                reserveAdmissionLocked(submission.clientKey);
                reserved = true;
                // REQ-03: the extended attempt is charged to the row's client until its next
                // terminal transition.
                markChargedLocked(submission);
                // INV-EX3: strictly forward, because the old value is <= now and extensionSeconds
                // is at least 1 second.
                submission.deadlineAt = now.plusSeconds(extensionSeconds);
                submission.maxAttempts = nextAttempt;
                submission.attempt = nextAttempt;
                submission.status = ContactStatus.QUEUED;
                submission.startedAt = null;
                submission.completedAt = null;
                submission.error = null;
                submission.lastHeartbeatAt = null;
                submission.executionLeaseExpiresAt = null;
                submission.nextRetryAt = null;
                submission.attemptRequestIds.put(nextAttempt, requestId);
                admitAttemptLocked(submission, nextAttempt);
                enqueueLocked(submission.submissionId, nextAttempt, submission.clientKey);
                // REQ-04 (this task): the admission is complete, so it may claim the client's
                // single HALF_OPEN probe slot; the rollback below releases it again.
                claimProbeLocked(submission.clientKey, submission.submissionId, nextAttempt);
                // INV-EX2: budget and record move only after the admission fully succeeded, so a
                // refusal can never spend budget, append a record or leak a slot.
                submission.deadlineExtensions = previousDeadlineExtensions + 1;
                deadlineExtensionLog.addFirst(new ContactDeadlineExtensionRecord(
                        submission.submissionId, previousAttempt, nextAttempt, previousDeadlineAt,
                        submission.deadlineAt, submission.deadlineExtensions, reason, now));
                while (deadlineExtensionLog.size() > DEADLINE_EXTENSION_LOG_CAPACITY) {
                    deadlineExtensionLog.removeLast();
                }
            } catch (RuntimeException e) {
                if (!reserved) {
                    // A gate-refused extension mutates no row and no counter (INV-EX1); the
                    // attempt is still audited and closed once with the code its gate carries.
                    journalRejectedAdmission(submission, nextAttempt, requestId, e);
                    throw e;
                }
                // REQ-04: close the entry this extension just opened, then restore the exact
                // pre-call FAILED snapshot - including the original deadlineAt and extension count
                // - and release only the reserved slot.
                failQuietly(submission, nextAttempt, admissionErrorCode(e, CONTACT_QUEUE_FULL));
                submission.status = ContactStatus.FAILED;
                submission.attempt = previousAttempt;
                submission.maxAttempts = previousMaxAttempts;
                submission.deadlineAt = previousDeadlineAt;
                submission.error = previousError;
                submission.completedAt = previousCompletedAt;
                submission.startedAt = previousStartedAt;
                submission.lastHeartbeatAt = previousHeartbeatAt;
                submission.executionLeaseExpiresAt = previousLeaseExpiresAt;
                submission.nextRetryAt = previousNextRetryAt;
                submission.deadlineExtensions = previousDeadlineExtensions;
                releaseAdmissionLocked(submission, nextAttempt);
                throw e;
            }
            return snapshot(submission);
        }
    }

    /**
     * Read-only, payload-free listing of the deadline-extension log (REQ-05, this task), newest
     * first, clamped to {@code [1, MAX_LIST_LIMIT]} exactly like {@link #list} and
     * {@link #purgeLog}.
     *
     * <p>Pure read: the registry, the quota counters, the lane ring, the journal and the extension
     * log are all untouched, so repeated polling cannot advance a submission or append a record.
     * The rows carry no name, email, message, message length, idempotency key or client key.</p>
     *
     * @param limit an optional limit clamped to {@code [1, MAX_LIST_LIMIT]}; {@code null} falls
     *              back to {@link #DEFAULT_LIST_LIMIT}
     * @return the newest extension records with the effective limit and the fixed capacity
     */
    public ContactDeadlineExtensionLogResponse deadlineExtensionLog(Integer limit) {
        int clamped = clampLimit(limit);
        synchronized (registryLock) {
            List<ContactDeadlineExtensionRecord> extensions = new ArrayList<>();
            for (ContactDeadlineExtensionRecord record : deadlineExtensionLog) {
                if (extensions.size() >= clamped) {
                    break;
                }
                extensions.add(record);
            }
            return new ContactDeadlineExtensionLogResponse(List.copyOf(extensions), clamped,
                    DEADLINE_EXTENSION_LOG_CAPACITY);
        }
    }

    /**
     * Bounded retry of a failed submission (REQ-03 / REQ-07): legal only from {@code FAILED} with
     * room in the attempt budget; re-queues as attempt+1 and stamps the lease fields back to
     * {@code null} until the next admission. Anything else (or a retry with no room left) throws
     * {@link ContactTransitionConflictException} and the row is left untouched.
     *
     * <p>REQ-01: a {@code DEAD_LETTERED} row is not retryable — once the attempt budget is spent
     * the {@code status != FAILED} guard below answers 409, and the only way out of the quarantine
     * is the bounded operator {@link #redrive} path. A rejected admission restores the exact
     * pre-admission snapshot and keeps the row (REQ-05).</p>
     *
     * @param submissionId the submission id
     * @return a snapshot of the re-queued submission: {@code DISPATCHING} ({@code attempt = N +
     *         1}) with the execution lease re-stamped at admission
     */
    public ContactSubmissionResponse retry(String submissionId) {
        synchronized (registryLock) {
            MutableSubmission submission = requireSubmissionLocked(submissionId);
            if (submission.status != ContactStatus.FAILED) {
                throw new ContactTransitionConflictException(submission.submissionId, submission.status,
                        submission.attempt, submission.maxAttempts,
                        "may only be retried while FAILED");
            }
            if (submission.attempt >= submission.maxAttempts) {
                throw new ContactTransitionConflictException(submission.submissionId, submission.status,
                        submission.attempt, submission.maxAttempts,
                        "has exhausted its " + submission.maxAttempts + " attempts");
            }
            // REQ-06: gate 3 - an expired total-life bound is terminal for the manual paths too.
            // It answers the existing bounded 409 before any counter or row mutation, so the
            // snapshot, lease, idempotency mapping and quota count are untouched.
            if (pastDeadline(submission, Instant.now(clock))) {
                throw new ContactTransitionConflictException(submission.submissionId, submission.status,
                        submission.attempt, submission.maxAttempts,
                        "has passed its total-life deadline");
            }
            // REQ-02 (this task): a manual retry is refused while the operator gate is closed.
            // The check runs before the row is snapshotted or any counter is touched, and it sits
            // outside the try below so the refusal is never journaled (INV-G2).
            requireDispatchGateOpenLocked(submission.clientKey);
            // REQ-03 (this task): the delivery-quarantine fence sits directly behind the dispatch
            // gates, in the same registryLock section and before any capacity is reserved, so a
            // refusal mutates nothing and writes no journal entry.
            requireDeliveryQuarantineOpenLocked(submission.clientKey);
            int nextAttempt = submission.attempt + 1;
            // REQ-01 (this task): the retrying caller's request id is captured here, under the
            // lock, before the attempt is handed to the executor.
            String requestId = RequestContext.get();
            String previousError = submission.error;
            Instant previousCompletedAt = submission.completedAt;
            Instant previousStartedAt = submission.startedAt;
            Instant previousHeartbeatAt = submission.lastHeartbeatAt;
            Instant previousLeaseExpiresAt = submission.executionLeaseExpiresAt;
            boolean reserved = false;
            try {
                // REQ-02 / REQ-04: the gate runs inside the try, so a refused admission is
                // journaled and closed exactly once like every other rejected attempt.
                reserveAdmissionLocked(submission.clientKey);
                reserved = true;
                // REQ-02 / REQ-04: the re-admitted attempt is charged to the row's client until
                // its next terminal transition.
                markChargedLocked(submission);
                submission.attempt = nextAttempt;
                submission.status = ContactStatus.QUEUED;
                submission.startedAt = null;
                submission.completedAt = null;
                submission.error = null;
                submission.lastHeartbeatAt = null;
                submission.executionLeaseExpiresAt = null;
                // REQ-05: clear the pending automatic-retry schedule before admission so a due scan
                // cannot double-admit the same generation.
                submission.nextRetryAt = null;
                submission.attemptRequestIds.put(nextAttempt, requestId);
                admitAttemptLocked(submission, nextAttempt);
                enqueueLocked(submission.submissionId, nextAttempt, submission.clientKey);
                // REQ-04 (this task): the admission is complete, so it may claim the client's
                // single HALF_OPEN probe slot; the rollback below releases it again.
                claimProbeLocked(submission.clientKey, submission.submissionId, nextAttempt);
            } catch (RuntimeException e) {
                if (!reserved) {
                    // A gate-refused retry mutates no row and no counter (INV-CQ1); the attempt is
                    // still audited and closed once with the code its gate carries (REQ-04).
                    journalRejectedAdmission(submission, nextAttempt, requestId, e);
                    throw e;
                }
                // REQ-05: roll the re-queue back to the exact pre-admission snapshot — the row,
                // its idempotency mapping, and its journal bookkeeping all survive, only the
                // reserved admission slot and its lane entry are released.
                failQuietly(submission, nextAttempt, admissionErrorCode(e, CONTACT_QUEUE_FULL));
                submission.attempt = nextAttempt - 1;
                submission.status = ContactStatus.FAILED;
                submission.completedAt = previousCompletedAt;
                submission.error = previousError;
                submission.startedAt = previousStartedAt;
                submission.lastHeartbeatAt = previousHeartbeatAt;
                submission.executionLeaseExpiresAt = previousLeaseExpiresAt;
                // REQ-05: restore the automatic-retry schedule the manual retry cleared.
                submission.nextRetryAt = computeNextRetryAt(submission, previousCompletedAt,
                        previousError);
                releaseAdmissionLocked(submission, nextAttempt);
                throw e;
            }
            // The reject is charged on admission and released once the row completes.
            return snapshot(submission);
        }
    }

    /**
     * Bounded, audited operator redrive out of the quarantine (REQ-03 / REQ-04 / REQ-05): legal
     * only from {@code DEAD_LETTERED} and only while the per-submission redrive budget
     * ({@code utiltools.contact.max-redrives}) is not spent. Atomically extends
     * {@code maxAttempts} to the prior {@code attempt + 1}, admits the row as
     * {@code attempt + 1} / {@code DISPATCHING} with a fresh execution lease, opens a new
     * {@code CONTACT_SUBMIT} journal entry, increments the redrive count, and submits the attempt
     * to the dispatch pool — all in one {@code registryLock} critical section, so a fence-reset
     * redrive can never interleave with a late worker from the quarantined generation.
     *
     * <p>Checks run in a fixed order so a 409 never consumes an admission slot: unknown id (404),
     * not {@code DEAD_LETTERED} (409), exhausted redrive budget (409), saturated pool (429). A
     * rejected admission restores the exact pre-admission {@code DEAD_LETTERED} snapshot — status,
     * attempt, {@code maxAttempts}, error, {@code completedAt}, execution stamps,
     * {@code nextRetryAt}, and the redrive count — closes the entry it just opened, and releases
     * only the reserved slot, so the quarantined row, its idempotency mapping, and its audit
     * history all survive (REQ-05).</p>
     *
     * @param submissionId the submission id
     * @return a snapshot of the re-queued submission: {@code DISPATCHING} ({@code attempt = N + 1},
     *         {@code maxAttempts = N + 1})
     */
    public ContactSubmissionResponse redrive(String submissionId) {
        synchronized (registryLock) {
            MutableSubmission submission = requireSubmissionLocked(submissionId);
            if (submission.status != ContactStatus.DEAD_LETTERED) {
                throw new ContactTransitionConflictException(submission.submissionId, submission.status,
                        submission.attempt, submission.maxAttempts,
                        "may only be redriven while DEAD_LETTERED");
            }
            if (submission.redrives >= maxRedrives) {
                throw new ContactTransitionConflictException(submission.submissionId, submission.status,
                        submission.attempt, submission.maxAttempts,
                        "has exhausted its " + maxRedrives + " redrives");
            }
            // REQ-06: gate 6 - a row quarantined before its deadline can no longer be redriven
            // after it; same bounded 409, no mutation.
            if (pastDeadline(submission, Instant.now(clock))) {
                throw new ContactTransitionConflictException(submission.submissionId, submission.status,
                        submission.attempt, submission.maxAttempts,
                        "has passed its total-life deadline");
            }
            // REQ-02 (this task): a redrive is refused while the operator gate is closed, before
            // the attempt budget could be extended or the redrive counter spent. Outside the try
            // below, so the refusal opens and closes no journal entry (INV-G2).
            requireDispatchGateOpenLocked(submission.clientKey);
            // REQ-03 (this task): the delivery-quarantine fence sits directly behind the dispatch
            // gates, in the same registryLock section and before any capacity is reserved, so a
            // refusal mutates nothing and writes no journal entry.
            requireDeliveryQuarantineOpenLocked(submission.clientKey);
            int previousAttempt = submission.attempt;
            int previousMaxAttempts = submission.maxAttempts;
            String previousError = submission.error;
            Instant previousCompletedAt = submission.completedAt;
            Instant previousStartedAt = submission.startedAt;
            Instant previousHeartbeatAt = submission.lastHeartbeatAt;
            Instant previousLeaseExpiresAt = submission.executionLeaseExpiresAt;
            Instant previousNextRetryAt = submission.nextRetryAt;
            int previousRedrives = submission.redrives;
            int nextAttempt = previousAttempt + 1;
            // REQ-01 (this task): the redriving caller's request id is captured here, under the
            // lock, before the attempt is handed to the executor.
            String requestId = RequestContext.get();
            boolean reserved = false;
            try {
                // REQ-02 / REQ-04: the gate runs inside the try, so a refused redrive is journaled
                // and closed exactly once like every other rejected attempt.
                reserveAdmissionLocked(submission.clientKey);
                reserved = true;
                // REQ-02 / REQ-04: the redriven attempt is charged to the row's client until its
                // next terminal transition.
                markChargedLocked(submission);
                // REQ-03: the redrive extends the budget by exactly one attempt, so the
                // quarantined row is admissible again as attempt+1 (and only once).
                submission.maxAttempts = nextAttempt;
                submission.attempt = nextAttempt;
                submission.status = ContactStatus.QUEUED;
                submission.startedAt = null;
                submission.completedAt = null;
                submission.error = null;
                submission.lastHeartbeatAt = null;
                submission.executionLeaseExpiresAt = null;
                submission.nextRetryAt = null;
                submission.attemptRequestIds.put(nextAttempt, requestId);
                admitAttemptLocked(submission, nextAttempt);
                submission.redrives = previousRedrives + 1;
                enqueueLocked(submission.submissionId, nextAttempt, submission.clientKey);
                // REQ-04 (this task): the admission is complete, so it may claim the client's
                // single HALF_OPEN probe slot; the rollback below releases it again.
                claimProbeLocked(submission.clientKey, submission.submissionId, nextAttempt);
            } catch (RuntimeException e) {
                if (!reserved) {
                    // A gate-refused redrive mutates no row and no counter (INV-CQ1); the attempt
                    // is still audited and closed once with the code its gate carries (REQ-04).
                    journalRejectedAdmission(submission, nextAttempt, requestId, e);
                    throw e;
                }
                // REQ-05: close the entry this redrive just opened, then restore the exact
                // pre-admission DEAD_LETTERED snapshot and release only the reserved slot.
                failQuietly(submission, nextAttempt, admissionErrorCode(e, CONTACT_QUEUE_FULL));
                submission.status = ContactStatus.DEAD_LETTERED;
                submission.attempt = previousAttempt;
                submission.maxAttempts = previousMaxAttempts;
                submission.error = previousError;
                submission.completedAt = previousCompletedAt;
                submission.startedAt = previousStartedAt;
                submission.lastHeartbeatAt = previousHeartbeatAt;
                submission.executionLeaseExpiresAt = previousLeaseExpiresAt;
                submission.nextRetryAt = previousNextRetryAt;
                submission.redrives = previousRedrives;
                releaseAdmissionLocked(submission, nextAttempt);
                throw e;
            }
            return snapshot(submission);
        }
    }

    /**
     * Pre-dispatch withdrawal (REQ-01 / REQ-02): terminalizes a {@code QUEUED} or a
     * {@code DISPATCHING} submission whose worker has not yet entered the dispatcher (the
     * {@code dispatchStarted} fence, REQ-03) to {@code CANCELLED} with
     * {@code CONTACT_SUBMISSION_CANCELLED}, clears {@code nextRetryAt}, releases
     * {@code pendingAttempts} exactly once, and closes the attempt's journal entry exactly
     * once — all in a single {@code registryLock} critical section so cancellation and the
     * worker's fence write race to exactly one winner. A repeat cancellation of an already
     * {@code CANCELLED} row is idempotent (no journal or counter write, INV-C-04); an in-flight
     * dispatch ({@code dispatchStarted} set) or a {@code DELIVERED}/{@code FAILED} row answers
     * {@link ContactTransitionConflictException} and leaves the row, its counters, and its
     * journal byte-identical (INV-C-05). An unknown id answers 404 via
     * {@link ContactSubmissionNotFoundException}.
     *
     * @param submissionId the submission id
     * @return the terminal {@code CANCELLED} snapshot (or the existing {@code CANCELLED}
     *         snapshot on repeat cancellation)
     */
    public ContactSubmissionResponse cancel(String submissionId) {
        synchronized (registryLock) {
            MutableSubmission submission = requireSubmissionLocked(submissionId);
            switch (submission.status) {
                case CANCELLED:
                    return snapshot(submission); // idempotent repeat cancel: zero writes
                // REQ-01 (this task): a PAUSED row has no in-flight dispatch, so it is drained
                // like a QUEUED one (the dispatchStarted fence never applies to it).
                case QUEUED, DISPATCHING, PAUSED:
                    if (submission.status == ContactStatus.DISPATCHING && submission.dispatchStarted) {
                        // The in-flight dispatch won the fence race; its completion still
                        // terminalizes DELIVERED / FAILED normally (INV-C-05).
                        throw new ContactTransitionConflictException(submission.submissionId,
                                submission.status, submission.attempt, submission.maxAttempts,
                                "dispatch in flight: cancellation refused");
                    }
                    terminalizeLocked(submission, ContactStatus.CANCELLED,
                            CONTACT_SUBMISSION_CANCELLED, Instant.now(clock));
                    return snapshot(submission);
                case DELIVERED, FAILED, DEAD_LETTERED:
                    throw new ContactTransitionConflictException(submission.submissionId,
                            submission.status, submission.attempt, submission.maxAttempts,
                            "terminal state: cancellation refused");
            }
            throw new IllegalStateException("unreachable: all contact statuses handled");
        }
    }

    /**
     * Operator-fenced pause (REQ-01 / REQ-02): holds one pre-dispatch submission out of the
     * dispatch pool without spending an attempt, so the same generation can be resumed later.
     *
     * <p>The gates run in the fixed order of the design table, under {@link #registryLock} and
     * before the first mutation, so every refusal leaves the snapshot, {@code pausedAt},
     * {@code pauseReason}, the counters, the lane ring, {@code dispatchEpoch} and the journal
     * untouched (INV-PA-6): an unknown id is {@link ContactSubmissionNotFoundException} (404); a
     * repeat pause of a {@code PAUSED} row at the body's attempt is idempotent and answers the
     * stored snapshot with zero writes; a row that is neither {@code QUEUED} nor a pre-dispatch
     * {@code DISPATCHING} (an in-flight dispatch owns the {@code dispatchStarted} fence) is a
     * {@link ContactTransitionConflictException} (409), as is a stale generation
     * ({@code submission.attempt != attempt}).</p>
     *
     * <p>Pause frees the row's {@code pendingAttempts} slot through the single guarded release, so
     * it is decremented exactly once, and withdraws its waiting lane entry — but it keeps the
     * per-client quota charge and the open {@code CONTACT_SUBMIT} journal entry, because the
     * attempt did not end. No journal entry is opened or closed here and no new
     * {@code OperationType} is declared; the epoch bump fences every hand-off queued before the
     * pause out of the dispatcher (REQ-04).</p>
     *
     * @param submissionId the submission id
     * @param attempt      the pre-dispatch generation the operator believes it is pausing
     * @param reason       the validated operator reason (1..200 printable characters)
     * @return a {@code PAUSED} snapshot carrying {@code pausedAt} and {@code pauseReason}
     */
    public ContactSubmissionResponse pause(String submissionId, int attempt, String reason) {
        synchronized (registryLock) {
            MutableSubmission submission = requireSubmissionLocked(submissionId); // gate 2 -> 404
            // Gate 3: an idempotent repeat pause writes nothing — no epoch bump, no second
            // pending-slot release, no second lane withdrawal (REQ-02).
            if (submission.status == ContactStatus.PAUSED && submission.attempt == attempt) {
                return snapshot(submission);
            }
            // Gate 5: a dispatch that already entered the dispatcher owns its own completion path
            // and is never paused out from under itself.
            if (submission.status == ContactStatus.DISPATCHING && submission.dispatchStarted) {
                throw new ContactTransitionConflictException(submission.submissionId,
                        submission.status, submission.attempt, submission.maxAttempts,
                        "dispatch in flight: pause refused");
            }
            // Gate 4: only a pre-dispatch row is pausable; terminal rows and a quarantined row keep
            // their status.
            if (submission.status != ContactStatus.QUEUED
                    && submission.status != ContactStatus.DISPATCHING) {
                throw new ContactTransitionConflictException(submission.submissionId,
                        submission.status, submission.attempt, submission.maxAttempts,
                        "may only be paused while QUEUED or pre-dispatch DISPATCHING");
            }
            // Gate 6: the generation fence — a stale operator view cannot pause a newer attempt.
            if (submission.attempt != attempt) {
                throw new ContactTransitionConflictException(submission.submissionId,
                        submission.status, submission.attempt, submission.maxAttempts,
                        "stale attempt generation");
            }
            if (!submission.status.allows(submission.status, ContactStatus.PAUSED)) {
                throw new IllegalStateException(
                        "Illegal contact transition " + submission.status + " -> PAUSED");
            }
            Instant now = Instant.now(clock);
            // REQ-04 (this task): a pause ends the hand-off without a delivery outcome, so a probe
            // this attempt owns is released exactly once - before the epoch bump below invalidates
            // its token - so the pause can never wedge the client's quarantine.
            releaseProbeLocked(submission, submission.attempt, submission.dispatchEpoch);
            submission.status = ContactStatus.PAUSED;
            // REQ-04: the epoch bump fences every hand-off queued before this pause.
            submission.dispatchEpoch++;
            submission.pausedAt = now;
            submission.pauseReason = reason;
            // The paused attempt owns no worker, heartbeat or execution lease; startedAt and
            // completedAt stay as they were because the attempt itself did not end.
            submission.lastHeartbeatAt = null;
            submission.executionLeaseExpiresAt = null;
            submission.dispatchWorker = null;
            submission.dispatchStarted = false;
            // REQ-01: the paused row holds no lane entry and no pending slot; the quota charge and
            // the open CONTACT_SUBMIT entry are retained.
            withdrawLaneEntryLocked(submission.submissionId, submission.attempt);
            releasePendingLocked(submission);
            return snapshot(submission);
        }
    }

    /**
     * Operator-fenced resume (REQ-03): releases a {@code PAUSED} row back into the dispatch pool at
     * the <em>same</em> attempt, with a fresh execution lease and a fresh dispatch epoch, so no
     * attempt is spent and no pre-pause hand-off can deliver.
     *
     * <p>The gates run in the fixed order of the design table, under {@link #registryLock}: an
     * unknown id is {@link ContactSubmissionNotFoundException} (404); a row that is not
     * {@code PAUSED}, or a stale generation, is a {@link ContactTransitionConflictException} (409)
     * that leaves the row byte-identical; a row whose {@code deadlineAt} is at or before now is
     * <em>failed</em> with {@code CONTACT_DEADLINE_EXCEEDED} — expiry wins over resume, closing the
     * generation's {@code CONTACT_SUBMIT} entry exactly once and releasing the quota charge exactly
     * once — and the route still answers 409 {@code CONTACT_TRANSITION_CONFLICT}. A closed
     * process-wide or per-client dispatch gate refuses with 409 {@code CONTACT_DISPATCH_SUSPENDED}
     * and a full pending pool with 429 {@code CONTACT_QUEUE_FULL}, both before any write, so the
     * {@code PAUSED} snapshot is restored byte-identically: the same {@code pausedAt},
     * {@code pauseReason}, {@code attempt} and {@code deadlineAt}, no epoch bump, no lane entry and
     * no counter change.</p>
     *
     * <p>Resume never charges the quota a second time (the charge was retained across the pause) and
     * re-takes exactly one {@code pendingAttempts} slot, because that slot is the capacity pause
     * released.</p>
     *
     * @param submissionId the submission id
     * @param attempt      the paused generation the operator believes it is resuming
     * @return a {@code DISPATCHING} snapshot at the same attempt with a fresh lease
     */
    public ContactSubmissionResponse resume(String submissionId, int attempt) {
        synchronized (registryLock) {
            MutableSubmission submission = requireSubmissionLocked(submissionId); // gate 2 -> 404
            if (submission.status != ContactStatus.PAUSED) { // gate 3 -> 409
                throw new ContactTransitionConflictException(submission.submissionId,
                        submission.status, submission.attempt, submission.maxAttempts,
                        "may only be resumed while PAUSED");
            }
            if (submission.attempt != attempt) { // gate 3 -> 409 (generation fence)
                throw new ContactTransitionConflictException(submission.submissionId,
                        submission.status, submission.attempt, submission.maxAttempts,
                        "stale attempt generation");
            }
            Instant now = Instant.now(clock);
            // Gate 4 (REQ-03): expiry wins over resume. The paused row fails with the bounded
            // deadline code through the single terminalization funnel — journal closed once, quota
            // released once — and the route answers 409 CONTACT_TRANSITION_CONFLICT.
            if (pastDeadline(submission, now)) {
                terminalizeLocked(submission, ContactStatus.FAILED, CONTACT_DEADLINE_EXCEEDED, now);
                throw new ContactTransitionConflictException(submission.submissionId,
                        submission.status, submission.attempt, submission.maxAttempts,
                        "has passed its total-life deadline: " + CONTACT_DEADLINE_EXCEEDED);
            }
            // Gate 5 (REQ-04, this task): the pause window elapsed while the row sat PAUSED, so
            // expiry wins over resume exactly like the deadline gate above - the row fails with
            // CONTACT_PAUSE_EXPIRED through the single terminalization funnel (journal closed
            // once, quota released once, nextRetryAt suppressed) and the route answers 409
            // CONTACT_TRANSITION_CONFLICT carrying the FAILED snapshot. Sitting before the
            // dispatch-gate and delivery-quarantine gates is the point: a closed gate must not
            // pin an already-expired pause.
            if (pauseAgePassed(submission, now)) {
                terminalizeLocked(submission, ContactStatus.FAILED, CONTACT_PAUSE_EXPIRED, now);
                throw new ContactTransitionConflictException(submission.submissionId,
                        submission.status, submission.attempt, submission.maxAttempts,
                        "has passed its pause window: " + CONTACT_PAUSE_EXPIRED);
            }
            // Gate 6: a closed operator gate refuses before any write at all (INV-CQ1).
            requireDispatchGateOpenLocked(submission.clientKey);
            // REQ-03 (this task): the delivery-quarantine fence sits directly behind the dispatch
            // gates, in the same registryLock section and before any capacity is reserved, so a
            // refusal mutates nothing and writes no journal entry.
            requireDeliveryQuarantineOpenLocked(submission.clientKey);
            // Gate 8: the pending slot is re-taken only after the capacity check passes, so a
            // refused resume leaves pendingHeld, the epoch and the lane ring untouched.
            reservePendingSlotLocked(submission.clientKey);
            submission.pendingHeld = true;
            submission.status = ContactStatus.DISPATCHING;
            // REQ-04: a fresh epoch fences the pre-pause hand-off of this same generation.
            submission.dispatchEpoch++;
            submission.lastHeartbeatAt = now;
            submission.executionLeaseExpiresAt = now.plusSeconds(executionLeaseSeconds);
            submission.dispatchWorker = null;
            submission.dispatchStarted = false;
            submission.pausedAt = null;
            submission.pauseReason = null;
            // REQ-03: the same generation is re-queued under the new epoch, so the fair
            // dispatcher serves it like any admitted attempt.
            enqueueLocked(submission.submissionId, submission.attempt, submission.clientKey);
            // REQ-04 (this task): a resumed row is an admission of the same generation under a
            // fresh epoch, so it competes for the client's single HALF_OPEN probe slot too.
            claimProbeLocked(submission.clientKey, submission.submissionId, submission.attempt);
            return snapshot(submission);
        }
    }

    /**
     * Renews the execution lease of the attempt that is currently {@code DISPATCHING} (REQ-02 /
     * REQ-05): the caller proves it is still working, and the reaper's deadline moves forward
     * instead of terminalizing a legitimately long delivery as dead.
     *
     * <p>Entirely inside one {@code registryLock} critical section, so the gate reads exactly the
     * values the terminal transitions wrote (T-2). Four ordered gates, all before any write
     * (H-INV-1): an unknown id is {@link ContactSubmissionNotFoundException} (404); a row that is
     * not {@code DISPATCHING}, a stale attempt generation, and an absent or already-lapsed lease
     * are {@link ContactTransitionConflictException} (409) with a bounded reason. Gate 4 is
     * strictly {@code isAfter}, mirroring the reaper's {@code !isAfter}, so a renewal at the exact
     * expiry instant is refused while the same instant is reaped (H-INV-2).</p>
     *
     * <p>On success only {@code lastHeartbeatAt} and {@code executionLeaseExpiresAt} move - the
     * same configured lease the admission path stamps - and exactly one bounded
     * {@code CONTACT_HEARTBEAT} journal entry is written (REQ-04). The attempt's own
     * {@code CONTACT_SUBMIT} entry, its counters and its completion fields are untouched
     * (H-INV-3 / H-INV-4).</p>
     *
     * @param submissionId the submission id
     * @param expectedAttempt the attempt generation the caller believes it is renewing
     * @return the renewed {@code DISPATCHING} snapshot
     */
    public ContactSubmissionResponse heartbeat(String submissionId, int expectedAttempt) {
        synchronized (registryLock) {
            MutableSubmission submission = requireSubmissionLocked(submissionId); // gate 1 -> 404
            if (submission.status != ContactStatus.DISPATCHING) { // gate 2 -> 409
                throw new ContactTransitionConflictException(submission.submissionId,
                        submission.status, submission.attempt, submission.maxAttempts,
                        "may only be heartbeated while DISPATCHING");
            }
            if (submission.attempt != expectedAttempt) { // gate 3 -> 409 (REQ-06 fencing)
                throw new ContactTransitionConflictException(submission.submissionId,
                        submission.status, submission.attempt, submission.maxAttempts,
                        "stale attempt generation");
            }
            Instant now = Instant.now(clock);
            if (submission.executionLeaseExpiresAt == null // gate 4 -> 409
                    || !submission.executionLeaseExpiresAt.isAfter(now)) {
                throw new ContactTransitionConflictException(submission.submissionId,
                        submission.status, submission.attempt, submission.maxAttempts,
                        "execution lease expired");
            }
            // REQ-06: gate 5 - after the total-life bound no renewal is possible, so the check
            // runs before the lease/heartbeat writes and nothing is extended.
            if (pastDeadline(submission, now)) {
                throw new ContactTransitionConflictException(submission.submissionId,
                        submission.status, submission.attempt, submission.maxAttempts,
                        "has passed its total-life deadline");
            }
            submission.lastHeartbeatAt = now;
            submission.executionLeaseExpiresAt = now.plusSeconds(executionLeaseSeconds);
            ContactSubmissionResponse renewed = snapshot(submission); // still DISPATCHING
            journalHeartbeatQuietly(submission.submissionId, submission.attempt,
                    submission.executionLeaseExpiresAt);
            return renewed;
        }
    }

    /**
     * REQ-06 at-or-after deadline predicate, evaluated under {@code registryLock} like the other
     * expiry checks ({@code !expiry.isAfter(now)}). Reads the frozen bound only.
     */
    private boolean pastDeadline(MutableSubmission submission, Instant now) {
        return submission.deadlineAt != null && !submission.deadlineAt.isAfter(now);
    }

    /**
     * REQ-02 (this task): whether an abandoned pause has outlived the configured
     * {@code utiltools.contact.max-pause-seconds} bound. The bound {@code <= 0} short-circuits to
     * {@code false}, so a disabled bound is a provable no-op; the status guard keeps a
     * {@code QUEUED}, {@code DISPATCHING} or terminal row from being expired by pause age; and the
     * boundary is <em>inclusive</em> — {@code pausedAt + max-pause-seconds == now} already
     * expires, one nanosecond earlier does not. The frozen deadline, the lease and the heartbeat
     * are deliberately never read here: deadline precedence is decided by sweep order alone.
     */
    private boolean pauseAgePassed(MutableSubmission submission, Instant now) {
        return maxPauseSeconds > 0
                && submission.status == ContactStatus.PAUSED
                && submission.pausedAt != null
                && Duration.between(submission.pausedAt, now)
                        .compareTo(Duration.ofSeconds(maxPauseSeconds)) >= 0;
    }

    /**
     * REQ-02 / REQ-05 (this task): fails every genuinely {@code PAUSED} submission whose pause
     * window has elapsed. Runs <em>after</em> {@link #reapExpiredDeadlines()} and <em>before</em>
     * {@link #reapStaleDispatching()} inside the same guarded pass, so a row past both its
     * deadline and its pause window is failed as {@code CONTACT_DEADLINE_EXCEEDED} and is never
     * seen here (deadline precedence).
     *
     * <p>The transition goes through {@link #terminalizeLocked(MutableSubmission, ContactStatus,
     * String, Instant)}, which clears {@code pausedAt} and {@code pauseReason}, drops the
     * {@code nextRetryAt} schedule (the {@code CONTACT_PAUSE_EXPIRED} exclusion in
     * {@link #computeNextRetryAt}), withdraws any lane entry, closes the generation's
     * {@code CONTACT_SUBMIT} entry exactly once and releases the per-client quota charge exactly
     * once. A {@code PAUSED} row owns no worker handle, no lease, no heartbeat and no pending
     * slot, so there is nothing to interrupt and no capacity to return. A disabled bound, a
     * not-yet-due row, a non-{@code PAUSED} row and a {@code PAUSED} row with a null
     * {@code pausedAt} are all skipped before any write, and the sweep then returns {@code 0}.</p>
     *
     * @return the number of rows transitioned to {@code FAILED} by this sweep
     */
    int reapExpiredPauses() {
        int reaped;
        synchronized (registryLock) {
            Instant now = Instant.now(clock);
            reaped = 0;
            for (MutableSubmission submission : submissions.values()) {
                if (!pauseAgePassed(submission, now)) {
                    continue;
                }
                terminalizeLocked(submission, ContactStatus.FAILED, CONTACT_PAUSE_EXPIRED, now);
                reaped++;
            }
        }
        return reaped;
    }

    /**
     * REQ-05: fails every non-terminal submission whose frozen total-life bound has elapsed. Runs
     * <em>before</em> {@link #reapStaleDispatching()} inside the same guarded pass, so a row whose
     * lease and deadline have both lapsed is failed as {@code CONTACT_DEADLINE_EXCEEDED} rather
     * than as a lease expiry.
     *
     * <p>{@code DISPATCHING} moves to {@code FAILED} through {@link
     * #terminalizeLocked(MutableSubmission, ContactStatus, String, Instant)}, which already clears
     * heartbeats and the lease, drops {@code nextRetryAt}, withdraws the lane entry, closes the
     * generation's {@code CONTACT_SUBMIT} journal entry exactly once and releases the charge
     * exactly once. A {@code FAILED} row is only quiesced ({@code nextRetryAt = null}):
     * {@code FAILED -> FAILED} is not a legal edge, and its bounded error and {@code completedAt}
     * stay truthful (INV-D3). Everything else is terminal and untouched.</p>
     *
     * @return the number of rows transitioned to {@code FAILED} by this sweep
     */
    int reapExpiredDeadlines() {
        int reaped;
        synchronized (registryLock) {
            Instant now = Instant.now(clock);
            reaped = 0;
            for (MutableSubmission submission : submissions.values()) {
                if (!pastDeadline(submission, now)) {
                    continue;
                }
                if (submission.status == ContactStatus.DISPATCHING) {
                    // Capture the worker handle before terminalizing: terminalizeLocked nulls it.
                    DispatchWorker captured = submission.dispatchWorker;
                    terminalizeLocked(submission, ContactStatus.FAILED,
                            CONTACT_DEADLINE_EXCEEDED, now);
                    if (captured != null && captured.generation() == submission.attempt
                            && captured.thread() != Thread.currentThread()) {
                        captured.thread().interrupt();
                    }
                    reaped++;
                } else if (submission.status == ContactStatus.PAUSED) {
                    // REQ-01 (this task): a paused row expires like any other row. No worker
                    // handle exists, so there is nothing to interrupt, and the funnel closes the
                    // generation's CONTACT_SUBMIT entry and releases the quota charge exactly once
                    // (the pending slot already went back at pause).
                    terminalizeLocked(submission, ContactStatus.FAILED,
                            CONTACT_DEADLINE_EXCEEDED, now);
                    reaped++;
                } else if (submission.status == ContactStatus.FAILED) {
                    submission.nextRetryAt = null;
                }
            }
        }
        return reaped;
    }

    /**
     * Terminalizes attempts whose execution lease has lapsed (REQ-06): a stale {@code DISPATCHING}
     * attempt moves to {@code FAILED} with {@code CONTACT_DELIVERY_LEASE_EXPIRED}, its journal
     * entry is closed exactly once, and its pending counter is released so the admission gate
     * frees up. A late completion from the superseded attempt is fenced out (INV-C1).
     *
     * <p>Reclamation (REQ-02): the reaped attempt's dispatch worker is interrupted exactly once,
     * while the registry lock is still held, so a thread parked inside {@code dispatch} releases
     * its bounded delivery lane. Reclamation is best-effort — an interrupt-responsive dispatcher
     * is released, an interrupt-hostile one keeps its lane until its call returns, and the reaper
     * never joins, sleeps or otherwise blocks on it (INV-C11).</p>
     *
     * @return the number of attempts reaped
     */
    int reapStaleDispatching() {
        int reaped;
        synchronized (registryLock) {
            Instant now = Instant.now(clock);
            reaped = 0;
            for (MutableSubmission submission : submissions.values()) {
                if (submission.status == ContactStatus.DISPATCHING
                        && submission.executionLeaseExpiresAt != null
                        && !submission.executionLeaseExpiresAt.isAfter(now)) {
                    // Capture the worker handle before terminalizing: terminalizeLocked nulls it.
                    DispatchWorker captured = submission.dispatchWorker;
                    terminalizeLocked(submission, ContactStatus.FAILED,
                            CONTACT_DELIVERY_LEASE_EXPIRED, now);
                    // Reclamation (REQ-02): release the lane the terminal row can no longer own.
                    // At most one interrupt per reaped generation (INV-C8), issued inside this
                    // critical section so the released worker's handle clear and finishAttempt
                    // can never interleave with the sweep (INV-C9), and never waiting on it
                    // (INV-C11).
                    if (captured != null && captured.generation() == submission.attempt
                            && captured.thread() != Thread.currentThread()) {
                        captured.thread().interrupt();
                    }
                    reaped++;
                }
            }
        }
        return reaped;
    }

    /**
     * Spring {@code @Scheduled} reaper cadence: the package-private {@link
     * #reapStaleDispatching()} is a no-op outside Spring, so the scheduled hook is the only
     * thing that keeps a stalled dispatcher from holding its dispatch slot forever (REQ-06).
     */
    @Scheduled(fixedDelayString = "${utiltools.contact.reaper-interval-ms:5000}")
    public void reapScheduled() {
        guard.run(MaintenancePass.CONTACT_REAP_SCHEDULED, this::reapPass);
    }

    /**
     * REQ-05: one guarded pass, deadline sweep first — deadline expiry wins over lease expiry and
     * over pause-window expiry (REQ-02 / REQ-03, this task): the pause sweep runs second, before
     * the stale-dispatch sweep, so a row past both its deadline and its pause window is failed as
     * {@code CONTACT_DEADLINE_EXCEEDED}.
     */
    int reapPass() {
        return reapExpiredDeadlines() + reapExpiredPauses() + reapStaleDispatching();
    }

    /**
     * Evicts terminal rows older than {@code retentionSeconds} and, when the live registry is
     * over the cap, drops the oldest terminal rows until it fits (INV-C6); a dropped row's
     * idempotency mapping is dropped with it so the key becomes usable again (INV-C5).
     *
     * @param now the sweep's clock; injected so the retention path is deterministic in tests
     * @return the number of rows evicted
     */
    int evictExpiredSubmissions(Instant now) {
        int evicted;
        synchronized (registryLock) {
            evicted = evictExpiredLocked(now);
        }
        return evicted;
    }

    private void evictExpiredSubmissionsSafe() {
        try {
            evictExpiredSubmissions(Instant.now(clock));
        } catch (RuntimeException e) {
            log.debug("contact submission cleanup sweep failed", e);
        }
    }

    private int evictExpiredLocked(Instant now) {
        // Completed rows only (DELIVERED / FAILED / CANCELLED / DEAD_LETTERED), oldest admission
        // first: a row is evictable once its retention window has lapsed or the registry sits
        // over the cap (INV-C6). Live QUEUED/DISPATCHING rows are never dropped; a dead-lettered
        // row is a completed row and so is evictable.
        Instant retentionCutoff = now.minusSeconds(Math.max(0, retentionSeconds));
        int evicted = 0;
        java.util.Iterator<MutableSubmission> it = submissions.values().iterator();
        while (it.hasNext()) {
            MutableSubmission submission = it.next();
            if (submission.completedAt == null) {
                continue;
            }
            boolean retentionLapsed = retentionSeconds > 0
                    && !submission.completedAt.isAfter(retentionCutoff);
            boolean overCap = submissions.size() > maxRetainedSubmissions;
            if (!retentionLapsed && !overCap) {
                continue;
            }
            it.remove();
            dropRowLocked(submission);
            evicted++;
        }
        return evicted;
    }

    /**
     * Shutdown drain (jobs' {@code shutdown()} pattern): stop accepting, await in-flight
     * dispatches, force-cancel anything still QUEUED, force-fail whatever a killed worker left
     * DISPATCHING, and close the journal entries exactly once. Idempotent: a second call is a
     * no-op.
     */
    @PreDestroy
    public void shutdown() {
        shutdownRefused = true;
        executor.shutdown();
        try {
            if (!executor.awaitTermination(DRAIN_AWAIT_SECONDS, TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException e) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
        cleanup.shutdown();
        synchronized (registryLock) {
            // REQ-03: stop the dispatcher first — it exits at its next barrier — so no attempt is
            // handed to the draining pool behind the drain's back.
            shutdownRequested = true;
            lanes.clear();
            laneOrder.clear();
            servedThisRound.clear();
            // INV-RR1: the drained registry retains no client key for the automatic-retry rotation.
            retryRotationCursor = null;
            registryLock.notifyAll();
            for (MutableSubmission submission : submissions.values()) {
                switch (submission.status) {
                    case QUEUED -> terminalizeLocked(submission, ContactStatus.CANCELLED,
                            CONTACT_SUBMISSION_CANCELLED, Instant.now(clock));
                    // §5 guard: an in-flight dispatch (fence passed) still failed to deliver,
                    // so it terminalizes FAILED; a DISPATCHING row whose worker never entered
                    // the dispatcher is drained like a queued one (CANCELLED).
                    case DISPATCHING -> terminalizeLocked(submission,
                            submission.dispatchStarted ? ContactStatus.FAILED
                                    : ContactStatus.CANCELLED,
                            CONTACT_SUBMISSION_CANCELLED, Instant.now(clock));
                    // REQ-01 (this task): a paused row never dispatched, so it is drained exactly
                    // like a queued one.
                    case PAUSED -> terminalizeLocked(submission, ContactStatus.CANCELLED,
                            CONTACT_SUBMISSION_CANCELLED, Instant.now(clock));
                    default -> { } // terminal: nothing to drain
                }
                // REQ-05: no automatic retry may ever run after shutdown, so no pending
                // schedule survives the drain.
                submission.nextRetryAt = null;
            }
        }
    }

    // ── Automatic retry (REQ-03) ────────────────────────────────────────────────

    /**
     * Fixed-delay poller; a due scan runs every {@code utiltools.contact.retry-scan-interval-ms}
     * and stops after shutdown.
     */
    @Scheduled(fixedDelayString = "${utiltools.contact.retry-scan-interval-ms:1000}")
    void retryScheduled() {
        guard.run(MaintenancePass.CONTACT_RETRY_SCHEDULED, this::retryDuePass);
    }

    private void retryDuePass() {
        // REQ-05: once the drain has started the scanner admits nothing further.
        if (shutdownRefused) {
            return;
        }
        retryDueSubmissions(Instant.now(clock));
    }

    /**
     * One automatic scan: dispatch every retryable FAILED submission whose schedule is due.
     *
     * <p>The candidate list is built under {@code registryLock} — at most one automatic retry is
     * admitted per FAILED generation (INV-R1) — and each admitted row is dispatched outside the
     * lock so a slow worker can never hold the registry. A candidate that turns out non-eligible
     * (a competing manual retry already moved it) is simply skipped (INV-R4).
     *
     * <p>Admission is client-fair (REQ-01 / REQ-02 / REQ-03 / REQ-05): the due snapshot is grouped
     * by normalized client key in registry insertion order and the candidates are admitted in
     * per-client round-robin rounds, so no client receives a second automatic-retry admission
     * before every other client with a due eligible retry has had one turn while capacity remains.
     * The rotation cursor persists across scans (one key, guarded by {@code registryLock}, INV-RR1),
     * so a scanner with capacity for a single admission alternates clients instead of always
     * serving the oldest insertion, and a client that vanished or is no longer due is a non-event.
     * A client refused by its per-client dispatch gate or by its quota is skipped for the rest of
     * that scan — only its actually attempted row is deferred on the existing backoff, so it burns
     * no attempt and opens no journal entry — while the other clients keep their turns; a global
     * {@code CONTACT_QUEUE_FULL} or process-wide gate refusal ends the scan so every other client's
     * row stays due and untouched (INV-RR3), and the refused client never pins the head of the
     * rotation (INV-RR4).
     *
     * @param now the scan's clock
     * @return how many automatic retries were admitted
     */
    int retryDueSubmissions(Instant now) {
        LinkedHashMap<String, List<MutableSubmission>> byClient;
        List<String> clientOrder;
        int depth;
        int admitted = 0;
        synchronized (registryLock) {
            byClient = dueRetriesByClientLocked(now);
            if (byClient.isEmpty()) {
                // INV-RR1: nothing due, so no client key is retained between scans.
                retryRotationCursor = null;
            }
            // REQ-02: the client order starts immediately after the client last attempted, so the
            // rotation is a property of successive scans and not of one snapshot.
            clientOrder = rotatedClientOrder(new ArrayList<>(byClient.keySet()),
                    retryRotationCursor);
            depth = byClient.values().stream().mapToInt(List::size).max().orElse(0);
        }
        String lastAttemptedClient = null;
        String lastAdmittedClient = null;
        Set<String> blockedThisScan = new HashSet<>();
        try {
            // INV-RR2: the outer loop is the round index — a client's r-th candidate is its r-th
            // due row in insertion order, so no client is admitted twice before every other
            // eligible client has had one turn.
            scan:
            for (int round = 0; round < depth; round++) {
                for (String clientKey : clientOrder) {
                    // REQ-03: a client refused earlier in this scan consumes no further turn.
                    if (blockedThisScan.contains(clientKey)) {
                        continue;
                    }
                    List<MutableSubmission> rows = byClient.get(clientKey);
                    if (round >= rows.size()) {
                        continue;
                    }
                    MutableSubmission candidate = rows.get(round);
                    try {
                        if (admitAutomaticRetry(candidate, now)) {
                            admitted++;
                            lastAdmittedClient = clientKey;
                            lastAttemptedClient = clientKey;
                        }
                        // returns false only when a competing manual retry already moved the row
                        // (INV-R4): a skip, not an attempt, so the cursor does not move.
                    } catch (ContactQueueFullException e) {
                        // REQ-04: the registry has no capacity left at all. Only this attempted
                        // row is deferred (INV-RR3) and the scan ends so every other client's due
                        // row keeps its status, attempt and schedule untouched.
                        deferLocked(candidate, now);
                        lastAttemptedClient = clientKey;
                        break scan;
                    } catch (ContactQuotaExceededException e) {
                        // REQ-03: client-scoped refusal. The attempted row is deferred without
                        // burning an attempt or opening a journal entry, and the client is skipped
                        // for the rest of this scan so the other clients keep their turns.
                        deferLocked(candidate, now);
                        lastAttemptedClient = clientKey;
                        blockedThisScan.add(clientKey);
                    } catch (ContactPendingLimitExceededException e) {
                        // REQ-05 (this task): the per-client pending budget is a client-scoped
                        // refusal like the quota gate — defer only the attempted row, skip the
                        // client's remaining candidates in this scan, and rotate away from it.
                        deferLocked(candidate, now);
                        lastAttemptedClient = clientKey;
                        blockedThisScan.add(clientKey);
                    } catch (ContactDispatchSuspendedException e) {
                        deferLocked(candidate, now);
                        lastAttemptedClient = clientKey;
                        if (globalDispatchSuspendedLocked()) {
                            // The process-wide gate is closed: nobody can be admitted.
                            break scan;
                        }
                        // Per-client gate: only this client loses its remaining turns.
                        blockedThisScan.add(clientKey);
                    } catch (ContactDeliveryQuarantinedException e) {
                        // REQ-03 (this task): the delivery quarantine is a client-scoped refusal
                        // like the quota, pending-budget and per-client dispatch gates, so the
                        // scan defers exactly as it does under the dispatch gate: only the
                        // attempted row's schedule moves, no attempt is burned, no journal entry
                        // is opened, and the other clients keep their turns in this scan.
                        deferLocked(candidate, now);
                        lastAttemptedClient = clientKey;
                        blockedThisScan.add(clientKey);
                    }
                }
            }
        } finally {
            // INV-RR4: the cursor moves past the client the scan actually served, and it is
            // committed once, under registryLock. A scan that admitted someone rotates past its
            // last admitted client, so a capacity-1 scanner alternates clients even when the next
            // candidate in the same scan was refused (REQ-02 / REQ-03); a scan that admitted
            // nobody but still attempted a candidate (queue-full, quota or gate refusal) rotates
            // past that refused client, so a refused client cannot pin the head of the rotation.
            String nextCursor = lastAdmittedClient != null ? lastAdmittedClient : lastAttemptedClient;
            if (nextCursor != null) {
                synchronized (registryLock) {
                    retryRotationCursor = nextCursor;
                }
            }
        }
        return admitted;
    }

    /**
     * REQ-01: the due-snapshot of one scan, grouped by normalized client key. Called only under
     * {@code registryLock}. The registry is walked once in insertion order, so the client keys and
     * each client's due rows both keep registry insertion order, and the deadline quiescence and
     * due predicate are unchanged (REQ-06 / INV-D4).
     */
    private LinkedHashMap<String, List<MutableSubmission>> dueRetriesByClientLocked(Instant now) {
        LinkedHashMap<String, List<MutableSubmission>> byClient = new LinkedHashMap<>();
        for (MutableSubmission submission : submissions.values()) {
            // REQ-06: a row past its total-life bound is never a candidate; its stale
            // schedule is cleared in this same pass so it is not re-examined (INV-D4).
            if (pastDeadline(submission, now)) {
                submission.nextRetryAt = null;
                continue;
            }
            if (submission.status == ContactStatus.FAILED
                    && submission.nextRetryAt != null
                    && !submission.nextRetryAt.isAfter(now)) {
                byClient.computeIfAbsent(normalizeClientKey(submission.clientKey),
                        key -> new ArrayList<>()).add(submission);
            }
        }
        return byClient;
    }

    /**
     * REQ-02: the client order of one scan — the snapshot order rotated to start immediately after
     * {@code cursor}. A {@code null} cursor, a single-client snapshot or a cursor key that is no
     * longer in the snapshot (the client disappeared or became ineligible) leaves the snapshot
     * order untouched, so the rotation tolerates churn without retaining any per-client state.
     */
    private static List<String> rotatedClientOrder(List<String> keys, String cursor) {
        if (cursor == null || keys.size() < 2) {
            return keys;
        }
        int at = keys.indexOf(cursor);
        if (at < 0) {
            return keys;
        }
        List<String> rotated = new ArrayList<>(keys.size());
        rotated.addAll(keys.subList(at + 1, keys.size()));
        rotated.addAll(keys.subList(0, at + 1));
        return rotated;
    }

    /**
     * REQ-04: defers one actually attempted candidate to its next backoff slot. The row stays
     * {@code FAILED} with its attempt, error and lease fields untouched and the refused admission
     * opens and closes no {@code CONTACT_SUBMIT} entry; the predicate and the backoff formula are
     * the ones the scanner has always used.
     */
    private void deferLocked(MutableSubmission submission, Instant now) {
        synchronized (registryLock) {
            if (submission.status == ContactStatus.FAILED && submission.nextRetryAt != null) {
                submission.nextRetryAt = computeNextRetryAt(submission, now, submission.error);
            }
        }
    }

    /**
     * REQ-03: whether the refusal that just surfaced is the process-wide dispatch gate rather than a
     * per-client gate. {@code requireDispatchGateOpenLocked} consults the process-wide suspension
     * first (INV-PC5), so a refusal raised while it is set is process-wide and no client can be
     * admitted in this scan.
     */
    private boolean globalDispatchSuspendedLocked() {
        synchronized (registryLock) {
            return dispatchSuspension != null;
        }
    }

    /**
     * Admits one automatic retry for a due candidate. Revalidates under {@code registryLock}
     * (the candidate may have been moved by a manual retry since the scan picked it up) and
     * restores the row exactly as a failed manual retry does when the executor rejects it
     * (REQ-04): status stays FAILED, the previous attempt/error/nextRetryAt are restored, the
     * reserved admission is released, and the attempt's journal entry is closed — no orphaned
     * audit entry survives.
     *
     * @return {@code true} when the attempt was handed to a worker
     */
    private boolean admitAutomaticRetry(MutableSubmission submission, Instant now) {
        int nextAttempt;
        synchronized (registryLock) {
            // INV-R4: a competing manual retry already cleared this row's schedule or moved its
            // generation past the due time — never double-admit it.
            if (submission.status != ContactStatus.FAILED || submission.nextRetryAt == null
                    || submission.nextRetryAt.isAfter(now)
                    || submission.attempt >= submission.maxAttempts) {
                return false;
            }
            // REQ-06: defensive second gate - automatic retry is refused past the bound, and the
            // schedule is quiesced so the row is not re-examined.
            if (pastDeadline(submission, now)) {
                submission.nextRetryAt = null;
                return false;
            }
            // REQ-03 (this task): a closed operator gate defers this automatic retry before the
            // attempt is admitted or any counter is touched. It sits outside the try below so the
            // deferral writes no journal entry (INV-G2); the scanner's per-row catch pushes the
            // row's nextRetryAt to the next backoff slot.
            requireDispatchGateOpenLocked(submission.clientKey);
            // REQ-03 (this task): the delivery-quarantine fence sits directly behind the dispatch
            // gates, in the same registryLock section and before any capacity is reserved, so a
            // refusal mutates nothing and writes no journal entry.
            requireDeliveryQuarantineOpenLocked(submission.clientKey);
            nextAttempt = submission.attempt + 1;
            String previousError = submission.error;
            Instant previousCompletedAt = submission.completedAt;
            Instant previousHeartbeatAt = submission.lastHeartbeatAt;
            Instant previousLeaseExpiresAt = submission.executionLeaseExpiresAt;
            boolean reserved = false;
            try {
                // REQ-02 / REQ-04: the gate runs inside the try so a refused automatic retry is
                // audited and closed exactly once like a manual one.
                reserveAdmissionLocked(submission.clientKey);
                reserved = true;
                // REQ-02 / REQ-04: the automatic retry is charged to the row's client exactly
                // like a manual one.
                markChargedLocked(submission);
                submission.attempt = nextAttempt;
                submission.status = ContactStatus.QUEUED;
                submission.startedAt = null;
                submission.completedAt = null;
                submission.error = null;
                submission.lastHeartbeatAt = null;
                submission.executionLeaseExpiresAt = null;
                submission.nextRetryAt = null;
                // REQ-03 (this task): a scanner-admitted attempt is journaled under the fixed
                // auto-retry marker — the scanner thread's ambient context is never inherited.
                submission.attemptRequestIds.put(nextAttempt, AUTO_RETRY_REQUEST_ID);
                admitAttemptLocked(submission, nextAttempt);
                enqueueLocked(submission.submissionId, nextAttempt, submission.clientKey);
                // REQ-04 (this task): the admission is complete, so it may claim the client's
                // single HALF_OPEN probe slot; the rollback below releases it again.
                claimProbeLocked(submission.clientKey, submission.submissionId, nextAttempt);
            } catch (RuntimeException e) {
                if (!reserved) {
                    // REQ-05 (this task): a per-client pending-budget refusal is journal-free, so
                    // a client parked at its cap cannot inflate the journal once per scan and the
                    // deferred row keeps its attempt, status and schedule untouched.
                    if (e instanceof ContactPendingLimitExceededException) {
                        throw e;
                    }
                    // REQ-04: nothing was mutated, so only the refused attempt itself is recorded.
                    journalRejectedAdmission(submission, nextAttempt, AUTO_RETRY_REQUEST_ID, e);
                    throw e;
                }
                // REQ-04: roll the re-queue back to the exact pre-admission FAILED shape and
                // release the admission this scan reserved.
                failQuietly(submission, nextAttempt, admissionErrorCode(e, CONTACT_QUEUE_FULL));
                submission.attempt = nextAttempt - 1;
                submission.status = ContactStatus.FAILED;
                submission.completedAt = previousCompletedAt;
                submission.error = previousError;
                submission.lastHeartbeatAt = previousHeartbeatAt;
                submission.executionLeaseExpiresAt = previousLeaseExpiresAt;
                // The gate is still saturated: push the schedule to the next backoff slot so a
                // later scan retries it without burning the attempt.
                submission.nextRetryAt = computeNextRetryAt(submission, now, previousError);
                releaseAdmissionLocked(submission, nextAttempt);
            }
        }
        return true;
    }

    /**
     * REQ-02: deterministic capped exponential backoff for a retryable FAILED attempt:
     * {@code completedAt + min(retryBackoffMaxMs, retryBackoffBaseMs * 2^(attempt-1))} —
     * base, base*2, base*4, ... clamped to the configured cap. {@code null} when the row is not
     * a retryable FAILED attempt: DELIVERED (null error), shutdown-cancelled, or the attempt
     * budget is exhausted.
     */
    private Instant computeNextRetryAt(MutableSubmission submission, Instant completedAt,
            String error) {
        // REQ-06: a deadline failure never schedules a retry (INV-D2) - the bound is spent.
        if (error == null || CONTACT_SUBMISSION_CANCELLED.equals(error)
                || CONTACT_DEADLINE_EXCEEDED.equals(error)
                // REQ-03 (this task): a pause-expired failure never schedules an automatic
                // retry either - the pause window is spent, and the automatic scanner must not
                // requeue it. Manual /retry stays governed by the existing retry rules.
                || CONTACT_PAUSE_EXPIRED.equals(error)
                || submission.attempt >= submission.maxAttempts) {
            return null;
        }
        long delayMs = retryBackoffBaseMs;
        for (int i = 1; i < submission.attempt && delayMs < retryBackoffMaxMs; i++) {
            delayMs = Math.min((long) retryBackoffMaxMs, delayMs * 2);
        }
        Instant candidate = completedAt.plusMillis(delayMs);
        // REQ-06: a schedule at or after the frozen bound is not written.
        if (submission.deadlineAt != null && !candidate.isBefore(submission.deadlineAt)) {
            return null;
        }
        return candidate;
    }

    /** Clamps an optional list limit into {@code [1, MAX_LIST_LIMIT]} (jobs' pattern). */
    public int clampLimit(Integer limit) {
        if (limit == null) {
            return DEFAULT_LIST_LIMIT;
        }
        return Math.max(1, Math.min(limit, MAX_LIST_LIMIT));
    }

    // ---------------------------------------------------------------------
    //  Worker + fencing
    // ---------------------------------------------------------------------

    /**
     * Admission stamping (REQ-05 / REQ-06): the moment a slot is reserved the attempt is
     * {@code DISPATCHING} with its execution lease stamped, so a slot that is still waiting
     * in the pool can never strand behind a busy worker, and the at-most-{@code
     * workerCount + queueCapacity} live-attempt gate holds across admission, not just
     * execution. The attempt's journal entry is opened here and its id stored so the
     * terminal / reaper close happens exactly once (REQ-08 / INV-C2).
     *
     * <p>Called only under {@link #registryLock}.</p>
     */
    private void admitAttemptLocked(MutableSubmission submission, int generation) {
        Instant now = Instant.now(clock);
        submission.status = ContactStatus.DISPATCHING;
        // REQ-04 (this task): every generation starts a fresh dispatch epoch, so a hand-off queued
        // before a pause (or for an older generation) can never be mistaken for this one.
        submission.dispatchEpoch++;
        submission.dispatchStarted = false; // new generation: the fence is reset with it
        submission.dispatchWorker = null; // REQ-01: no handle can be inherited by a new generation
        submission.startedAt = now;
        submission.lastHeartbeatAt = now;
        submission.executionLeaseExpiresAt = now.plusSeconds(executionLeaseSeconds);
        String entryId = beginQuietly(submission, generation);
        if (entryId != null) {
            submission.auditEntryIds.put(generation, entryId);
        }
    }

    /**
     * Worker execution: re-checks that the row still exists and this generation still owns a
     * live {@code DISPATCHING} attempt (a late task for an evicted, reaped, or superseded
     * attempt is a no-op), then calls the dispatcher outside the lock (REQ-06 / REQ-07). The
     * {@code DISPATCHING} stamp and the execution lease were already taken at admission.
     *
     * <p>The executing thread is published on the row (REQ-01) so the lease reaper can interrupt
     * it, and both the handle and the thread's interrupt status are cleared in the {@code
     * finally} (REQ-03) before the worker returns to the pool — the next task on that executor
     * thread starts with {@code isInterrupted() == false} (INV-C9).</p>
     */
    private void runAttempt(String submissionId, int generation, int epoch) {
        Thread self = Thread.currentThread();
        String attemptRequestId;
        synchronized (registryLock) {
            MutableSubmission submission = submissions.get(submissionId);
            if (submission == null || submission.attempt != generation
                    || submission.dispatchEpoch != epoch
                    || submission.status != ContactStatus.DISPATCHING) {
                return; // fenced out: evicted, reaped, superseded, cancelled, or queued under an
                        // epoch a pause or a same-attempt resume has since bumped (REQ-04) — a late
                        // task is a no-op and never touches the dispatcher or the counters
            }
            // REQ-03 fence write: under registryLock, immediately before the dispatcher call,
            // so cancel and worker start race to exactly one winner (INV-C-01).
            submission.dispatchStarted = true;
            // REQ-01: the reaper addresses exactly this generation's worker through this handle.
            submission.dispatchWorker = new DispatchWorker(self, generation);
            // REQ-02 (this task): the request id is read from the row, never from whatever the
            // pooled thread happens to carry, so no attempt can inherit another request's id.
            attemptRequestId = submission.attemptRequestIds.get(generation);
        }
        // REQ-02 (this task): install this attempt's id on the executing thread for the whole
        // dispatch, then remove it in the finally so a reused pool thread starts clean.
        if (attemptRequestId == null) {
            RequestContext.clear();
        } else {
            RequestContext.set(attemptRequestId);
        }
        boolean success;
        String boundedError;
        try {
            try {
                dispatcher.dispatch(submissionId, generation);
                success = true;
                boundedError = null;
            } catch (InterruptedException e) {
                // REQ-03: a reaped attempt's interrupt is a dispatch failure, not a crash.
                log.debug("contact dispatch attempt {} of {} interrupted by the lease reaper",
                        generation, submissionId);
                success = false;
                boundedError = CONTACT_DISPATCH_FAILED;
            } catch (Exception e) {
                // INV-C3: only the bounded code reaches the row, the journal, and the snapshots.
                log.debug("contact dispatch attempt {} of {} failed", generation, submissionId, e);
                success = false;
                boundedError = CONTACT_DISPATCH_FAILED;
            }
            if (Thread.interrupted()) {
                // The interrupt landed after dispatch returned: still a reclaimed attempt.
                success = false;
                boundedError = CONTACT_DISPATCH_FAILED;
            }
        } finally {
            // REQ-02 (this task): the request id never outlives the attempt on a pooled thread.
            RequestContext.clear();
            // INV-C7: only clear a handle that still names this thread *and* this generation.
            synchronized (registryLock) {
                MutableSubmission submission = submissions.get(submissionId);
                DispatchWorker held = submission == null ? null : submission.dispatchWorker;
                if (held != null && held.thread() == self && held.generation() == generation) {
                    submission.dispatchWorker = null;
                }
            }
            // INV-C9: handle clear first, own interrupt flag clear second, so nothing leaks into
            // the next task this pooled thread runs.
            Thread.interrupted();
        }
        finishAttempt(submissionId, generation, epoch, success, boundedError);
    }

    /**
     * Worker completion: fenced on the generation <em>and</em> the {@code DISPATCHING} status —
     * a late completion from a reaped or superseded attempt must not overwrite the terminal
     * (or newer) state, its error, or its completion time (REQ-07).
     */
    private void finishAttempt(String submissionId, int generation, int epoch, boolean success,
            String boundedError) {
        synchronized (registryLock) {
            MutableSubmission submission = submissions.get(submissionId);
            if (submission == null || submission.attempt != generation
                    || submission.dispatchEpoch != epoch
                    || submission.status != ContactStatus.DISPATCHING) {
                return; // fenced out: the reaper, a pause, a same-attempt resume or a newer
                        // generation already owns this row (REQ-04)
            }
            terminalizeLocked(submission, success ? ContactStatus.DELIVERED : ContactStatus.FAILED,
                    success ? null : boundedError, Instant.now(clock));
        }
    }

    /**
     * The single funnel every terminal transition takes (INV-C1): stamp under the lock, close
     * the attempt's journal entry exactly once, and release the pending counter.
     *
     * <p>REQ-02 quarantine upgrade: a <em>retryable</em> failure ({@code CONTACT_DISPATCH_FAILED}
     * or {@code CONTACT_DELIVERY_LEASE_EXPIRED}) that has reached {@code maxAttempts} commits
     * {@code DEAD_LETTERED} instead of resting in {@code FAILED} forever — inside this same
     * critical section, with the original bounded error preserved, the execution stamps cleared,
     * and the generation's {@code CONTACT_SUBMIT} entry closed exactly once with the
     * {@code CONTACT_DEAD_LETTERED} failure detail. A shutdown-cancelled failure
     * ({@code CONTACT_SUBMISSION_CANCELLED}) never upgrades and stays {@code FAILED}.</p>
     *
     * <p>REQ-02 / REQ-03 (this task) operator-abort origin: the quarantine branch keys off the
     * resolved {@code target}, not off the upgrade boolean, so an operator abort
     * ({@code to == DEAD_LETTERED}, error {@code CONTACT_OPERATOR_ABORTED}) commits the same
     * quarantine bookkeeping from this one funnel — the execution-start fence is cleared with the
     * executions stamps, and the generation's {@code CONTACT_SUBMIT} entry closes exactly once with
     * the {@code CONTACT_DEAD_LETTERED} detail, while the row keeps its own bounded error so the
     * quarantine origin stays distinguishable.</p>
     */
    private void terminalizeLocked(MutableSubmission submission, ContactStatus to, String error,
            Instant now) {
        boolean deadLettered = to == ContactStatus.FAILED
                && (CONTACT_DISPATCH_FAILED.equals(error)
                        || CONTACT_DELIVERY_LEASE_EXPIRED.equals(error))
                && submission.attempt >= submission.maxAttempts;
        ContactStatus target = deadLettered ? ContactStatus.DEAD_LETTERED : to;
        if (!submission.status.allows(submission.status, target)) {
            throw new IllegalStateException(
                    "Illegal contact transition " + submission.status + " -> " + target);
        }
        ContactStatus from = submission.status;
        submission.status = target;
        submission.completedAt = now;
        submission.error = error;
        submission.lastHeartbeatAt = null;
        submission.executionLeaseExpiresAt = null;
        // REQ-05 (this task): pause bookkeeping is cleared on every terminal transition, so a
        // terminal snapshot never carries pausedAt or pauseReason.
        submission.pausedAt = null;
        submission.pauseReason = null;
        // REQ-01: a terminal row owns no worker, so a handle can never outlive its live attempt.
        submission.dispatchWorker = null;
        // REQ-02: a retryable FAILED attempt below the budget gets its deterministic schedule;
        // anything else (DELIVERED, budget-exhausted, quarantined, shutdown-cancelled) carries
        // none.
        submission.nextRetryAt = (target == ContactStatus.FAILED)
                ? computeNextRetryAt(submission, now, error)
                : null;
        if (target == ContactStatus.DEAD_LETTERED) {
            // The execution started stamp and the execution-start fence belong to the quarantined
            // attempt: clear both so the dead-lettered snapshot carries only the bounded error and
            // completion time, and no later writer can read a stale dispatchStarted fence.
            submission.startedAt = null;
            submission.dispatchStarted = false;
        } else if (from == ContactStatus.PAUSED) {
            // REQ-04 (this task): a terminal target reached from PAUSED owns no execution-start
            // fence either, so no later writer can read a stale one.
            submission.dispatchStarted = false;
        }
        int generation = submission.attempt;
        // REQ-03 / REQ-04: a still-waiting lane entry for this generation dies with the
        // transition, and the client's charge is released exactly once (INV-CQ2).
        withdrawLaneEntryLocked(submission.submissionId, generation);
        if (target == ContactStatus.DELIVERED) {
            succeedQuietly(submission, generation);
        } else if (target == ContactStatus.DEAD_LETTERED) {
            failQuietly(submission, generation, CONTACT_DEAD_LETTERED);
        } else {
            failQuietly(submission, generation, error);
        }
        releaseChargeLocked(submission);
        // REQ-02 / REQ-03 / REQ-04 / REQ-05 (this task): the single delivery-quarantine outcome
        // funnel. Fenced by the attempt generation and the probe ownership the transition above
        // was decided on, so a late completion from a reaped, superseded or post-probe attempt
        // cannot close a newly opened quarantine or move the current failure count.
        recordDeliveryOutcomeLocked(submission, generation, submission.dispatchEpoch, target, error,
                now);
    }

    // ---------------------------------------------------------------------
    //  Admission gate
    // ---------------------------------------------------------------------

    /**
     * The admission gate (REQ-02 / REQ-05): one client may hold at most
     * {@code maxActiveSubmissionsPerClient} non-terminal submissions, and the registry at most
     * {@code workerCount + queueCapacity} pending attempts. Both counters are read before either is
     * written, and the caller sets {@code charged} right after, so a refused caller leaves no
     * counter residue behind.
     */
    private void reserveAdmissionLocked(String clientKey) {
        int active = activeSubmissions.getOrDefault(clientKey, 0);
        if (active >= maxActiveSubmissionsPerClient) {
            throw new ContactQuotaExceededException(maxActiveSubmissionsPerClient, active);
        }
        // REQ-03 (this task): the per-client pending budget sits between the quota and the global
        // gate, so one client can never consume every pending slot while another still has room.
        if (maxPendingSubmissionsPerClient > 0) {
            int pending = pendingForClientLocked(clientKey);
            if (pending >= maxPendingSubmissionsPerClient) {
                throw new ContactPendingLimitExceededException(
                        maxPendingSubmissionsPerClient, pending);
            }
        }
        if (pendingAttempts >= workerCount + queueCapacity) {
            throw new ContactQueueFullException();
        }
        activeSubmissions.put(clientKey, active + 1);
        pendingAttempts++;
    }

    /**
     * REQ-01 (this task): the admission charge — one per-client quota slot and one
     * {@code pendingAttempts} slot, taken together by {@link #reserveAdmissionLocked(String)} and
     * released separately ({@link #releaseChargeLocked} releasing both through the guarded
     * {@link #releasePendingLocked}). Pause releases only the pending half, which is why the two
     * flags are tracked apart.
     */
    private void markChargedLocked(MutableSubmission submission) {
        submission.charged = true;
        submission.pendingHeld = true;
    }

    /**
     * INV-C4: the atomic admission rollback — the row, its index entry, its waiting lane entry and
     * its charge are dropped together (REQ-04).
     */
    private void rollbackAdmissionLocked(MutableSubmission submission) {
        // REQ-04 (this task): a rolled-back admission never reaches a delivery outcome, so a probe
        // it claimed is released here (a no-op when this row owns no probe), before the row leaves
        // the registry.
        releaseProbeLocked(submission, submission.attempt, submission.dispatchEpoch);
        withdrawLaneEntryLocked(submission.submissionId, submission.attempt);
        submissions.remove(submission.submissionId);
        ClientScopedKey scoped = scopedKey(submission);
        if (scoped != null) {
            idempotencyIndex.remove(scoped, submission.submissionId);
        }
        releaseChargeLocked(submission);
    }

    /**
     * REQ-05: the row-preserving admission rollback — releases only the reservation made by
     * {@link #reserveAdmissionLocked(String)} and the lane entry it queued for a submission that
     * already existed. Unlike {@link #rollbackAdmissionLocked(MutableSubmission)} it never removes
     * the row or its idempotency mapping, so a rejected {@code retry()} / {@code redrive()} /
     * automatic retry leaves the durable submission exactly as it was.
     */
    private void releaseAdmissionLocked(MutableSubmission submission, int generation) {
        // REQ-04 (this task): a refused admission (quota, pending budget, queue or a gate) releases
        // its probe exactly once, so a probe the downstream gates refused never wedges the client.
        releaseProbeLocked(submission, generation, submission.dispatchEpoch);
        withdrawLaneEntryLocked(submission.submissionId, generation);
        releaseChargeLocked(submission);
    }

    /**
     * REQ-02 / REQ-04: releases this row's quota slot and gate slot exactly once. Terminal
     * transitions, retention evictions and reverted admissions all funnel here, and the
     * {@code charged} flag makes the release idempotent, so a late fenced worker can never
     * under-count another client's budget.
     */
    private void releaseChargeLocked(MutableSubmission submission) {
        if (!submission.charged) {
            return;
        }
        submission.charged = false;
        int active = activeSubmissions.getOrDefault(submission.clientKey, 1) - 1;
        if (active <= 0) {
            activeSubmissions.remove(submission.clientKey);
        } else {
            activeSubmissions.put(submission.clientKey, active);
        }
        // REQ-01 (this task): the pending slot goes through its own guarded release, so a row that
        // already handed its slot back at pause (INV-PA-3) cannot decrement the counter twice.
        releasePendingLocked(submission);
    }

    /**
     * REQ-01 / REQ-04 (this task): the <em>single</em> place {@code pendingAttempts} can go down.
     * The {@code pendingHeld} flag makes the release idempotent, so pause (release pending, keep
     * the quota charge), a terminal transition from {@code PAUSED} (release quota only — the
     * pending slot already went at pause) and a late fenced worker (a no-op) can never
     * double-decrement the dispatch-pool counter (INV-PA-3).
     *
     * <p>Called only under {@link #registryLock}.</p>
     */
    private void releasePendingLocked(MutableSubmission submission) {
        if (!submission.pendingHeld) {
            return;
        }
        submission.pendingHeld = false;
        if (pendingAttempts > 0) {
            pendingAttempts--;
        }
    }

    /**
     * REQ-02 (this task): client key -> rows of that client currently holding a pending slot,
     * derived on demand from the single source of truth {@code pendingHeld}. No second mutable
     * counter and no retained per-client map exist, so the derived count can never drift from
     * {@code pendingAttempts}; the scan is bounded by {@code maxRetainedSubmissions}.
     *
     * <p>Called only under {@link #registryLock}.</p>
     */
    private Map<String, Integer> pendingByClientLocked() {
        Map<String, Integer> pending = new HashMap<>();
        for (MutableSubmission submission : submissions.values()) {
            if (!submission.pendingHeld) {
                continue;
            }
            String key = submission.clientKey == null
                    ? ClientKeyResolver.UNKNOWN_CLIENT : submission.clientKey;
            pending.merge(key, 1, Integer::sum);
        }
        return pending;
    }

    /**
     * REQ-02 (this task): the named client's count of rows holding a pending slot, derived from
     * {@code pendingHeld} exactly like {@link #pendingByClientLocked()}.
     *
     * <p>Called only under {@link #registryLock}.</p>
     */
    private int pendingForClientLocked(String clientKey) {
        String key = clientKey == null ? ClientKeyResolver.UNKNOWN_CLIENT : clientKey;
        return pendingByClientLocked().getOrDefault(key, 0);
    }

    /**
     * REQ-03 (this task): re-takes one {@code pendingAttempts} slot for a resumed row, after the
     * capacity check has passed. The {@code workerCount + queueCapacity} gate is the same one
     * new admissions use, so a resumed row can never push the pool past its ceiling; the caller
     * sets {@code pendingHeld} right after, so a refused resume leaves no counter residue.
     *
     * <p>REQ-03 (this task): a resume also re-takes a per-client pending slot, so it re-checks the
     * per-client pending budget before the global gate — the same ordered pair the admission gate
     * applies, minus the quota gate (a {@code PAUSED} row keeps its quota charge).</p>
     *
     * <p>Called only under {@link #registryLock}.</p>
     */
    private void reservePendingSlotLocked(String clientKey) {
        if (maxPendingSubmissionsPerClient > 0) {
            int pending = pendingForClientLocked(clientKey);
            if (pending >= maxPendingSubmissionsPerClient) {
                throw new ContactPendingLimitExceededException(
                        maxPendingSubmissionsPerClient, pending);
            }
        }
        if (pendingAttempts >= workerCount + queueCapacity) {
            throw new ContactQueueFullException();
        }
        pendingAttempts++;
    }

    // ---------------------------------------------------------------------
    //  Per-client lanes and the fair dispatcher (REQ-03)
    // ---------------------------------------------------------------------

    /**
     * Queues one admitted attempt on its client's FIFO lane and wakes the dispatcher. Called only
     * under {@link #registryLock}, so the lane map stays bounded by the clients that currently hold
     * queued work (INV-CQ4).
     */
    private void enqueueLocked(String submissionId, int generation, String clientKey) {
        String key = clientKey == null ? ClientKeyResolver.UNKNOWN_CLIENT : clientKey;
        Deque<LaneEntry> lane = lanes.get(key);
        if (lane == null) {
            lane = new ArrayDeque<>();
            lanes.put(key, lane);
            laneOrder.addLast(key);
        }
        // REQ-04 (this task): the entry carries the row's current dispatch epoch, so a pause or a
        // same-attempt resume (both bump it) leaves any entry queued before them recognisably stale.
        MutableSubmission row = submissions.get(submissionId);
        lane.addLast(new LaneEntry(submissionId, generation, row == null ? 0 : row.dispatchEpoch));
        registryLock.notifyAll();
    }

    /**
     * The daemon dispatcher (REQ-03): serves the lanes round-robin and keeps at most
     * {@code workerCount} attempts in flight, so nothing is handed to the bounded pool while every
     * worker is busy and the pool queue can no longer become the backlog one client occupies.
     */
    private void dispatchLoop() {
        List<DispatchSlot> handOffs = new ArrayList<>();
        while (true) {
            handOffs.clear();
            synchronized (registryLock) {
                while (handOffs.isEmpty()) {
                    if (shutdownRequested) {
                        return;
                    }
                    while (dispatchedInFlight < workerCount) {
                        Poll poll = pollNextLocked();
                        if (poll.entry() != null) {
                            // REQ-02: the slot and the client's dispatching count are reserved in
                            // the same lock section as the worker slot (INV-CQ5).
                            handOffs.add(reserveSlotLocked(poll.entry(), poll.clientKey()));
                            continue;
                        }
                        if (poll.roundComplete()) {
                            // Every non-empty lane was already served: open the next round
                            // instead of parking work behind the barrier (INV-CQ3).
                            servedThisRound.clear();
                            continue;
                        }
                        break; // nothing eligible (all lanes capped, or round just cleared): park
                    }
                    if (!handOffs.isEmpty()) {
                        break;
                    }
                    if (dispatchedInFlight == 0 && lanes.isEmpty()) {
                        // Idle: no per-client round state outlives the work (INV-CQ4).
                        servedThisRound.clear();
                    }
                    try {
                        registryLock.wait();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
            }
            for (DispatchSlot slot : handOffs) {
                handOff(slot);
            }
        }
    }

    /**
     * REQ-03 / REQ-04: one round-robin step: the least recently served lane with an entry wins,
     * its ring slot moves to the tail, and its key is marked for the current round. A lane whose
     * client is already at the dispatching cap is rotated to the tail with its entries, its lane
     * and its ring slot intact and is never marked served, so the skipped lane consumes no turn
     * and an uncapped client later in the ring is served in the same sweep. A {@code null} entry
     * means no client is eligible in this sweep: {@code roundComplete} is true whenever the round
     * mark is non-empty, so the dispatcher opens the next round instead of parking behind a capped
     * lane (REQ-03), and only an empty round mark — no lane eligible at all, because every
     * non-empty lane is capped or no lane exists — parks the dispatcher.
     */
    private Poll pollNextLocked() {
        pollSweeps.incrementAndGet();
        if (servedThisRound.size() >= workerCount + queueCapacity) {
            // INV-CQ4: the round mark is bounded by the dispatch gate, so an unbounded client
            // population can never pin unbounded per-client state.
            servedThisRound.clear();
        }
        int sweep = laneOrder.size();
        for (int i = 0; i < sweep; i++) {
            String key = laneOrder.pollFirst();
            if (key == null) {
                break;
            }
            Deque<LaneEntry> lane = lanes.get(key);
            if (lane == null) {
                continue; // defensive: a lane and its ring slot are dropped together
            }
            if (atDispatchCapLocked(key)) {
                // REQ-03: keep the entries, the lane and the turn; REQ-04: never mark it served.
                laneOrder.addLast(key);
                continue;
            }
            if (servedThisRound.contains(key)) {
                laneOrder.addLast(key);
                continue;
            }
            LaneEntry entry = lane.pollFirst();
            if (lane.isEmpty()) {
                // An emptied lane drops its ring slot and its map entry immediately (INV-CQ4);
                // the round mark stays, so a client cannot take two turns inside one round.
                lanes.remove(key);
            } else {
                laneOrder.addLast(key);
            }
            servedThisRound.add(key);
            return new Poll(entry, key, false);
        }
        // REQ-03 / REQ-04: a capped lane never enters the round mark, so reporting the round
        // complete hands the already-served clients no second turn inside this round - the round
        // is cleared and restarted - while an uncapped client with more queued entries keeps
        // dispatching on the free workers instead of being throttled to one attempt per capped
        // lane release. Only an empty round mark parks the dispatcher.
        return new Poll(null, null, !servedThisRound.isEmpty());
    }

    /**
     * REQ-01: whether one client already holds as many worker hand-offs as the cap allows.
     * {@code 0} disables the cap entirely and reproduces the unlimited execution share.
     */
    private boolean atDispatchCapLocked(String clientKey) {
        return maxDispatchingPerClient > 0
                && dispatchingByClient.getOrDefault(clientKey, 0) >= maxDispatchingPerClient;
    }

    /**
     * REQ-02: reserves one worker slot for one hand-off and charges it to the entry's client, in
     * the same {@link #registryLock} section that reserves the worker slot, so a batch of
     * hand-offs can never over-commit one client's share. Only a hand-off writes this map, so a
     * waiting lane entry never counts toward the cap (INV-CQ6).
     */
    private DispatchSlot reserveSlotLocked(LaneEntry entry, String clientKey) {
        String key = clientKey == null ? ClientKeyResolver.UNKNOWN_CLIENT : clientKey;
        dispatchingByClient.merge(key, 1, Integer::sum);
        dispatchedInFlight++;
        // REQ-04 (this task): the hand-off carries the epoch the entry was queued under (through
        // the entry), so the worker can tell a live claim from one queued before a pause or a
        // same-attempt resume.
        return new DispatchSlot(entry, key);
    }

    /**
     * REQ-02 / REQ-05: returns this hand-off's worker slot and its client's dispatching slot
     * exactly once (INV-CQ5). The ticket's one-shot flag makes a duplicate or stale completion a
     * no-op, so it can never decrement another generation's or another client's count, and a
     * zero-count entry is removed, keeping the map bounded by clients with a live worker
     * (INV-CQ6).
     */
    private void releaseSlotLocked(DispatchSlot slot) {
        if (slot.released()) {
            return;
        }
        slot.markReleased();
        if (dispatchedInFlight > 0) {
            dispatchedInFlight--;
        }
        Integer live = dispatchingByClient.get(slot.clientKey());
        if (live != null) {
            int remaining = live - 1;
            if (remaining <= 0) {
                dispatchingByClient.remove(slot.clientKey());
            } else {
                dispatchingByClient.put(slot.clientKey(), remaining);
            }
        }
        registryLock.notifyAll();
    }

    /** Hands one reserved attempt to the pool; the worker's return releases its ticket. */
    private void handOff(DispatchSlot slot) {
        LaneEntry entry = slot.entry();
        try {
            executor.execute(() -> {
                try {
                    runAttempt(entry.submissionId(), entry.generation(), slot.epoch());
                } finally {
                    attemptFinished(slot);
                }
            });
        } catch (RejectedExecutionException e) {
            // Backstop only: the dispatcher holds at most workerCount tasks, so a rejection means
            // the pool was shut down beneath it. Give the worker slot and the client's dispatching
            // slot back, then re-queue: the fresh lane entry has to win a new reservation, so a
            // rejected hand-off holds no residual slot (INV-CQ7).
            attemptFinished(slot);
            LockSupport.parkNanos(1_000_000L); // 1 ms yield instead of spinning the dispatcher
            reEnqueue(entry);
        }
    }

    /** Re-queues a hand-off the pool refused, unless the row already moved past that generation. */
    private void reEnqueue(LaneEntry entry) {
        synchronized (registryLock) {
            MutableSubmission submission = submissions.get(entry.submissionId());
            if (submission == null || submission.status != ContactStatus.DISPATCHING
                    || submission.attempt != entry.generation() || !submission.charged
                    || submission.dispatchEpoch != entry.epoch()) {
                return; // the row moved on: its charge was already released exactly once (INV-CQ2)
            }
            enqueueLocked(entry.submissionId(), entry.generation(), submission.clientKey);
        }
    }

    /** One worker returned: returns its ticket's slots and wakes the dispatcher. */
    private void attemptFinished(DispatchSlot slot) {
        synchronized (registryLock) {
            releaseSlotLocked(slot);
        }
    }

    /**
     * In-flight attempts for one client key; test seam for slot accounting
     * (REQ-02 / REQ-05). Normalizes {@code null} to the unknown-client key exactly like
     * {@link #enqueueLocked}.
     */
    int dispatchingInFlightForClient(String clientKey) {
        synchronized (registryLock) {
            return dispatchingByClient.getOrDefault(
                    clientKey == null ? ClientKeyResolver.UNKNOWN_CLIENT : clientKey, 0);
        }
    }

    /**
     * Number of client keys with a live in-flight attempt; test seam for the bounded-state
     * invariant INV-CQ6 (the map holds only clients with a live worker).
     */
    int dispatchingClientCount() {
        synchronized (registryLock) {
            return dispatchingByClient.size();
        }
    }

    /**
     * REQ-02 / REQ-07 (this task): the named client's derived pending count (rows holding a
     * pending slot); test seam for the per-client pending budget.
     */
    int pendingAttemptsForClient(String clientKey) {
        synchronized (registryLock) {
            return pendingForClientLocked(clientKey);
        }
    }

    /** The global pending counter, read under the lock that guards it; test seam (REQ-02). */
    int pendingAttemptsTotal() {
        synchronized (registryLock) {
            return pendingAttempts;
        }
    }

    /**
     * REQ-02 (this task): the conservation assertion — the derived per-client pending counts sum
     * exactly to {@code pendingAttempts}, no entry is negative and no entry refers to a client
     * with zero pending rows. Throws {@link IllegalStateException} naming both totals otherwise,
     * so any divergence between the derived count and the global counter is loud.
     */
    void assertPendingConservation() {
        synchronized (registryLock) {
            Map<String, Integer> derived = pendingByClientLocked();
            int sum = 0;
            for (Map.Entry<String, Integer> entry : derived.entrySet()) {
                if (entry.getValue() == null || entry.getValue() <= 0) {
                    throw new IllegalStateException("pending conservation violated: client entry "
                            + "is not positive (" + entry.getValue() + ")");
                }
                sum += entry.getValue();
            }
            if (sum != pendingAttempts) {
                throw new IllegalStateException("pending conservation violated: derived=" + sum
                        + ", pendingAttempts=" + pendingAttempts);
            }
        }
    }

    /**
     * Number of {@link #pollNextLocked()} sweeps the dispatcher has run; test seam for the
     * no-busy-spin assertion (DOD-03), since a parked dispatcher sweeps no further.
     */
    long pollSweepCount() {
        return pollSweeps.get();
    }

    /**
     * Drops the still-waiting lane entry of one generation (REQ-03 / REQ-04): called when a row
     * terminalizes, is evicted, or has an admission reverted, so a cancelled, evicted or reverted
     * attempt can never be dispatched late. A no-op when the entry was already handed to a worker
     * or never queued.
     */
    private void withdrawLaneEntryLocked(String submissionId, int generation) {
        Iterator<Map.Entry<String, Deque<LaneEntry>>> iterator = lanes.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<String, Deque<LaneEntry>> entry = iterator.next();
            Deque<LaneEntry> lane = entry.getValue();
            lane.removeIf(candidate -> candidate.submissionId().equals(submissionId)
                    && candidate.generation() == generation);
            if (lane.isEmpty()) {
                iterator.remove();
                laneOrder.remove(entry.getKey());
            }
        }
    }

    /** Whether a still-waiting lane entry for one generation survives (REQ-03 purge re-check). */
    private boolean laneEntryExistsLocked(String submissionId, int generation) {
        for (Deque<LaneEntry> lane : lanes.values()) {
            for (LaneEntry candidate : lane) {
                if (candidate.submissionId().equals(submissionId)
                        && candidate.generation() == generation) {
                    return true;
                }
            }
        }
        return false;
    }

    // ---------------------------------------------------------------------
    //  Registry access
    // ---------------------------------------------------------------------

    private MutableSubmission requireSubmissionLocked(String submissionId) {
        MutableSubmission submission = submissions.get(submissionId);
        if (submission == null) {
            throw new ContactSubmissionNotFoundException(submissionId);
        }
        return submission;
    }

    private void dropRowLocked(MutableSubmission submission) {
        withdrawLaneEntryLocked(submission.submissionId, submission.attempt);
        submissions.remove(submission.submissionId);
        // REQ-04: removal by the row's own composite and its own submission id, so purging or
        // evicting this client's row can never drop another client's mapping for the same key.
        ClientScopedKey scoped = scopedKey(submission);
        if (scoped != null) {
            // Conditional drop: only when the index still maps this key to this row, so a newer
            // holder of the same key is never clobbered (INV-C5).
            idempotencyIndex.remove(scoped, submission.submissionId);
        }
        // REQ-04: retention eviction releases the client's quota and gate slot exactly once.
        releaseChargeLocked(submission);
    }

    private ContactSubmissionResponse snapshot(MutableSubmission submission) {
        // REQ-05 (this task): pausedAt / pauseReason are carried by the snapshot and are null on
        // every non-PAUSED row (cleared on resume and on every terminal transition), so the
        // @JsonInclude(NON_NULL) response omits both for every existing row shape.
        return new ContactSubmissionResponse(submission.submissionId, submission.status,
                submission.name, submission.email, submission.message, submission.idempotencyKey,
                submission.attempt, submission.maxAttempts, currentAttempt(submission),
                submission.deadlineAt, submission.pausedAt, submission.pauseReason);
    }

    private ContactAttempt currentAttempt(MutableSubmission submission) {
        return new ContactAttempt(submission.attempt, submission.status, submission.startedAt,
                submission.completedAt, submission.error,
                submission.auditEntryIds.get(submission.attempt),
                submission.lastHeartbeatAt, submission.executionLeaseExpiresAt,
                submission.nextRetryAt);
    }

    // ---------------------------------------------------------------------
    //  Best-effort journal seams (INV-C2 / INV-C3 — the jobs quiet seam, verbatim in shape)
    // ---------------------------------------------------------------------

    /**
     * REQ-04: exactly one bounded {@code CONTACT_HEARTBEAT} entry per successful renewal, opened
     * and closed in this call and never stored on the row, so no later transition can close it
     * twice (H-INV-3). The detail carries only the submission id, the generation and the new lease
     * expiry - no name, email, message or payload - and the request id is the ambient
     * {@link RequestContext} value with the same synthetic fallback rule as {@link #beginQuietly}.
     *
     * <p>Best effort by contract (T-7): an audit failure must never change whether the lease was
     * renewed, so every {@link RuntimeException} is swallowed and only logged.</p>
     */
    private void journalHeartbeatQuietly(String submissionId, int generation,
            Instant leaseExpiresAt) {
        AuditJournalService audit = this.journal;
        if (audit == null) {
            return;
        }
        String ambient = RequestContext.get();
        String requestId = ambient != null ? ambient
                : submissionId + ":heartbeat-" + generation;
        try {
            String entryId = audit.tryBegin(OperationType.CONTACT_HEARTBEAT,
                    ContactHeartbeatAuditDescriptor.of(submissionId, generation, leaseExpiresAt),
                    requestId).map(AuditEntry::id).orElse(null);
            if (entryId == null) {
                return;
            }
            audit.succeed(entryId, Map.of(
                    "submissionId", submissionId,
                    "attempt", generation,
                    "leaseExpiresAt", leaseExpiresAt.toString()));
        } catch (RuntimeException e) {
            log.debug("CONTACT_HEARTBEAT audit failed for submission {} attempt {}: {}",
                    submissionId, generation, e.toString());
        }
    }

    /**
     * Best effort by contract: an audit failure must never change whether an attempt starts, so
     * every throwable is swallowed and a null id simply means "this attempt has no journal
     * entry". The descriptor is bounded and carries no payload: the message body never leaves
     * the registry ({@code ContactAuditDescriptor} holds the trimmed name, the message length,
     * and the key only).
     */
    private String beginQuietly(MutableSubmission submission, int generation) {
        AuditJournalService audit = this.journal;
        if (audit == null) {
            return null;
        }
        // REQ-02 (this task): the attempt's request id is the one captured on the caller thread
        // when the attempt was admitted; the synthetic id is a fallback for rows admitted with no
        // caller request id at all.
        String attemptRequestId = submission.attemptRequestIds.get(generation);
        String requestId = attemptRequestId != null ? attemptRequestId
                : submission.submissionId + ":attempt-" + generation;
        try {
            return openQuietly(audit, submission, generation, requestId);
        } catch (RuntimeException e) {
            log.debug("CONTACT_SUBMIT audit begin failed for submission {} attempt {}: {}",
                    submission.submissionId, generation, e.toString());
            return null;
        }
    }

    /**
     * The single {@code audit.begin} seam every {@code CONTACT_SUBMIT} row goes through: both
     * admission ({@link #beginQuietly}) and a gate-refused attempt ({@link
     * #journalRejectedAdmission}) open their entry here, so one attempt can never be journaled
     * under two different request ids. Runs best effort; the caller supplies the request id.
     */
    private String openQuietly(AuditJournalService audit, MutableSubmission submission,
            int generation, String requestId) {
        return audit.tryBegin(OperationType.CONTACT_SUBMIT,
                ContactAuditDescriptor.of(submission.submissionId, generation, submission.name,
                        submission.messageLength, submission.idempotencyKey),
                requestId).map(AuditEntry::id).orElse(null);
    }

    /** Closes the attempt's entry as SUCCEEDED; a missing or already-terminal entry is ignored. */
    private void succeedQuietly(MutableSubmission submission, int generation) {
        AuditJournalService audit = this.journal;
        String entryId = submission.auditEntryIds.remove(generation);
        // REQ-04 (this task): the captured request id has the same lifetime as the entry id.
        submission.attemptRequestIds.remove(generation);
        if (audit == null || entryId == null) {
            return;
        }
        try {
            audit.succeed(entryId, Map.of(
                    "submissionId", submission.submissionId,
                    "attempt", generation,
                    "outcome", "DELIVERED"));
        } catch (RuntimeException e) {
            log.debug("CONTACT_SUBMIT audit succeed failed for submission {} attempt {}: {}",
                    submission.submissionId, generation, e.toString());
        }
    }

    /** Closes the attempt's entry as FAILED with a bounded code; a missing entry is ignored. */
    private void failQuietly(MutableSubmission submission, int generation, String error) {
        AuditJournalService audit = this.journal;
        String entryId = submission.auditEntryIds.remove(generation);
        // REQ-04 (this task): the captured request id has the same lifetime as the entry id.
        submission.attemptRequestIds.remove(generation);
        if (audit == null || entryId == null) {
            return;
        }
        try {
            audit.fail(entryId, error == null ? CONTACT_DISPATCH_FAILED : error);
        } catch (RuntimeException e) {
            log.debug("CONTACT_SUBMIT audit fail failed for submission {} attempt {}: {}",
                    submission.submissionId, generation, e.toString());
        }
    }

    /**
     * REQ-04: a re-admission the gate refuses before it reserves anything mutates no row, so the
     * refused attempt is audited on its own — opened and closed in one step with the bounded code
     * its gate carries. No {@code PENDING} entry is ever left behind (INV-C2).
     */
    private void journalRejectedAdmission(MutableSubmission submission, int generation,
            String requestId, RuntimeException cause) {
        AuditJournalService audit = this.journal;
        if (audit == null) {
            return;
        }
        String entryId;
        try {
            entryId = openQuietly(audit, submission, generation, requestId != null ? requestId
                    : submission.submissionId + ":attempt-" + generation);
        } catch (RuntimeException e) {
            log.debug("CONTACT_SUBMIT audit begin failed for submission {} attempt {}: {}",
                    submission.submissionId, generation, e.toString());
            return;
        }
        try {
            audit.fail(entryId, admissionErrorCode(cause, CONTACT_DISPATCH_FAILED));
        } catch (RuntimeException e) {
            log.debug("CONTACT_SUBMIT audit fail failed for submission {} attempt {}: {}",
                    submission.submissionId, generation, e.toString());
        }
    }

    /**
     * The bounded code an admission failure is recorded under: the per-client quota gate answers
     * {@link #CONTACT_QUOTA_EXCEEDED}, the global dispatch gate {@link #CONTACT_QUEUE_FULL}, and
     * any other failure keeps the caller's fallback instead of being mislabeled as saturation.
     */
    private static String admissionErrorCode(RuntimeException cause, String fallback) {
        if (cause instanceof ContactQuotaExceededException) {
            return CONTACT_QUOTA_EXCEEDED;
        }
        if (cause instanceof ContactPendingLimitExceededException) {
            return CONTACT_PENDING_LIMIT_EXCEEDED;
        }
        if (cause instanceof ContactQueueFullException) {
            return CONTACT_QUEUE_FULL;
        }
        return fallback;
    }

    // ---------------------------------------------------------------------
    //  Normalization
    // ---------------------------------------------------------------------

    /** An omitted or blank key is "no key": it skips the idempotency index entirely. */
    private static String normalizeKey(String rawKey) {
        if (rawKey == null) {
            return null;
        }
        String trimmed = rawKey.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /**
     * Canonical fingerprint of the normalized payload: length-prefixed fields plus SHA-256, the
     * same injective encoding the jobs' fingerprint uses — only fields that normalize to the
     * same canonical form collide (REQ-04).
     */
    private static String fingerprint(String name, String email, String message,
            int effectiveDeadlineSeconds) {
        StringBuilder canonical = new StringBuilder(64);
        appendField(canonical, name);
        appendField(canonical, email);
        appendField(canonical, message);
        // REQ-03: the effective total-life bound is part of the key's identity. Appending it
        // through the same length-prefixed encoding keeps the digest injective, so a payload and a
        // bound can never collide, and a request that omits the field keeps its old key space
        // (effectiveDeadlineSeconds == 0 when the server default is disabled).
        appendField(canonical, Integer.toString(effectiveDeadlineSeconds));
        byte[] bytes = canonical.toString().getBytes(StandardCharsets.UTF_8);
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required by the JVM spec but unavailable", e);
        }
    }

    private static void appendField(StringBuilder out, String value) {
        out.append(value.length()).append(':').append(value).append('\n');
    }

    /**
     * Generation-scoped dispatch worker handle (REQ-01): the executor thread currently inside
     * {@link ContactDispatcher#dispatch} plus the generation it is dispatching. Immutable, and
     * read/written only under {@link #registryLock}, so the thread and its generation can never
     * be observed half-written and one write clears both (INV-C7).
     */
    private static final class DispatchWorker {
        private final Thread thread;
        private final int generation;

        DispatchWorker(Thread thread, int generation) {
            this.thread = thread;
            this.generation = generation;
        }

        Thread thread() {
            return thread;
        }

        int generation() {
            return generation;
        }
    }

    /**
     * Mutable registry row: every attempt-mutable field is touched only under
     * {@link #registryLock} (INV-C1), and the journal-entry map is the exactly-once close
     * bookkeeping (INV-C2).
     */
    /** One queued attempt on a client lane: the row id plus the attempt generation it belongs to. */
    /**
     * REQ-03 / REQ-04: one poll outcome — {@code entry != null} hands that entry off with its
     * client key, {@code roundComplete} opens the next round, and neither means no lane is
     * eligible at all — every non-empty lane is at the dispatching cap, or none exist (park,
     * never spin).
     */
    private record Poll(LaneEntry entry, String clientKey, boolean roundComplete) {
    }

    /**
     * REQ-02 / REQ-05: one hand-off — the entry, its normalized client key and the one-shot
     * release flag that makes the slot accounting idempotent (INV-CQ5).
     */
    private static final class DispatchSlot {
        private final LaneEntry entry;
        private final String clientKey;
        private boolean released;

        private DispatchSlot(LaneEntry entry, String clientKey) {
            this.entry = entry;
            this.clientKey = clientKey;
        }

        private LaneEntry entry() {
            return entry;
        }

        private String clientKey() {
            return clientKey;
        }

        /** REQ-04 (this task): the dispatch epoch this hand-off was reserved under. */
        private int epoch() {
            return entry.epoch();
        }

        private boolean released() {
            return released;
        }

        private void markReleased() {
            this.released = true;
        }
    }

    /**
     * REQ-04 (this task): one waiting lane entry, carrying the dispatch epoch of the row at the
     * moment it was queued. A pause or a same-attempt resume bumps that epoch, so an entry left
     * over from an earlier epoch is recognisably stale when it is polled, handed off or re-queued.
     */
    private record LaneEntry(String submissionId, int generation, int epoch) {
    }

    /**
     * REQ-04: the bounded detail of one {@code CONTACT_HEARTBEAT} journal entry - which
     * submission, which attempt generation and the new lease expiry. Deliberately no contact
     * payload: the heartbeat proves liveness, it never re-journals the submission. The expiry is
     * carried as its ISO-8601 text, so the descriptor stays serializable by a journal whose
     * {@link com.fasterxml.jackson.databind.ObjectMapper} has no {@code JavaTimeModule}.
     */
    private record ContactHeartbeatAuditDescriptor(String submissionId, int attempt,
            String leaseExpiresAt) {

        static ContactHeartbeatAuditDescriptor of(String submissionId, int attempt,
                Instant leaseExpiresAt) {
            return new ContactHeartbeatAuditDescriptor(submissionId, attempt,
                    leaseExpiresAt.toString());
        }
    }

    private static final class MutableSubmission {
        final String submissionId;
        final String name;
        final String email;
        final String message;
        final int messageLength;
        final String idempotencyKey;
        final String fingerprint;
        final Instant createdAt;
        /**
         * REQ-02: the total-life bound ({@code admittedAt + effectiveSeconds}), {@code null} when no
         * bound applies. INV-D1 (amended by UTILTOOLS-241): {@link #submit} sets it at admission and
         * {@link #extendDeadline} is the only other writer — it rewrites it under
         * {@link #registryLock} and only strictly forward (the old value is at or before the clock,
         * the new one is {@code now + extensionSeconds} with {@code extensionSeconds >= 1}). Every
         * other path (retry, redrive, heartbeat, both sweeps, snapshot) can only read it.
         */
        Instant deadlineAt;
        final long admissionOrder;
        /**
         * {@code final} at first admission (REQ-04); {@link #redrive} is the only other writer
         * and extends it to {@code attempt + 1} under {@link #registryLock} when admitting the
         * post-redrive attempt.
         */
        int maxAttempts;
        /** Bounded operator redrive count (REQ-04): 0 at construction, incremented only when a
         *  redrive is *admitted*, under {@link #registryLock}. */
        int redrives;
        /** Bounded operator deadline-extension count (REQ-02, this task): 0 at construction,
         *  incremented only when an extension is *admitted*, under {@link #registryLock}, so a
         *  refused extension can never spend budget (INV-EX2). */
        int deadlineExtensions;
        final Map<Integer, String> auditEntryIds = new HashMap<>();
        /**
         * REQ-01 (this task): generation -> the request id captured on the caller thread when
         * that attempt was admitted. Same bounded, per-row lifetime as {@link #auditEntryIds}
         * (one entry per live attempt, removed when the attempt's journal entry closes), so a
         * reused pool thread can never stamp a stale id and nothing grows across attempts.
         */
        final Map<Integer, String> attemptRequestIds = new HashMap<>();
        // Per-attempt execution-start fence (REQ-03): read and written only under
        // registryLock — set by the worker immediately before ContactDispatcher.dispatch
        // and checked by cancel, so cancellation and worker start race to exactly one
        // winner (INV-C-01); a fenced loser returns without dispatch and without a
        // pendingAttempts write (INV-C-02/03).
        boolean dispatchStarted;
        /** REQ-01: the executor thread inside {@code dispatch} for {@link #attempt}, or null;
         *  read and written only under {@link #registryLock}. */
        DispatchWorker dispatchWorker;

        ContactStatus status = ContactStatus.QUEUED;
        int attempt = 1;
        Instant startedAt;
        Instant completedAt;
        String error;
        Instant lastHeartbeatAt;
        Instant executionLeaseExpiresAt;
        /** REQ-02: due time of the next automatic retry, null when none is scheduled. */
        Instant nextRetryAt;
        /** REQ-02: the normalized client this submission's non-terminal attempts are charged to. */
        String clientKey = ClientKeyResolver.UNKNOWN_CLIENT;
        /**
         * REQ-04: whether this row currently holds one per-client quota slot. Set at admission and
         * cleared only by the single release path, so a late fenced worker or a repeated terminal
         * transition can never release a slot twice (INV-CQ2). Pause and resume deliberately leave
         * this flag alone: a PAUSED row keeps its quota charge (REQ-01).
         */
        boolean charged;
        /**
         * REQ-01 (this task): whether this row currently holds one {@code pendingAttempts} slot.
         * Split out of {@link #charged} so a pause can hand the dispatch-pool slot back without
         * giving up the per-client quota charge, and so no path can decrement the pending counter
         * twice (INV-PA-3).
         */
        boolean pendingHeld;
        /**
         * REQ-04 (this task): the per-row dispatch epoch. Bumped on every pause and on resume (and
         * at every new generation's admission), carried by every {@code LaneEntry}, {@code
         * DispatchSlot} and worker hand-off, and compared under {@link #registryLock} by
         * {@code runAttempt}, {@code finishAttempt} and {@code reEnqueue} — so a hand-off queued
         * before a pause or before a same-attempt resume is fenced out and can never invoke the
         * dispatcher, close the journal entry, release slots or count as an attempt (REQ-04).
         */
        int dispatchEpoch;
        /** REQ-05 (this task): when this row was paused, {@code null} unless PAUSED. */
        Instant pausedAt;
        /** REQ-05 (this task): the operator's bounded pause reason, {@code null} unless PAUSED. */
        String pauseReason;

        MutableSubmission(String submissionId, String name, String email, String message,
                String idempotencyKey, String fingerprint, Instant createdAt, long admissionOrder,
                int maxAttempts, Instant deadlineAt) {
            this.submissionId = submissionId;
            this.name = name;
            this.email = email;
            this.message = message;
            this.messageLength = message.length();
            this.idempotencyKey = idempotencyKey;
            this.fingerprint = fingerprint;
            this.createdAt = createdAt;
            this.deadlineAt = deadlineAt;
            this.admissionOrder = admissionOrder;
            this.maxAttempts = maxAttempts;
        }
    }
}
