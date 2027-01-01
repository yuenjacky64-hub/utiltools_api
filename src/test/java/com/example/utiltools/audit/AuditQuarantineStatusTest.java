package com.example.utiltools.audit;

import com.example.utiltools.audit.controller.AuditController;
import com.example.utiltools.audit.model.AuditEntry;
import com.example.utiltools.audit.model.JournalState;
import com.example.utiltools.audit.model.OperationType;
import com.example.utiltools.audit.model.ReapReason;
import com.example.utiltools.audit.model.ReplayRecord;
import com.example.utiltools.audit.model.ReplayState;
import com.example.utiltools.audit.model.ReapRecord;
import com.example.utiltools.audit.service.AuditJournalService;
import com.example.utiltools.audit.service.AuditReplayService;
import com.example.utiltools.audit.service.AuditedOperations;
import com.example.utiltools.audit.service.ReplayClaim;
import com.example.utiltools.common.GlobalExceptionHandler;
import com.example.utiltools.crypto.dto.HashRequest;
import com.example.utiltools.crypto.dto.HashResponse;
import com.example.utiltools.crypto.service.CryptoService;
import com.example.utiltools.datetime.service.DateTimeService;
import com.example.utiltools.json.service.JsonService;
import com.example.utiltools.resilience.ResilienceConfig;
import com.example.utiltools.text.service.TextService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.time.Clock;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Contracts of {@code GET /api/v1/utils/audit/quarantine-status}: it reports the configured
 * replay-lease quarantine threshold plus the journal's {@code REPLAY_LEASE_QUARANTINED} tombstone
 * count and its aggregate replay-lease expiration count, and it is a pure read — polling it never
 * rolls back a claim, fails an entry, appends a tombstone or runs a reap pass.
 */
@WebMvcTest(AuditController.class)
@Import({AuditJournalService.class, AuditedOperations.class, AuditReplayService.class,
        CryptoService.class, DateTimeService.class, JsonService.class, TextService.class,
        ResilienceConfig.class, GlobalExceptionHandler.class,
        AuditQuarantineStatusTest.MutableClockConfig.class})
