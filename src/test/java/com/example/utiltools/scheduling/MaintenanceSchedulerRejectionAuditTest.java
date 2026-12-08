package com.example.utiltools.scheduling;

import com.example.utiltools.audit.controller.AuditController;
import com.example.utiltools.audit.model.AuditEntry;
import com.example.utiltools.audit.model.JournalState;
import com.example.utiltools.audit.model.OperationType;
import com.example.utiltools.audit.service.AuditJournalService;
import com.example.utiltools.audit.service.AuditReplayService;
import com.example.utiltools.audit.service.AuditedOperations;
import com.example.utiltools.common.GlobalExceptionHandler;
import com.example.utiltools.common.ReplayConflictException;
import com.example.utiltools.crypto.service.CryptoService;
import com.example.utiltools.datetime.service.DateTimeService;
import com.example.utiltools.json.service.JsonService;
import com.example.utiltools.resilience.ResilienceConfig;
import com.example.utiltools.text.service.TextService;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.RejectedExecutionException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * UTILTOOLS-198: a refused maintenance submission is journaled, and the submitter still sees the
 * refusal (REQ-01, REQ-02).
 *
 * <p>The slice wires the real {@link MaintenanceSchedulingConfig} scheduler next to the real audit
 * journal and the real {@link GlobalExceptionHandler}, so the two halves of the contract meet: the
 * handler writes one {@code MAINTENANCE_SCHEDULER_REJECT} entry on the submitting thread (DOD-02,
 * DOD-05, DOD-10) and the shared exception handler answers the submitter with the untouched
 * 429 {@code RESOURCE_EXHAUSTED} (DOD-02). Overflow is reached by shutting the pool down — the
 * {@code DelayedWorkQueue} is unbounded, so a shut-down pool is the only way this pool refuses
 * (plan A-2). The entry is refused by replay, which keeps the journal payload-free (DOD-08).</p>
 */
@WebMvcTest(AuditController.class)
@Import({MaintenanceSchedulerRejectionAuditTest.SliceConfig.class, MaintenanceSchedulingConfig.class,
        AuditJournalService.class, AuditedOperations.class, AuditReplayService.class,
        CryptoService.class, DateTimeService.class, JsonService.class, TextService.class, ResilienceConfig.class,
        GlobalExceptionHandler.class})
