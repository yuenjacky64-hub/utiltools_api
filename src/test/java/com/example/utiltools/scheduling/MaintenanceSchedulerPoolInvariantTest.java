package com.example.utiltools.scheduling;

import com.example.utiltools.audit.controller.AuditController;
import com.example.utiltools.audit.model.AuditEntry;
import com.example.utiltools.audit.model.JournalState;
import com.example.utiltools.audit.model.OperationType;
import com.example.utiltools.audit.service.AuditJournalService;
import com.example.utiltools.audit.service.AuditReplayService;
import com.example.utiltools.audit.service.AuditedOperations;
import com.example.utiltools.common.GlobalExceptionHandler;
import com.example.utiltools.crypto.service.CryptoService;
import com.example.utiltools.datetime.service.DateTimeService;
import com.example.utiltools.json.service.JsonService;
import com.example.utiltools.resilience.ResilienceConfig;
import com.example.utiltools.text.service.TextService;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The executed half of the {@link MaintenanceTaskScheduler} invariants documented as
 * {@code INV-POOL-1..4} in its JavaDoc (REQ-01).
 *
 * <p>Two ways of looking at the same pool, neither of which the existing twelve scheduling test
 * classes covered:</p>
 * <ul>
 *   <li><strong>Under load ({@code INV-POOL-1}).</strong> Six submissions on a two-lane pool: at
 *       most {@code poolSize()} lanes ever run at once, so {@code activeCount() <= poolSize()} on
 *       every observation, while the three buckets ({@code activeCount + queueDepth +
 *       completedTaskCount}) never exceed the number of admitted submissions.</li>
 *   <li><strong>Under refusal ({@code INV-POOL-2}, {@code INV-POOL-3}, {@code INV-POOL-4}).</strong>
 *       The {@code DelayedWorkQueue} is unbounded, so the only refusal this pool can produce is a
 *       shut-down pool (plan A-2). Each refusal is journalled exactly once as
 *       {@code MAINTENANCE_SCHEDULER_REJECT}, the submitter still sees the untouched {@code 429
 *       RESOURCE_EXHAUSTED} on the same {@code requestId}, a failing journal seam cannot change that
 *       answer, and a refusal is counted in none of the three buckets.</li>
 * </ul>
 *
 * <p>The refusal half runs in the same {@code @WebMvcTest} slice as
 * {@code MaintenanceSchedulerRejectionAuditTest} — real {@link MaintenanceSchedulingConfig}
 * scheduler, real {@link AuditJournalService}, real {@link GlobalExceptionHandler} — so the journal
 * entry and the HTTP answer are observed together rather than inferred.</p>
 */
@WebMvcTest(AuditController.class)
@Import({MaintenanceSchedulerPoolInvariantTest.SliceConfig.class, MaintenanceSchedulingConfig.class,
        AuditJournalService.class, AuditedOperations.class, AuditReplayService.class,
        CryptoService.class, DateTimeService.class, JsonService.class, TextService.class, ResilienceConfig.class,
        GlobalExceptionHandler.class})
@TestPropertySource(properties = {"utiltools.audit.max-entries=200", "utiltools.audit.max-replay-bytes=65536"})
class MaintenanceSchedulerPoolInvariantTest {

    /** The five payload-free scalars a rejection entry may carry ({@code INV-POOL-2}). */
    private static final Set<String> SNAPSHOT_FIELDS = Set.of("taskType", "poolSize", "activeCount",
            "queueDepth", "shuttingDown");

    /** Two lanes: enough to observe queueing without depending on the host's parallelism. */
    private static final int POOL_SIZE = 2;

    @TestConfiguration
    static class SliceConfig {

        @Bean
        Clock auditClock() {
            return Clock.systemUTC();
        }

        /** Test-only submitter: one {@code execute} on the shared pool, like a scheduled pass. */
        @Bean
        ProbeController poolProbeController(MaintenanceTaskScheduler scheduler) {
            return new ProbeController(scheduler);
        }
    }

    @RestController
    static class ProbeController {

        private final MaintenanceTaskScheduler scheduler;

        ProbeController(MaintenanceTaskScheduler scheduler) {
            this.scheduler = scheduler;
        }

        @GetMapping("/api/v1/test/maintenance/probe-pool-reject")
        String submit() {
            scheduler.getScheduledThreadPoolExecutor().execute(() -> {
                // never runs: the pool refuses while shut down
            });
            return "accepted";
        }
    }

    @Autowired
    private MockMvc mockMvc;

    /** The slice's single shared pool; the refusal tests shut it down (plan A-2). */
    @Autowired
    private MaintenanceTaskScheduler sharedScheduler;

    @Autowired
    private AuditJournalService journal;

    /** Every latch is released by {@link #tearDown()} so a failing assertion cannot leak a thread. */
    private final List<CountDownLatch> latches = new CopyOnWriteArrayList<>();
    private final List<MaintenanceTaskScheduler> ownedSchedulers = new CopyOnWriteArrayList<>();