@TestPropertySource(properties = {
        "utiltools.audit.max-entries=50",
        "utiltools.audit.max-replay-bytes=65536",
        "utiltools.audit.stale-pending-seconds=300",
        "utiltools.audit.replay-lease-seconds=30",
        // Deliberately not the property file's 3: the handler must report the injected value.
        "utiltools.audit.replay-lease-quarantine-threshold=2"})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class AuditQuarantineStatusTest {

    private static final Instant START = Instant.parse("2026-01-01T00:00:00Z");
    private static final MutableAuditClock CLOCK = new MutableAuditClock(START);
    private static final long LEASE_SECONDS = 30L;
    /** Wait past the first bounded-retry backoff seat so a rolled-back claim is due again. */
    private static final long RETRY_BACKOFF_WAIT_SECONDS = 2L;
    private static final String PATH = "/api/v1/utils/audit/quarantine-status";

    @TestConfiguration
    static class MutableClockConfig {
        @Bean
        Clock auditClock() {
            return CLOCK;
        }
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private AuditJournalService journal;

    @Autowired
    private ObjectMapper objectMapper;

    @BeforeEach
    void resetClock() {
        CLOCK.advanceSeconds(0L);
    }

    private static HashRequest hashRequest() {
        return new HashRequest("SHA-256", "Hello World", null);
    }

    private static HashResponse hashResponse() {
        return new HashResponse("SHA-256", "abc123", false);
    }

    /** A SUCCEEDED entry whose stored result is the real hash, so its replay settles VERIFIED. */
    private AuditEntry replayableEntry(String requestId) {
        AuditEntry entry = journal.begin(OperationType.CRYPTO_HASH, hashRequest(), requestId);
        journal.succeed(entry.id(), new CryptoService().hash(hashRequest()));
        return entry;
    }

    /** Claims the entry's replay, advances the lease past expiry and runs one reap pass. */
    private void expireOneClaim(String id) {
        ReplayClaim claim = journal.claimReplay(id);
        assertThat(claim).isNotNull();
        CLOCK.advanceSeconds(LEASE_SECONDS + 1L);
        journal.reap();
        // The rollback schedules a bounded retry: wait out the first backoff seat (1s base)
        // before the next claim, otherwise the admission gate refuses it.
        CLOCK.advanceSeconds(RETRY_BACKOFF_WAIT_SECONDS);
    }

    /** A SUCCEEDED entry whose replay state is {@code VERIFIED}. */
    private String verifiedEntry() {
        AuditEntry entry = journal.begin(OperationType.CRYPTO_HASH, hashRequest(), "req-verified01");
        journal.succeed(entry.id(), hashResponse());
        ReplayClaim claim = journal.claimReplay(entry.id());
        journal.completeReplay(entry.id(), claim.ownerToken(), ReplayState.VERIFIED, "ok");
        return entry.id();
    }

    @Test
    @DisplayName("GET /api/v1/utils/audit/quarantine-status - returns threshold, quarantine and expiration counts")
    void returnsThresholdQuarantinedAndExpirationCounts() throws Exception {
        mockMvc.perform(get(PATH))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.timestamp").isNotEmpty())
                .andExpect(jsonPath("$.data.threshold").value(2))
                .andExpect(jsonPath("$.data.quarantinedCount").value(0))
                .andExpect(jsonPath("$.data.totalExpirationCount").value(0));
    }

    @Test
    @DisplayName("GET /api/v1/utils/audit/quarantine-status - counts QUARANTINED among mixed entry states")
    void countsMixedEntryStates() throws Exception {
        // PENDING: begun and left open.
        journal.begin(OperationType.CRYPTO_HASH, hashRequest(), "req-pending0001");
        // FAILED: begun and failed.
        AuditEntry failed = journal.begin(OperationType.CRYPTO_HASH, hashRequest(), "req-failed0001");
        journal.fail(failed.id(), "BAD_REQUEST");
        // VERIFIED: SUCCEEDED entry whose replay state is VERIFIED — contributes 0 expirations.
        verifiedEntry();
        // QUARANTINED: threshold (2) expired claims on one entry; the second rolls back and fails it.
        AuditEntry doomed = journal.begin(OperationType.CRYPTO_HASH, hashRequest(), "req-doomed0001");
        journal.succeed(doomed.id(), hashResponse());
        expireOneClaim(doomed.id());
        expireOneClaim(doomed.id());

        mockMvc.perform(get(PATH))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.threshold").value(2))
                .andExpect(jsonPath("$.data.quarantinedCount").value(1))
                .andExpect(jsonPath("$.data.totalExpirationCount").value(2));

        // Quarantined entry is terminal FAILED with its single REPLAY_LEASE_QUARANTINED tombstone.
        // reapLog is newest-first: the quarantine tombstone precedes the earlier expiry one.
        List<ReapRecord> tombstones = journal.reapLog(50);
        assertThat(tombstones).hasSize(2);
        assertThat(tombstones.get(0).reason()).isEqualTo(ReapReason.REPLAY_LEASE_QUARANTINED);
        assertThat(tombstones.get(1).reason()).isEqualTo(ReapReason.REPLAY_LEASE_EXPIRED);

        // INV-QS-4 bounds hold: counters never exceed maxEntries / maxEntries*threshold.
        JsonNode data = data(mockMvc.perform(get(PATH)).andReturn());
        assertThat(data.get("quarantinedCount").asInt()).isBetween(0, 50);
        assertThat(data.get("totalExpirationCount").asInt()).isBetween(0, 50 * 2);
    }

    @Test
    @DisplayName("GET /api/v1/utils/audit/quarantine-status - repeated calls are side-effect free")
    void repeatedCallsReturnIdenticalCountsWithoutSideEffects() throws Exception {
        journal.begin(OperationType.CRYPTO_HASH, hashRequest(), "req-pending0002");
        AuditEntry doomed = journal.begin(OperationType.CRYPTO_HASH, hashRequest(), "req-doomed0002");
        journal.succeed(doomed.id(), hashResponse());
        expireOneClaim(doomed.id());
        expireOneClaim(doomed.id());

        int sizeBefore = journal.size();
        int tombstonesBefore = journal.reapLog(50).size();

        JsonNode first = data(mockMvc.perform(get(PATH)).andReturn());
        JsonNode second = data(mockMvc.perform(get(PATH)).andReturn());

        assertThat(second).isEqualTo(first);
        assertThat(journal.size()).isEqualTo(sizeBefore);
        assertThat(journal.reapLog(50).size()).isEqualTo(tombstonesBefore);
        // A reap pass would have failed the open PENDING entry; it is still PENDING, so none ran.
        assertThat(journal.size()).isEqualTo(sizeBefore);
        assertThat(journal.list(50, JournalState.PENDING)).hasSize(1);
    }

    @Test
    @DisplayName("GET /api/v1/utils/audit/quarantine-status - reports the injected threshold")
    void injectsConfiguredQuarantineThreshold() throws Exception {
        assertThat(journal.replayLeaseQuarantineThreshold()).isEqualTo(2);
        mockMvc.perform(get(PATH))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.threshold").value(2));
    }

    /**
     * Saturates the journal (max-entries=50) with protected records so admission is refused:
     * one REPLAY_LEASE_QUARANTINED entry first (its two expiries use the injected threshold of 2),
     * then forty-nine entries each holding a live IN_PROGRESS replay claim.
     */
    private void saturateWithProtectedRecords() {
        AuditEntry doomed = journal.begin(OperationType.CRYPTO_HASH, hashRequest(), "req-doomed0003");
        assertThat(doomed).isNotNull();
        journal.succeed(doomed.id(), hashResponse());
        expireOneClaim(doomed.id());
        expireOneClaim(doomed.id());

        for (int i = 0; i < 49; i++) {
            AuditEntry entry = journal.begin(OperationType.CRYPTO_HASH, hashRequest(),
                    "req-protected" + i);
            assertThat(entry).isNotNull();
            journal.succeed(entry.id(), hashResponse());
            journal.claimReplay(entry.id());
        }
        assertThat(journal.size()).isEqualTo(50);
    }

    @Test
    @DisplayName("GET /api/v1/utils/audit/quarantine-status - reports protectedCount and capacityRefusals alongside the existing counters")
    void shouldReportProtectedCountAndCapacityRefusalsAlongsideTheExistingCounters() throws Exception {
        saturateWithProtectedRecords();

        // Every retained record is protected, so admission is refused, never evicted.
        assertThat(journal.begin(OperationType.CRYPTO_HASH, hashRequest(), "req-refused0001")).isNull();
        assertThat(journal.tryBegin(OperationType.CRYPTO_HASH, hashRequest(), "req-refused0002"))
                .isEmpty();
        assertThat(journal.size()).isEqualTo(50);

        mockMvc.perform(get(PATH))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.threshold").value(2))
                .andExpect(jsonPath("$.data.quarantinedCount").value(1))
                .andExpect(jsonPath("$.data.totalExpirationCount").value(2))
                .andExpect(jsonPath("$.data.protectedCount").value(50))
                .andExpect(jsonPath("$.data.capacityRefusals").value(2));
    }

    @Test
    @DisplayName("GET /api/v1/utils/audit/quarantine-status - polling under capacity pressure mutates nothing")
    void shouldKeepTheStatusRouteSideEffectFreeWhileReportingCapacityPressure() throws Exception {
        saturateWithProtectedRecords();
        assertThat(journal.tryBegin(OperationType.CRYPTO_HASH, hashRequest(), "req-refused0003"))
                .isEmpty();

        // Every live claim's lease lapses, so a reap pass would roll the claims back and append
        // tombstones — the status route must leave them all untouched.
        AuditEntry lapsing = journal.list(50, JournalState.SUCCEEDED).get(0);
        CLOCK.advanceSeconds(LEASE_SECONDS + 1L);
        ReplayRecord lapsingBefore = journal.find(lapsing.id()).orElseThrow().replay();
        assertThat(lapsingBefore.state()).isEqualTo(ReplayState.IN_PROGRESS);
        assertThat(lapsingBefore.leaseExpiresAt()).isNotNull();

        int sizeBefore = journal.size();
        int reapLogBefore = journal.reapLog(50).size();
        int resetLogBefore = journal.resetLog(50).size();
        int abortLogBefore = journal.abortLog(50).size();

        JsonNode first = data(mockMvc.perform(get(PATH)).andReturn());
        JsonNode second = data(mockMvc.perform(get(PATH)).andReturn());
        JsonNode third = data(mockMvc.perform(get(PATH)).andReturn());

        assertThat(second).isEqualTo(first);
        assertThat(third).isEqualTo(first);
        assertThat(first.get("protectedCount").asInt()).isEqualTo(50);
        assertThat(first.get("capacityRefusals").asInt()).isEqualTo(1);

        // Nothing moved: counters, entry count and every log are byte-identical, and the lapsed
        // claim is still IN_PROGRESS — a reap pass never ran.
        assertThat(journal.size()).isEqualTo(sizeBefore);
        assertThat(journal.reapLog(50)).hasSize(reapLogBefore);
        assertThat(journal.resetLog(50)).hasSize(resetLogBefore);
        assertThat(journal.abortLog(50)).hasSize(abortLogBefore);
        assertThat(journal.find(lapsing.id()).orElseThrow().replay()).isEqualTo(lapsingBefore);
    }

    @Test
    @DisplayName("POST /api/v1/utils/audit/entries/{id}/replay - 409 when quarantined, VERIFIED while in lease")
    void replayReturns409WhenQuarantinedAndOutcomeWithinLease() throws Exception {
        String replayPath = "/api/v1/utils/audit/entries/{id}/replay";

        // An active entry with no live claim replays to VERIFIED straight away.
        AuditEntry healthy = replayableEntry("req-replaypath1");
        mockMvc.perform(post(replayPath, healthy.id()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.state").value("SUCCEEDED"))
                .andExpect(jsonPath("$.data.replay.state").value("VERIFIED"));

        // A quarantined entry is permanently ineligible: 409 REPLAY_CONFLICT, no state rewrite.
        AuditEntry doomed = journal.begin(OperationType.CRYPTO_HASH, hashRequest(), "req-replaypath2");
        journal.succeed(doomed.id(), hashResponse());
        expireOneClaim(doomed.id());
        expireOneClaim(doomed.id());
        AuditEntry quarantinedEntry = journal.find(doomed.id()).orElseThrow();
        assertThat(quarantinedEntry.state()).isEqualTo(JournalState.FAILED);
        assertThat(quarantinedEntry.errorCode()).isEqualTo(ReapReason.REPLAY_LEASE_QUARANTINED.name());

        mockMvc.perform(post(replayPath, doomed.id()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("REPLAY_CONFLICT"));

        // The refused replay mutated nothing: same state, error code, tombstone count.
        assertThat(journal.find(doomed.id()).orElseThrow()).isEqualTo(quarantinedEntry);
        assertThat(journal.reapLog(50)).hasSize(2);
    }

    @Test
    @DisplayName("POST /api/v1/utils/audit/entries/{id}/replay - retries are admitted only after the backoff seat")
    void quarantinesAfterBoundedRetriesAndRefusesLaterReplays() throws Exception {
        String replayPath = "/api/v1/utils/audit/entries/{id}/replay";
        AuditEntry entry = replayableEntry("req-replaypath3");

        // Claim 1 lapses: the rollback publishes a bounded-retry deadline one base seat ahead.
        journal.claimReplay(entry.id());
        CLOCK.advanceSeconds(LEASE_SECONDS + 1L);
        assertThat(journal.reap()).isEqualTo(1);
        ReplayRecord rolledBack = journal.find(entry.id()).orElseThrow().replay();
        assertThat(rolledBack.nextRetryAt()).isNotNull();
        assertThat(java.time.Duration.between(rolledBack.replayedAt(), rolledBack.nextRetryAt()))
                .isEqualTo(java.time.Duration.ofMillis(1000L));
        assertThat(journal.find(entry.id()).orElseThrow().state()).isEqualTo(JournalState.SUCCEEDED);

        // During the backoff seat the endpoint refuses with 409 and touches nothing.
        AuditEntry gated = journal.find(entry.id()).orElseThrow();
        mockMvc.perform(post(replayPath, entry.id()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("REPLAY_CONFLICT"));
        assertThat(journal.find(entry.id()).orElseThrow()).isEqualTo(gated);

        // Once the seat passes the retry is admitted and the endpoint replays the entry.
        CLOCK.advanceSeconds(1L);
        mockMvc.perform(post(replayPath, entry.id()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.replay.state").value("VERIFIED"));

        // The quarantine threshold (2) is reached on the next lapse: the entry fails for good,
        // with exactly one REPLAY_LEASE_QUARANTINED tombstone and no further reap work.
        journal.claimReplay(entry.id());
        CLOCK.advanceSeconds(LEASE_SECONDS + 1L);
        assertThat(journal.reap()).isEqualTo(1);
        AuditEntry quarantined = journal.find(entry.id()).orElseThrow();
        assertThat(quarantined.state()).isEqualTo(JournalState.FAILED);
        assertThat(quarantined.errorCode()).isEqualTo(ReapReason.REPLAY_LEASE_QUARANTINED.name());
        assertThat(quarantined.completedAt()).isNotNull();
        assertThat(journal.reapLog(50)).hasSize(2);
        assertThat(journal.reapLog(50).get(0).reason()).isEqualTo(ReapReason.REPLAY_LEASE_QUARANTINED);
        assertThat(journal.reap()).isZero();

        // DOD-07(f): every later replay is refused with 409 REPLAY_CONFLICT and mutates nothing.
        mockMvc.perform(post(replayPath, entry.id()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("REPLAY_CONFLICT"))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString(
                        "REPLAY_LEASE_QUARANTINED")));
        CLOCK.advanceSeconds(RETRY_BACKOFF_WAIT_SECONDS);
        mockMvc.perform(post(replayPath, entry.id()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("REPLAY_CONFLICT"));
        assertThat(journal.find(entry.id()).orElseThrow()).isEqualTo(quarantined);
        assertThat(journal.reapLog(50)).hasSize(2);
    }

    private JsonNode data(MvcResult result) throws Exception {
        JsonNode body = objectMapper.readTree(result.getResponse().getContentAsString());
        assertThat(body.get("success").asBoolean()).isTrue();
        return body.get("data");
    }
}