@TestPropertySource(properties = {"utiltools.audit.max-entries=200", "utiltools.audit.max-replay-bytes=65536"})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class MaintenanceSchedulerRejectionAuditTest {

    /** The five payload-free scalars a rejection entry may carry (DOD-10). */
    private static final Set<String> SNAPSHOT_FIELDS = Set.of("taskType", "poolSize", "activeCount",
            "queueDepth", "shuttingDown");

    @TestConfiguration
    static class SliceConfig {

        @Bean
        Clock auditClock() {
            return Clock.systemUTC();
        }

        /** Test-only submitter: one {@code execute} on the shared pool, like a scheduled pass. */
        @Bean
        ProbeController probeController(MaintenanceTaskScheduler scheduler) {
            return new ProbeController(scheduler);
        }
    }

    @RestController
    static class ProbeController {

        private final MaintenanceTaskScheduler scheduler;

        ProbeController(MaintenanceTaskScheduler scheduler) {
            this.scheduler = scheduler;
        }

        @GetMapping("/api/v1/test/maintenance/probe-reject")
        String submit() {
            scheduler.getScheduledThreadPoolExecutor().execute(() -> {
                // never runs: the pool refuses while shut down
            });
            return "accepted";
        }
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private MaintenanceTaskScheduler scheduler;

    @Autowired
    private AuditJournalService journal;

    @Autowired
    private AuditReplayService replayService;

    @Autowired
    private AuditedOperations auditedOperations;

    @BeforeEach
    void saturatePool() {
        // The single shared pool, shut down once: every later submission is refused (plan A-2).
        if (!scheduler.getScheduledThreadPoolExecutor().isShutdown()) {
            scheduler.getScheduledThreadPoolExecutor().shutdown();
        }
    }

    @Test
    @DisplayName("a refused submission is journalled and answers 429 RESOURCE_EXHAUSTED (DOD-02)")
    void rejectedSubmissionAnswers429AndJournalsRejection() throws Exception {
        String requestId = "sched-reject-02";

        mockMvc.perform(get("/api/v1/test/maintenance/probe-reject").header("X-Request-Id", requestId))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("RESOURCE_EXHAUSTED"))
                .andExpect(jsonPath("$.requestId").value(requestId));

        AuditEntry entry = journalEntryFor(requestId);
        assertThat(entry.operation()).isEqualTo(OperationType.MAINTENANCE_SCHEDULER_REJECT);
        assertThat(entry.state()).isEqualTo(JournalState.SUCCEEDED);
        assertThat(entry.requestId()).isEqualTo(requestId);
        assertThat(entry.errorCode()).isNull();

        // The operator-visible read path the DoD names.
        mockMvc.perform(get("/api/v1/utils/audit/entries")
                        .param("operation", "MAINTENANCE_SCHEDULER_REJECT"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].requestId").value(requestId));
    }

    @Test
    @DisplayName("every refusal is one entry: no silent loss, no duplicates (DOD-05)")
    void everyRejectionIsJournalledOnce() {
        int refusals = 5;
        long entriesBefore = rejectEntries().size();
        long countBefore = scheduler.rejectionCount();

        List<RejectedExecutionException> thrown = new ArrayList<>();
        for (int i = 0; i < refusals; i++) {
            try {
                scheduler.getScheduledThreadPoolExecutor().execute(() -> {
                });
                throw new AssertionError("submission #" + thrown.size() + " was accepted after shutdown");
            } catch (RejectedExecutionException expected) {
                thrown.add(expected);
            }
        }

        assertThat(thrown).hasSize(refusals);
        assertThat(scheduler.rejectionCount() - countBefore).isEqualTo(refusals);
        List<AuditEntry> entries = rejectEntries();
        assertThat(entries).hasSize((int) entriesBefore + refusals);
        assertThat(entries).allSatisfy(entry -> {
            assertThat(entry.state()).isEqualTo(JournalState.SUCCEEDED);
            assertThat(entry.replay()).isNull();
            assertThat(entry.request()).isNotNull();
            assertThat(fieldNames(entry.request())).containsExactlyInAnyOrderElementsOf(SNAPSHOT_FIELDS);
        });
    }

    @Test
    @DisplayName("the rejection entry stores only the five bounded scalars, never a payload (DOD-10)")
    void rejectionEntryIsPayloadFree() throws Exception {
        String requestId = "sched-reject-10";

        mockMvc.perform(get("/api/v1/test/maintenance/probe-reject").header("X-Request-Id", requestId))
                .andExpect(status().isTooManyRequests());

        AuditEntry entry = journalEntryFor(requestId);
        JsonNode request = entry.request();
        assertThat(fieldNames(request)).containsExactlyInAnyOrderElementsOf(SNAPSHOT_FIELDS);
        assertThat(request.get("taskType").asText()).isNotBlank();
        assertThat(request.get("poolSize").asInt()).isEqualTo(8);
        assertThat(request.get("shuttingDown").asBoolean()).isTrue();
        assertThat(request.get("queueDepth").asInt()).isNotNegative();
        assertThat(request.get("activeCount").asInt()).isNotNegative();
        // The stored result is the same bounded snapshot, so no task body is ever journalled.
        assertThat(fieldNames(entry.result())).containsExactlyInAnyOrderElementsOf(SNAPSHOT_FIELDS);
    }

    @Test
    @DisplayName("a rejection entry is refused by claim and by replay, keeping the journal payload-free (DOD-08)")
    void rejectionEntryIsNotReplayable() throws Exception {
        String requestId = "sched-reject-08";
        mockMvc.perform(get("/api/v1/test/maintenance/probe-reject").header("X-Request-Id", requestId))
                .andExpect(status().isTooManyRequests());
        AuditEntry entry = journalEntryFor(requestId);

        assertThatThrownBy(() -> journal.claimReplay(entry.id()))
                .isInstanceOf(ReplayConflictException.class)
                .hasMessageContaining("non-deterministic");
        assertThatThrownBy(() -> replayService.replay(entry.id()))
                .isInstanceOf(ReplayConflictException.class);
        assertThatThrownBy(() -> auditedOperations.replayInvoke(OperationType.MAINTENANCE_SCHEDULER_REJECT,
                new MaintenanceTaskRejection("ProbeTask", 8, 0, 0, true)))
                .isInstanceOf(ReplayConflictException.class);

        // The refusal attempt left the entry itself untouched.
        AuditEntry after = journal.find(entry.id()).orElseThrow();
        assertThat(after.state()).isEqualTo(JournalState.SUCCEEDED);
        assertThat(after.replay()).isNull();
    }

    @Test
    @DisplayName("the recorded entry keeps the submitting thread's correlation id (DOD-10)")
    void entryInheritsCorrelationId() throws Exception {
        String requestId = "sched-reject-corr";

        mockMvc.perform(get("/api/v1/test/maintenance/probe-reject")
                        .header(HttpHeaders.ACCEPT, "application/json")
                        .header("X-Request-Id", requestId))
                .andExpect(status().isTooManyRequests());

        AuditEntry entry = journalEntryFor(requestId);
        assertThat(entry.requestId()).isEqualTo(requestId);
        assertThat(entry.createdAt()).isNotNull();
        assertThat(entry.completedAt()).isNotNull();
        assertThat(Duration.between(entry.createdAt(), entry.completedAt())).isGreaterThanOrEqualTo(Duration.ZERO);
    }

    /** The JSON field names actually stored on a node, in document order. */
    private static Set<String> fieldNames(JsonNode node) {
        Set<String> names = new LinkedHashSet<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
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
}