    @AfterEach
    void tearDown() {
        for (CountDownLatch latch : latches) {
            latch.countDown();
        }
        for (MaintenanceTaskScheduler scheduler : ownedSchedulers) {
            scheduler.shutdown();
        }
        ownedSchedulers.clear();
    }

    @Test
    @DisplayName("INV-POOL-1: no more than poolSize lanes run at once and no bucket outgrows the submissions")
    void shouldKeepActiveCountAtOrBelowPoolSizeWhileLanesAreSaturated() {
        MaintenanceTaskScheduler scheduler = newScheduler(properties(POOL_SIZE));
        int submissions = 6;

        for (int i = 0; i < submissions; i++) {
            CountDownLatch latch = latch();
            scheduler.getScheduledThreadPoolExecutor().execute(() -> awaitQuietly(latch));
        }

        // Saturated: two lanes busy, the remaining four parked on the unbounded delayed queue.
        awaitTrue(() -> scheduler.activeCount() == POOL_SIZE
                        && scheduler.queueDepth() == submissions - POOL_SIZE,
                "both lanes started and the other four submissions parked");
        assertThat(scheduler.activeCount())
                .as("INV-POOL-1: a lane budget, never more lanes than poolSize()")
                .isEqualTo(POOL_SIZE);
        assertThat(scheduler.activeCount()).isLessThanOrEqualTo(scheduler.poolSize());
        assertThat(scheduler.completedTaskCount()).isZero();
        assertThat(scheduler.rejectionCount())
                .as("INV-POOL-2: nothing was refused, the queue absorbed the overflow")
                .isZero();
        assertThat(inFlight(scheduler))
                .as("INV-POOL-1: active + queued + completed never exceeds the admitted submissions")
                .isEqualTo(submissions)
                .isLessThanOrEqualTo(submissions);

        // Releasing one lane hands it to a queued task: still two lanes, still six accounted for.
        latches.get(0).countDown();
        awaitTrue(() -> scheduler.completedTaskCount() == 1L, "the first lane hand-off completed");
        assertThat(scheduler.activeCount()).isLessThanOrEqualTo(POOL_SIZE);
        assertThat(inFlight(scheduler)).isEqualTo(submissions);

        for (CountDownLatch latch : latches) {
            latch.countDown();
        }
        awaitTrue(() -> scheduler.completedTaskCount() == submissions,
                "all six submissions completed");
        assertThat(scheduler.activeCount()).isZero();
        assertThat(scheduler.queueDepth()).isZero();
        assertThat(inFlight(scheduler))
                .as("the buckets balance once the queue drained")
                .isEqualTo(submissions);
    }

    @Test
    @DisplayName("INV-POOL-2: a refusal is journalled once and answers 429 RESOURCE_EXHAUSTED on the same requestId")
    void shouldRefuseOverflowOnceJournalTheSame429AndTheSameRequestId() throws Exception {
        String requestId = "sched-pool-invariant-02";
        long inFlightBefore = inFlight(sharedScheduler);
        sharedScheduler.getScheduledThreadPoolExecutor().shutdown();
        int entriesBefore = rejectEntries().size();

        mockMvc.perform(get("/api/v1/test/maintenance/probe-pool-reject")
                        .header("X-Request-Id", requestId))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("RESOURCE_EXHAUSTED"))
                .andExpect(jsonPath("$.requestId").value(requestId));

        // Exactly one entry, and it is the caller's own correlation id (INV-POOL-2, INV-POOL-3).
        assertThat(rejectEntries()).hasSize(entriesBefore + 1);
        AuditEntry entry = journalEntryFor(requestId);
        assertThat(entry.operation()).isEqualTo(OperationType.MAINTENANCE_SCHEDULER_REJECT);
        assertThat(entry.state()).isEqualTo(JournalState.SUCCEEDED);
        assertThat(entry.requestId()).isEqualTo(requestId);
        assertThat(sharedScheduler.rejectionCount()).isEqualTo(1L);

        // The journalled payload is the bounded snapshot, never the task body.
        JsonNode stored = entry.request();
        assertThat(fieldNames(stored)).containsExactlyInAnyOrderElementsOf(SNAPSHOT_FIELDS);
        assertThat(stored.get("shuttingDown").asBoolean())
                .as("a shut-down pool is the only refusal this queue can produce")
                .isTrue();
        assertThat(stored.get("taskType").asText()).isNotBlank();

        // A refusal is counted in none of the three buckets (INV-POOL-2): it adds nothing, so the
        // only movement a live pool may show afterwards is its already-admitted work draining.
        assertThat(inFlight(sharedScheduler)).isLessThanOrEqualTo(inFlightBefore);
        assertThat(sharedScheduler.rejectionCount()).isEqualTo(1L);
    }

    @Test
    @DisplayName("INV-POOL-3: a journal seam that throws cannot change the caller's refusal")
    void shouldNeverLetARecorderFailureChangeTheCallersRefusal() {
        AtomicInteger recorded = new AtomicInteger();
        MaintenanceTaskScheduler scheduler = newScheduler(properties(POOL_SIZE), rejection -> {
            recorded.incrementAndGet();
            throw new NoClassDefFoundError("audit journal unavailable");
        });
        scheduler.getScheduledThreadPoolExecutor().shutdown();

        // Raw executor path: the caller still sees the untouched rejection.
        assertThatThrownBy(() -> scheduler.getScheduledThreadPoolExecutor().execute(() -> {
        }))
                .isInstanceOf(RejectedExecutionException.class)
                .hasMessageContaining("rejected");
        assertThat(scheduler.rejectionCount())
                .as("DOD-06: one thrown recorder, one journalled rejection, counter == 1")
                .isEqualTo(1L);

        // Spring-facing path: TaskRejectedException is a RejectedExecutionException, so a caller
        // that only knows the JDK type is never surprised by the journalling failure.
        assertThatThrownBy(() -> scheduler.execute(() -> {
        }))
                .isInstanceOf(RejectedExecutionException.class);

        assertThat(recorded)
                .as("the handler still attempted both journalling calls")
                .hasValue(2);
        assertThat(scheduler.rejectionCount())
                .as("two refusals, exactly one journalled rejection each (DOD-06)")
                .isEqualTo(2L);
        assertThat(scheduler.getScheduledThreadPoolExecutor().getQueue()).isEmpty();
        assertThat(inFlight(scheduler))
                .as("INV-POOL-4: a refused submission never enters a bucket")
                .isZero();
    }

    @Test
    @DisplayName("INV-POOL-4: refusals are counted in no bucket while the accepted tasks still are")
    void shouldNotCountRefusalsInCounterConservation() {
        MaintenanceTaskScheduler scheduler = newScheduler(properties(1));
        int refusals = 3;

        // One accepted task so the completed bucket is non-zero and can be shown to be untouched.
        CountDownLatch latch = latch();
        scheduler.getScheduledThreadPoolExecutor().execute(() -> awaitQuietly(latch));
        latch.countDown();
        awaitTrue(() -> scheduler.completedTaskCount() == 1L, "the accepted task completed");
        long completedBefore = scheduler.completedTaskCount();

        scheduler.getScheduledThreadPoolExecutor().shutdown();
        List<RejectedExecutionException> refused = new ArrayList<>();
        for (int i = 0; i < refusals; i++) {
            try {
                scheduler.getScheduledThreadPoolExecutor().execute(() -> {
                });
                throw new AssertionError("submission #" + refused.size() + " was accepted after shutdown");
            } catch (RejectedExecutionException expected) {
                refused.add(expected);
            }
        }

        assertThat(refused).hasSize(refusals);
        assertThat(scheduler.rejectionCount()).isEqualTo(refusals);
        assertThat(scheduler.completedTaskCount())
                .as("a refusal is recorded in rejectionCount() only")
                .isEqualTo(completedBefore);
        assertThat(scheduler.activeCount()).isZero();
        assertThat(scheduler.queueDepth()).isZero();
        assertThat(inFlight(scheduler)).isEqualTo(completedBefore);
    }

    /** The three counters {@code INV-POOL-1} and {@code INV-POOL-4} relate. */
    private static long inFlight(MaintenanceTaskScheduler scheduler) {
        return (long) scheduler.activeCount() + scheduler.queueDepth() + scheduler.completedTaskCount();
    }

    private MaintenanceSchedulingProperties properties(int poolSize) {
        return new MaintenanceSchedulingProperties(poolSize, "maintenance-", 5, 5, 1, 60_000L, 10_000L, 120L);
    }

    private MaintenanceTaskScheduler newScheduler(MaintenanceSchedulingProperties properties) {
        return track(new MaintenanceTaskScheduler(properties));
    }

    private MaintenanceTaskScheduler newScheduler(MaintenanceSchedulingProperties properties,
            MaintenanceRejectionRecorder recorder) {
        return track(new MaintenanceTaskScheduler(properties, recorder));
    }

    private MaintenanceTaskScheduler track(MaintenanceTaskScheduler scheduler) {
        scheduler.initialize();
        ownedSchedulers.add(scheduler);
        return scheduler;
    }

    private List<AuditEntry> rejectEntries() {
        return journal.list(journal.maxEntries(), null, OperationType.MAINTENANCE_SCHEDULER_REJECT);
    }

    private AuditEntry journalEntryFor(String requestId) {
        return rejectEntries().stream()
                .filter(entry -> requestId.equals(entry.requestId()))
                .findFirst()
                .orElseThrow(() -> new AssertionError(
                        "no MAINTENANCE_SCHEDULER_REJECT entry for requestId " + requestId));
    }

    /** The JSON field names actually stored on a node, in document order. */
    private static Set<String> fieldNames(JsonNode node) {
        Set<String> names = new LinkedHashSet<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }

    private CountDownLatch latch() {
        CountDownLatch latch = new CountDownLatch(1);
        latches.add(latch);
        return latch;
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static void awaitTrue(BooleanSupplier condition, String what) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(10L);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError("interrupted while waiting for " + what, interrupted);
            }
        }
        throw new AssertionError("timed out waiting until " + what);
    }
}
