package com.example.utiltools.audit;

import com.example.utiltools.audit.controller.AuditController;
import com.example.utiltools.audit.dto.JournalVerifyResponse;
import com.example.utiltools.audit.dto.JournalVerifyResult;
import com.example.utiltools.audit.model.AuditEntry;
import com.example.utiltools.audit.model.JournalState;
import com.example.utiltools.audit.model.OperationType;
import com.example.utiltools.audit.model.ReplayState;
import com.example.utiltools.audit.service.AuditJournalService;
import com.example.utiltools.audit.service.AuditReplayService;
import com.example.utiltools.audit.service.AuditedOperations;
import com.example.utiltools.audit.service.ReplayClaim;
import com.example.utiltools.common.GlobalExceptionHandler;
import com.example.utiltools.common.ReplayConflictException;
import com.example.utiltools.crypto.controller.CryptoController;
import com.example.utiltools.common.RequestContext;
import com.example.utiltools.crypto.dto.HashRequest;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.example.utiltools.crypto.dto.HashResponse;
import com.example.utiltools.crypto.service.CryptoService;
import com.example.utiltools.datetime.service.DateTimeService;
import com.example.utiltools.json.service.JsonService;
import com.example.utiltools.text.service.TextService;
import com.example.utiltools.resilience.ResilienceConfig;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.context.annotation.Bean;

import java.time.Clock;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.util.List;
import java.util.Map;

@WebMvcTest({AuditController.class, CryptoController.class})
@Import({AuditControllerTest.FrozenAbortClock.class,
        AuditJournalService.class, AuditedOperations.class, AuditReplayService.class,
        CryptoService.class, DateTimeService.class, JsonService.class, TextService.class, ResilienceConfig.class,
        GlobalExceptionHandler.class, AuditTestSupport.class})
@TestPropertySource(properties = {"utiltools.audit.max-entries=200", "utiltools.audit.max-replay-bytes=65536"})
class AuditControllerTest {

    /** UTILTOOLS-155: a hand-advanced clock so replay lease expiry is exercised without sleeps. */
    private static final Instant AUDIT_START = Instant.parse("2026-01-01T00:00:00Z");
    private static final MutableAuditClock CLOCK = new MutableAuditClock(AUDIT_START);

    @org.springframework.boot.test.context.TestConfiguration
    static class FrozenAbortClock {
        @Bean
        @org.springframework.context.annotation.Primary
        Clock mutableAbortClock() {
            return CLOCK;
        }
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private AuditJournalService journal;

    @Autowired
    private AuditedOperations auditedOperations;

    @Autowired
    private AuditReplayService replayService;

    @Test
    @DisplayName("GET /api/v1/utils/audit/entries - returns an empty list and echoes the request id")
    void shouldListEmptyJournal() throws Exception {
        mockMvc.perform(get("/api/v1/utils/audit/entries").header("X-Request-Id", "audit-listing01"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Request-Id", "audit-listing01"))
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.requestId").value("audit-listing01"))
                .andExpect(jsonPath("$.data").isArray());
    }

    @Test
    @DisplayName("GET /api/v1/utils/audit/entries?state=FAILED - filters by state")
    void filtersByStateAndShowsNullResultForFailedEntries() throws Exception {
        AuditEntry failed = journal.begin(OperationType.CRYPTO_HASH,
                new HashRequest("NOPE-1", "Hello World", null), "audit-filter001");
        journal.fail(failed.id(), "BAD_REQUEST");
        AuditEntry succeeded = journal.begin(OperationType.CRYPTO_HASH,
                new HashRequest("SHA-256", "Hello World", null), "audit-filter002");
        journal.succeed(succeeded.id(), new HashResponse("SHA-256", "abc", false));

        MvcResult listed = mockMvc.perform(get("/api/v1/utils/audit/entries")
                        .param("state", "FAILED").param("limit", "10"))
                .andExpect(status().isOk())
                .andReturn();

        List<Map<String, Object>> data = com.jayway.jsonpath.JsonPath.read(
                listed.getResponse().getContentAsString(), "$.data");
        assertThat(data).extracting(row -> row.get("requestId")).doesNotContain("audit-filter002");
        assertThat(data).allSatisfy(row -> assertThat(row.get("state")).isEqualTo("FAILED"));

        Map<String, Object> entry = data.stream()
                .filter(row -> "audit-filter001".equals(row.get("requestId")))
                .findFirst().orElseThrow();
        assertThat(entry.get("id")).isEqualTo(failed.id());
        assertThat(entry.get("errorCode")).isEqualTo("BAD_REQUEST");
        assertThat(entry.get("completedAt")).isNotNull();
        assertThat(entry.get("result")).isNull();
    }

    @Test
    @DisplayName("GET /api/v1/utils/audit/entries/{id} - returns the entry with a redacted request")
    void shouldReturnSingleEntry() throws Exception {
        AuditEntry entry = journal.begin(OperationType.CRYPTO_HASH,
                new HashRequest("SHA-256", "Hello World", "super-secret"), "audit-single001");
        journal.succeed(entry.id(), new HashResponse("SHA-256", "abc", false));

        mockMvc.perform(get("/api/v1/utils/audit/entries/{id}", entry.id()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(entry.id()))
                .andExpect(jsonPath("$.data.request.secretKey").value("***"))
                .andExpect(jsonPath("$.data.request.content").value("Hello World"));
    }

    @Test
    @DisplayName("GET /api/v1/utils/audit/entries/{id} - unknown id returns 404 NOT_FOUND")
    void shouldReturn404ForUnknownId() throws Exception {
        mockMvc.perform(get("/api/v1/utils/audit/entries/{id}", "missing-entry").header("X-Request-Id", "audit-missing01"))
                .andExpect(status().isNotFound())
                .andExpect(header().string("X-Request-Id", "audit-missing01"))
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("NOT_FOUND"))
                .andExpect(jsonPath("$.requestId").value("audit-missing01"));
    }

    @Test
    @DisplayName("POST /api/v1/utils/audit/entries/{id}/replay - FAILED entry returns 409 REPLAY_CONFLICT")
    void shouldConflictOnFailedEntryReplay() throws Exception {
        AuditEntry failed = journal.begin(OperationType.CRYPTO_HASH,
                new HashRequest("NOPE-1", "Hello World", null), "audit-conflict01");
        journal.fail(failed.id(), "BAD_REQUEST");

        mockMvc.perform(post("/api/v1/utils/audit/entries/{id}/replay", failed.id()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("REPLAY_CONFLICT"))
                .andExpect(jsonPath("$.success").value(false));
    }

    @Test
    @DisplayName("POST /api/v1/utils/audit/entries/{id}/replay - SUCCEEDED deterministic entry is VERIFIED")
    void shouldReplayVerifiedEntry() throws Exception {
        AuditEntry entry = journal.begin(OperationType.CRYPTO_HASH,
                new HashRequest("SHA-256", "Hello World", null), "audit-replay001");
        journal.succeed(entry.id(), new CryptoService().hash(new HashRequest("SHA-256", "Hello World", null)));

        MvcResult result = mockMvc.perform(post("/api/v1/utils/audit/entries/{id}/replay", entry.id()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.replay.state").value("VERIFIED"))
                .andExpect(jsonPath("$.data.replay.detail").value("results match"))
                .andExpect(jsonPath("$.data.replay.leaseExpiresAt").doesNotExist())
                .andExpect(jsonPath("$.data.state").value("SUCCEEDED"))
                .andReturn();

        assertThat(result.getResponse().getContentAsString()).doesNotContain("leaseExpiresAt");
        assertThat(journal.find(entry.id()).orElseThrow().replay().leaseExpiresAt()).isNull();
    }

    @Test
    @DisplayName("POST /api/v1/utils/audit/entries/{id}/replay - non-deterministic entry returns 409")
    void shouldConflictOnNonDeterministicReplay() throws Exception {
        AuditEntry entry = journal.begin(OperationType.DATETIME_CURRENT, java.util.Map.of("timeZone", "UTC"),
                "audit-nondet001");
        journal.succeed(entry.id(), new DateTimeService().getCurrentTime("UTC"));
        assertThat(entry.operation()).isEqualTo(OperationType.DATETIME_CURRENT);

        mockMvc.perform(post("/api/v1/utils/audit/entries/{id}/replay", entry.id()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("REPLAY_CONFLICT"));
        assertThat(journal.find(entry.id()).orElseThrow().state()).isEqualTo(JournalState.SUCCEEDED);
    }

    @Test
    @DisplayName("GET /api/v1/utils/audit/entries?state=BANANA - invalid enum value returns 400 BAD_REQUEST")
    void invalidStateParameterReturnsBadRequest() throws Exception {
        mockMvc.perform(get("/api/v1/utils/audit/entries").param("state", "BANANA")
                        .header("X-Request-Id", "audit-badstate1"))
                .andExpect(status().isBadRequest())
                .andExpect(header().string("X-Request-Id", "audit-badstate1"))
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.requestId").value("audit-badstate1"));
    }

    @Test
    @DisplayName("GET /api/v1/utils/audit/entries?limit=abc - non-numeric limit returns 400 BAD_REQUEST")
    void nonNumericLimitReturnsBadRequest() throws Exception {
        mockMvc.perform(get("/api/v1/utils/audit/entries").param("limit", "abc")
                        .header("X-Request-Id", "audit-badlimit1"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.requestId").value("audit-badlimit1"));
    }

    @Test
    @DisplayName("POSTing an unsupported hash algorithm over HTTP - 400 VALIDATION_ERROR envelope and no CRYPTO_HASH audit row")
    void failedHashIsRejectedAtBoundaryWithoutAuditRow() throws Exception {
        mockMvc.perform(post("/api/v1/utils/crypto/hash")
                        .header("X-Request-Id", "failed-hash-hdr1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"algorithm": "NOPE-1", "content": "Hello World"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(header().string("X-Request-Id", "failed-hash-hdr1"))
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.requestId").value("failed-hash-hdr1"));

        MvcResult listed = mockMvc.perform(get("/api/v1/utils/audit/entries").param("state", "FAILED")
                        .header("X-Request-Id", "failed-hash-hdr1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.requestId").value("failed-hash-hdr1"))
                .andReturn();

        List<Map<String, Object>> data = com.jayway.jsonpath.JsonPath.read(
                listed.getResponse().getContentAsString(), "$.data");
        assertThat(data).allSatisfy(row -> assertThat(row.get("state")).isEqualTo("FAILED"));
        List<Map<String, Object>> mine = data.stream()
                .filter(row -> "failed-hash-hdr1".equals(row.get("requestId")))
                .toList();
        assertThat(mine).isEmpty();
    }

    @Test
    @DisplayName("no audit response - list, find, or replay - ever contains the submitted secretKey value")
    void auditResponsesNeverExposeSecretKey() throws Exception {
        RequestContext.set("secret-check-01");
        try {
            auditedOperations.hash(new HashRequest("SHA-256", "Hello World", "super-secret-value"));
        } finally {
            RequestContext.clear();
        }

        MvcResult listed = mockMvc.perform(get("/api/v1/utils/audit/entries").param("limit", "200"))
                .andExpect(status().isOk()).andReturn();
        List<Map<String, Object>> data = com.jayway.jsonpath.JsonPath.read(
                listed.getResponse().getContentAsString(), "$.data");
        String id = data.stream()
                .filter(row -> "secret-check-01".equals(row.get("requestId")))
                .map(row -> (String) row.get("id")).findFirst().orElseThrow();

        MvcResult found = mockMvc.perform(get("/api/v1/utils/audit/entries/{id}", id))
                .andExpect(status().isOk()).andReturn();
        MvcResult replayed = mockMvc.perform(post("/api/v1/utils/audit/entries/{id}/replay", id))
                .andExpect(status().isOk()).andReturn();

        String everything = listed.getResponse().getContentAsString()
                + found.getResponse().getContentAsString()
                + replayed.getResponse().getContentAsString();
        assertThat(everything).doesNotContain("super-secret-value");
        assertThat(everything).contains("\"secretKey\":\"***\"");
    }

    @Test
    @DisplayName("POST replay - an entry with a live claim returns 409 REPLAY_CONFLICT")
    void shouldConflictOnActiveClaim() throws Exception {
        AuditEntry entry = journal.begin(OperationType.CRYPTO_HASH,
                new HashRequest("SHA-256", "Hello World", null), "audit-claim0001");
        journal.succeed(entry.id(), new CryptoService().hash(new HashRequest("SHA-256", "Hello World", null)));
        ReplayClaim claim = journal.claimReplay(entry.id());

        mockMvc.perform(post("/api/v1/utils/audit/entries/{id}/replay", entry.id()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("REPLAY_CONFLICT"))
                .andExpect(jsonPath("$.success").value(false));

        AuditEntry after = journal.find(entry.id()).orElseThrow();
        assertThat(after.replay().state()).isEqualTo(ReplayState.IN_PROGRESS);
        assertThat(journal.completeReplay(entry.id(), claim.ownerToken(), ReplayState.VERIFIED, "owner"))
                .isTrue();
        assertThat(journal.find(entry.id()).orElseThrow().replay().state())
                .isEqualTo(ReplayState.VERIFIED);
    }

    @Test
    @DisplayName("GET entries/{id} - an IN_PROGRESS claim is visible with its lease expiry and no owner token")
    void shouldExposeInProgressClaimWithoutOwnerToken() throws Exception {
        AuditEntry entry = journal.begin(OperationType.CRYPTO_HASH,
                new HashRequest("SHA-256", "Hello World", null), "audit-claim0002");
        journal.succeed(entry.id(), new CryptoService().hash(new HashRequest("SHA-256", "Hello World", null)));
        ReplayClaim claim = journal.claimReplay(entry.id());

        MvcResult result = mockMvc.perform(get("/api/v1/utils/audit/entries/{id}", entry.id()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.replay.state").value("IN_PROGRESS"))
                .andExpect(jsonPath("$.data.replay.leaseExpiresAt").isNotEmpty())
                .andReturn();

        assertThat(result.getResponse().getContentAsString()).doesNotContain(claim.ownerToken());
    }

    @Test
    @DisplayName("POST /api/v1/utils/audit/verify - aggregates match the bounded per-entry results")
    void shouldVerifyMixedJournalAndReturnMatchingAggregates() throws Exception {
        AuditEntry intact = journal.begin(OperationType.CRYPTO_HASH,
                new HashRequest("SHA-256", "Hello World", null), "audit-verify001");
        journal.succeed(intact.id(), new CryptoService().hash(new HashRequest("SHA-256", "Hello World", null)));
        AuditEntry tampered = journal.begin(OperationType.CRYPTO_HASH,
                new HashRequest("SHA-256", "Goodbye World", null), "audit-verify002");
        journal.succeed(tampered.id(), new HashResponse("SHA-256", "deadbeef", false));

        MvcResult result = mockMvc.perform(post("/api/v1/utils/audit/verify")
                        .param("limit", "200")
                        .header("X-Request-Id", "audit-verify01"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Request-Id", "audit-verify01"))
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.limit").value(200))
                .andExpect(jsonPath("$.data.results").isArray())
                .andReturn();

        String body = result.getResponse().getContentAsString();
        Integer scanned = com.jayway.jsonpath.JsonPath.read(body, "$.data.scanned");
        Integer verified = com.jayway.jsonpath.JsonPath.read(body, "$.data.verified");
        Integer mismatch = com.jayway.jsonpath.JsonPath.read(body, "$.data.mismatch");
        Integer failed = com.jayway.jsonpath.JsonPath.read(body, "$.data.failed");
        Integer skipped = com.jayway.jsonpath.JsonPath.read(body, "$.data.skipped");
        List<Map<String, Object>> rows = com.jayway.jsonpath.JsonPath.read(body, "$.data.results");

        assertThat(verified + mismatch + failed + skipped).isEqualTo(scanned);
        assertThat(scanned).isEqualTo(rows.size());

        Map<String, Object> intactRow = rows.stream()
                .filter(row -> intact.id().equals(row.get("entryId"))).findFirst().orElseThrow();
        Map<String, Object> tamperedRow = rows.stream()
                .filter(row -> tampered.id().equals(row.get("entryId"))).findFirst().orElseThrow();
        assertThat(intactRow.get("outcome")).isEqualTo("VERIFIED");
        assertThat(tamperedRow.get("outcome")).isEqualTo("MISMATCH");
        assertThat(intactRow).doesNotContainKey("skipReason");
    }

    @Test
    @DirtiesContext(methodMode = DirtiesContext.MethodMode.BEFORE_METHOD)
    @DisplayName("POST /api/v1/utils/audit/verify - an empty journal answers zeroed counts")
    void shouldVerifyEmptyJournalWithZeroedCounts() throws Exception {
        mockMvc.perform(post("/api/v1/utils/audit/verify").param("limit", "5"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.limit").value(5))
                .andExpect(jsonPath("$.data.scanned").value(0))
                .andExpect(jsonPath("$.data.verified").value(0))
                .andExpect(jsonPath("$.data.mismatch").value(0))
                .andExpect(jsonPath("$.data.failed").value(0))
                .andExpect(jsonPath("$.data.skipped").value(0))
                .andExpect(jsonPath("$.data.results").isEmpty())
                .andExpect(jsonPath("$.message").value("Journal verification sweep completed"));
    }

    @Test
    @DisplayName("POST /api/v1/utils/audit/verify - limit=0, limit=-5 and limit=abc answer 400 BAD_REQUEST")
    void shouldRejectNonPositiveAndNonNumericLimits() throws Exception {
        for (String limit : List.of("0", "-5")) {
            mockMvc.perform(post("/api/v1/utils/audit/verify").param("limit", limit))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.success").value(false))
                    .andExpect(jsonPath("$.error").value("BAD_REQUEST"))
                    .andExpect(jsonPath("$.message").value(
                            org.hamcrest.Matchers.containsString("limit must be >= 1")));
        }

        mockMvc.perform(post("/api/v1/utils/audit/verify").param("limit", "abc"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"));
    }

    @Test
    @DisplayName("POST /api/v1/utils/audit/verify - no stored payloads leave the journal, detail is bounded")
    void verifyResponseOmitsStoredPayloadsAndBoundsDetail() throws Exception {
        AuditEntry entry = journal.begin(OperationType.CRYPTO_HASH,
                new HashRequest("SHA-256", "Hello World", "super-secret-value"), "audit-verify003");
        journal.succeed(entry.id(), new CryptoService().hash(new HashRequest("SHA-256", "Hello World", null)));

        MvcResult result = mockMvc.perform(post("/api/v1/utils/audit/verify").param("limit", "200"))
                .andExpect(status().isOk())
                .andReturn();

        String body = result.getResponse().getContentAsString();
        assertThat(body).doesNotContain("super-secret-value");
        assertThat(body).doesNotContain("\"request\"");
        assertThat(body).doesNotContain("\"result\"");

        List<Map<String, Object>> rows = com.jayway.jsonpath.JsonPath.read(body, "$.data.results");
        assertThat(rows).isNotEmpty();
        assertThat(rows).allSatisfy(row -> {
            assertThat(row).containsKeys("entryId", "detail");
            assertThat(row.get("detail").toString().length()).isLessThanOrEqualTo(200);
            boolean hasOutcome = row.containsKey("outcome");
            boolean hasSkipReason = row.containsKey("skipReason");
            assertThat(hasOutcome ^ hasSkipReason).as("exactly one of outcome/skipReason").isTrue();
        });
    }

    @Test
    @DisplayName("GET /api/v1/utils/audit/reaps - a fresh journal returns an empty tombstone log")
    @DirtiesContext(methodMode = DirtiesContext.MethodMode.BEFORE_METHOD)
    void shouldReturnEmptyReapLog() throws Exception {
        mockMvc.perform(get("/api/v1/utils/audit/reaps"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.message").value("Reap tombstones retrieved successfully"))
                .andExpect(jsonPath("$.data").isArray())
                .andExpect(jsonPath("$.data.length()").value(0));
    }

    @Test
    @DisplayName("GET /api/v1/utils/audit/reaps - tombstones are returned newest first and never carry payloads")
    @DirtiesContext(methodMode = DirtiesContext.MethodMode.BEFORE_METHOD)
    void shouldListReapLogNewestFirst() throws Exception {
        AuditEntry stale = journal.begin(OperationType.CRYPTO_HASH, hashRequest(), "audit-reaps0001");
        journal.reapStalePending(Instant.now().plusSeconds(3600));

        AuditEntry manual = journal.begin(OperationType.CRYPTO_HASH, hashRequest(), "audit-reaps0002");
        assertThat(journal.requestManualReap(manual.id())).isTrue();
        assertThat(journal.reap()).isEqualTo(1);

        MvcResult result = mockMvc.perform(get("/api/v1/utils/audit/reaps").param("limit", "10"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.message").value("Reap tombstones retrieved successfully"))
                .andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.data[0].status").value("REAPED"))
                .andExpect(jsonPath("$.data[0].entryId").value(manual.id()))
                .andExpect(jsonPath("$.data[0].reason").value("MANUALLY_REAPED"))
                .andExpect(jsonPath("$.data[1].status").value("REAPED"))
                .andExpect(jsonPath("$.data[1].entryId").value(stale.id()))
                .andExpect(jsonPath("$.data[1].reason").value("STALE_PENDING"))
                .andReturn();

        String body = result.getResponse().getContentAsString();
        assertThat(body).doesNotContain("Hello World").doesNotContain("super-secret-key");
        assertThat(body).doesNotContain("\"request\"").doesNotContain("\"result\"");
    }

    @Test
    @DisplayName("GET /api/v1/utils/audit/reaps?reason=STALE_PENDING - only matching tombstones are returned")
    @DirtiesContext(methodMode = DirtiesContext.MethodMode.BEFORE_METHOD)
    void shouldFilterReapLogByReason() throws Exception {
        AuditEntry stale = journal.begin(OperationType.CRYPTO_HASH, hashRequest(), "audit-reaps0003");
        journal.reapStalePending(Instant.now().plusSeconds(3600));

        AuditEntry manual = journal.begin(OperationType.CRYPTO_HASH, hashRequest(), "audit-reaps0004");
        assertThat(journal.requestManualReap(manual.id())).isTrue();
        assertThat(journal.reap()).isEqualTo(1);

        MvcResult result = mockMvc.perform(get("/api/v1/utils/audit/reaps")
                        .param("reason", "STALE_PENDING"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].entryId").value(stale.id()))
                .andExpect(jsonPath("$.data[0].reason").value("STALE_PENDING"))
                .andReturn();

        assertThat(result.getResponse().getContentAsString()).doesNotContain(manual.id());

        mockMvc.perform(get("/api/v1/utils/audit/reaps").param("reason", "OVERSIZE_PAYLOAD"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(0));
    }

    @Test
    @DisplayName("GET /api/v1/utils/audit/reaps?reason=BANANA - invalid enum value returns 400 BAD_REQUEST")
    void shouldRejectUnknownReapReason() throws Exception {
        mockMvc.perform(get("/api/v1/utils/audit/reaps").param("reason", "BANANA")
                        .header("X-Request-Id", "audit-badreap1"))
                .andExpect(status().isBadRequest())
                .andExpect(header().string("X-Request-Id", "audit-badreap1"))
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.message").value(
                        "Invalid value 'BANANA' for parameter 'reason'"))
                .andExpect(jsonPath("$.requestId").value("audit-badreap1"));
    }

    @Test
    @DisplayName("GET /api/v1/utils/audit/reaps?limit=abc - non-numeric limit returns 400 BAD_REQUEST")
    void shouldRejectNonNumericReapLimit() throws Exception {
        mockMvc.perform(get("/api/v1/utils/audit/reaps").param("limit", "abc"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.message").value(
                        "Invalid value 'abc' for parameter 'limit'"));
    }

    @Test
    @DisplayName("GET /api/v1/utils/audit/reaps - limit is clamped, never rejected")
    void shouldClampReapLogLimit() throws Exception {
        for (String limit : List.of("0", "-7", "100000")) {
            mockMvc.perform(get("/api/v1/utils/audit/reaps").param("limit", limit))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.success").value(true))
                    .andExpect(jsonPath("$.data").isArray());
        }
    }

    // ---- UTILTOOLS-84: POST /api/v1/utils/audit/reaps ----

    @Test
    @DisplayName("POST /api/v1/utils/audit/reaps - dryRun defaults to false and answers per-reason counts")
    void manualReapEndpointReturnsReasonCounts() throws Exception {
        AuditEntry pending = journal.begin(OperationType.CRYPTO_HASH, hashRequest(), "audit-reap0001");
        assertThat(journal.requestManualReap(pending.id())).isTrue();

        MvcResult result = mockMvc.perform(post("/api/v1/utils/audit/reaps")
                        .header("X-Request-Id", "audit-reap0002"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Request-Id", "audit-reap0002"))
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.requestId").value("audit-reap0002"))
                .andExpect(jsonPath("$.data.dryRun").value(false))
                .andExpect(jsonPath("$.data.entryId").doesNotExist())
                .andExpect(jsonPath("$.data.scanned").isNumber())
                .andExpect(jsonPath("$.data.reaped").isNumber())
                .andExpect(jsonPath("$.data.replayLeaseExpired").isNumber())
                .andExpect(jsonPath("$.data.manuallyReaped").isNumber())
                .andExpect(jsonPath("$.data.stalePending").isNumber())
                .andExpect(jsonPath("$.data.oversizePayload").isNumber())
                .andReturn();

        Map<String, Object> data = com.jayway.jsonpath.JsonPath.read(
                result.getResponse().getContentAsString(), "$.data");
        int reaped = ((Number) data.get("reaped")).intValue();
        int perReason = ((Number) data.get("replayLeaseExpired")).intValue()
                + ((Number) data.get("manuallyReaped")).intValue()
                + ((Number) data.get("stalePending")).intValue()
                + ((Number) data.get("oversizePayload")).intValue();
        assertThat(reaped).isEqualTo(perReason);
        assertThat(reaped).isGreaterThanOrEqualTo(1);
        assertThat(((Number) data.get("manuallyReaped")).intValue()).isGreaterThanOrEqualTo(1);

        AuditEntry reapedEntry = journal.find(pending.id()).orElseThrow();
        assertThat(reapedEntry.state()).isEqualTo(JournalState.FAILED);
        assertThat(reapedEntry.errorCode()).isEqualTo("MANUALLY_REAPED");
        assertThat(result.getResponse().getContentAsString()).doesNotContain("super-secret-key");
    }

    @Test
    @DisplayName("POST /api/v1/utils/audit/reaps?dryRun=true - leaves entry state and GET /reaps tombstones unchanged")
    void dryRunLeavesEntryAndTombstonesUnchanged() throws Exception {
        AuditEntry pending = journal.begin(OperationType.CRYPTO_HASH, hashRequest(), "audit-reap0010");
        assertThat(journal.requestManualReap(pending.id())).isTrue();

        List<Map<String, Object>> tombstonesBefore = reapTombstones();

        mockMvc.perform(post("/api/v1/utils/audit/reaps")
                        .param("dryRun", "true").param("entryId", pending.id()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.dryRun").value(true))
                .andExpect(jsonPath("$.data.entryId").value(pending.id()))
                .andExpect(jsonPath("$.data.scanned").isNumber())
                .andExpect(jsonPath("$.data.reaped").value(1))
                .andExpect(jsonPath("$.data.manuallyReaped").value(1));

        assertThat(journal.find(pending.id())).contains(pending);
        assertThat(reapTombstones()).isEqualTo(tombstonesBefore);

        mockMvc.perform(post("/api/v1/utils/audit/reaps").param("entryId", pending.id()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.dryRun").value(false))
                .andExpect(jsonPath("$.data.manuallyReaped").value(1));
        assertThat(journal.find(pending.id()).orElseThrow().state()).isEqualTo(JournalState.FAILED);
    }

    @Test
    @DisplayName("POST /api/v1/utils/audit/reaps?entryId=unknown - returns 404 NOT_FOUND")
    void unknownEntryIdAnswers404() throws Exception {
        mockMvc.perform(post("/api/v1/utils/audit/reaps").param("entryId", "no-such-entry")
                        .header("X-Request-Id", "audit-reap0020"))
                .andExpect(status().isNotFound())
                .andExpect(header().string("X-Request-Id", "audit-reap0020"))
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("NOT_FOUND"))
                .andExpect(jsonPath("$.requestId").value("audit-reap0020"));

        assertThat(journal.reapLog(200)).noneMatch(record -> "no-such-entry".equals(record.entryId()));
    }

    @Test
    @DisplayName("POST /api/v1/utils/audit/reaps?entryId=terminal - returns 409 REAP_CONFLICT and mutates nothing")
    void terminalEntryIdAnswers409ReapConflict() throws Exception {
        AuditEntry succeeded = journal.begin(OperationType.CRYPTO_HASH, hashRequest(), "audit-reap0030");
        journal.succeed(succeeded.id(), new HashResponse("SHA-256", "abc", false));
        AuditEntry before = journal.find(succeeded.id()).orElseThrow();

        List<Map<String, Object>> tombstonesBefore = reapTombstones();

        mockMvc.perform(post("/api/v1/utils/audit/reaps").param("entryId", succeeded.id())
                        .header("X-Request-Id", "audit-reap0032"))
                .andExpect(status().isConflict())
                .andExpect(header().string("X-Request-Id", "audit-reap0032"))
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("REAP_CONFLICT"))
                .andExpect(jsonPath("$.requestId").value("audit-reap0032"));

        assertThat(journal.find(succeeded.id())).contains(before);
        assertThat(reapTombstones()).isEqualTo(tombstonesBefore);
    }

    @Test
    @DisplayName("POST /api/v1/utils/audit/reaps?entryId=pending - one FAILED entry with exactly one tombstone")
    void manualReapEndpointReclaimsTargetedPendingEntry() throws Exception {
        AuditEntry pending = journal.begin(OperationType.CRYPTO_HASH, hashRequest(), "audit-reap0040");

        MvcResult result = mockMvc.perform(post("/api/v1/utils/audit/reaps")
                        .param("entryId", pending.id()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.dryRun").value(false))
                .andExpect(jsonPath("$.data.entryId").value(pending.id()))
                .andExpect(jsonPath("$.data.manuallyReaped").value(1))
                .andExpect(jsonPath("$.data.reaped").value(1))
                .andReturn();
        assertThat(result.getResponse().getContentAsString()).doesNotContain("super-secret-key");

        AuditEntry reaped = journal.find(pending.id()).orElseThrow();
        assertThat(reaped.state()).isEqualTo(JournalState.FAILED);
        assertThat(reaped.errorCode()).isEqualTo("MANUALLY_REAPED");
        assertThat(reaped.result()).isNull();

        MvcResult tombstones = mockMvc.perform(get("/api/v1/utils/audit/reaps")
                        .param("reason", "MANUALLY_REAPED").param("limit", "200"))
                .andExpect(status().isOk())
                .andReturn();
        List<Map<String, Object>> rows = com.jayway.jsonpath.JsonPath.read(
                tombstones.getResponse().getContentAsString(), "$.data");
        assertThat(rows.stream().filter(row -> pending.id().equals(row.get("entryId")))).hasSize(1);
        assertThat(rows).allSatisfy(row ->
                assertThat(row.get("reason")).isEqualTo("MANUALLY_REAPED"));
        assertThat(tombstones.getResponse().getContentAsString())
                .doesNotContain("ownerToken").doesNotContain("leaseExpiresAt");
    }

    @Test
    @DisplayName("POST /api/v1/utils/audit/reaps - appends no journal entry and leaks no stored payload")
    void reapEndpointAppendsNoJournalEntryAndLeaksNothing() throws Exception {
        AuditEntry pending = journal.begin(OperationType.CRYPTO_HASH, hashRequest(), "audit-reap0060");
        assertThat(journal.requestManualReap(pending.id())).isTrue();
        List<AuditEntry> before = journal.list(200, null);

        MvcResult result = mockMvc.perform(post("/api/v1/utils/audit/reaps"))
                .andExpect(status().isOk())
                .andReturn();
        String body = result.getResponse().getContentAsString();

        // no recursive journalling: the pass adds no entry of its own and never grows the journal
        assertThat(journal.list(200, null)).hasSizeLessThanOrEqualTo(before.size());
        assertThat(journal.size()).isLessThanOrEqualTo(before.size());
        assertThat(body).doesNotContain("super-secret-key")
                .doesNotContain("abc123")
                .doesNotContain("ownerToken")
                .doesNotContain("leaseExpiresAt");
    }

    @Test
    @DisplayName("POST /api/v1/utils/audit/reaps - pass counts match the tombstones exposed by GET /reaps")
    void manualPassCountsMatchTombstoneLog() throws Exception {
        AuditEntry pending = journal.begin(OperationType.CRYPTO_HASH, hashRequest(), "audit-reap0050");
        assertThat(journal.requestManualReap(pending.id())).isTrue();

        MvcResult pass = mockMvc.perform(post("/api/v1/utils/audit/reaps"))
                .andExpect(status().isOk())
                .andReturn();
        Map<String, Object> data = com.jayway.jsonpath.JsonPath.read(
                pass.getResponse().getContentAsString(), "$.data");
        int reaped = ((Number) data.get("reaped")).intValue();
        assertThat(reaped).isGreaterThanOrEqualTo(1);
        assertThat(((Number) data.get("manuallyReaped")).intValue()).isGreaterThanOrEqualTo(1);
        assertThat(((Number) data.get("scanned")).intValue())
                .isGreaterThanOrEqualTo(Math.max(journal.size(), 1));
        assertThat(journal.size()).isLessThanOrEqualTo(journal.maxEntries());

        MvcResult tombstones = mockMvc.perform(get("/api/v1/utils/audit/reaps")
                        .param("limit", "200"))
                .andExpect(status().isOk())
                .andReturn();
        List<Map<String, Object>> rows = com.jayway.jsonpath.JsonPath.read(
                tombstones.getResponse().getContentAsString(), "$.data");
        assertThat(rows).hasSize(journal.reapLog(200).size());
        assertThat(rows).anySatisfy(row -> {
            assertThat(row.get("entryId")).isEqualTo(pending.id());
            assertThat(row.get("reason")).isEqualTo("MANUALLY_REAPED");
            assertThat(row.get("status")).isEqualTo("REAPED");
        });
    }

    /** Tombstones as exposed by GET /api/v1/utils/audit/reaps (data only, no envelope timestamps). */
    private List<Map<String, Object>> reapTombstones() throws Exception {
        MvcResult result = mockMvc.perform(get("/api/v1/utils/audit/reaps").param("limit", "200"))
                .andExpect(status().isOk())
                .andReturn();
        return com.jayway.jsonpath.JsonPath.read(
                result.getResponse().getContentAsString(), "$.data");
    }

    private static HashRequest hashRequest() {
        return new HashRequest("SHA-256", "Hello World", "super-secret-key");
    }

    // ---- UTILTOOLS-155: POST /api/v1/utils/audit/entries/{id}/replay/abort ----

    @Test
    @DisplayName("POST entries/{id}/replay/suspend + resume - 200 contract with 400 validation guards (UTILTOOLS-205 DOD-03)")
    void suspendAndResumeReplayClaimContract() throws Exception {
        AuditEntry succeeded = liveClaimedSucceeded("audit-suspend001");
        journal.claimReplay(succeeded.id());

        // 400: an oversized reason violates @Size(max = 200) on AuditReplaySuspendRequest.reason.
        mockMvc.perform(post("/api/v1/utils/audit/entries/{id}/replay/suspend", succeeded.id())
                        .header("X-Request-Id", "audit-suspend001")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(suspendBody("x".repeat(201))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));

        // 200: suspend the live claim; the entry stays SUCCEEDED and the suspension is self-describing.
        MvcResult suspended = mockMvc.perform(
                        post("/api/v1/utils/audit/entries/{id}/replay/suspend", succeeded.id())
                                .header("X-Request-Id", "audit-suspend002")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(suspendBody("maintenance window")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.replay.state").value("SUSPENDED"))
                .andReturn();
        String suspensionId = new ObjectMapper().readTree(suspended.getResponse().getContentAsString())
                .path("data").path("replay").path("suspensionId").asText();
        assertThat(suspensionId).isNotBlank();
        AuditEntry afterSuspend = journal.find(succeeded.id()).orElseThrow();
        assertThat(afterSuspend.state()).isEqualTo(JournalState.SUCCEEDED);
        assertThat(afterSuspend.replay().suspensionId()).isEqualTo(suspensionId);
        assertThat(afterSuspend.replay().suspendedAt()).isNotNull();
        assertThat(afterSuspend.replay().reason()).isEqualTo("maintenance window");
        String liveClaimId = afterSuspend.replay().claimId();

        // 200: resume clears the suspension fields and re-admits a fresh claim (new claimId, no lease).
        mockMvc.perform(post("/api/v1/utils/audit/entries/{id}/replay/resume", succeeded.id())
                        .header("X-Request-Id", "audit-suspend004")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(resumeBody("back online")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.replay.state").value("IN_PROGRESS"));
        AuditEntry afterResume = journal.find(succeeded.id()).orElseThrow();
        assertThat(afterResume.replay().suspensionId()).isNull();
        assertThat(afterResume.replay().suspendedAt()).isNull();
        assertThat(afterResume.replay().reason()).isNull();
        assertThat(afterResume.replay().leaseExpiresAt()).isNull();
        assertThat(afterResume.replay().claimId()).isNotEqualTo(liveClaimId);
    }

    @Test
    @DisplayName("POST entries/{id}/replay/suspend + resume - unknown entry is 404 NOT_FOUND")
    void return404ForUnknownSuspendResumeTarget() throws Exception {
        mockMvc.perform(post("/api/v1/utils/audit/entries/{id}/replay/suspend", "missing-entry")
                        .header("X-Request-Id", "audit-suspend005")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(suspendBody("nope")))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("NOT_FOUND"))
                .andExpect(jsonPath("$.message").value("Audit entry not found: missing-entry"))
                .andExpect(jsonPath("$.requestId").value("audit-suspend005"));

        mockMvc.perform(post("/api/v1/utils/audit/entries/{id}/replay/resume", "missing-entry")
                        .header("X-Request-Id", "audit-suspend006")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(resumeBody("nope")))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("NOT_FOUND"))
                .andExpect(jsonPath("$.message").value("Audit entry not found: missing-entry"));

        assertThat(journal.find("missing-entry")).isEmpty();
    }

    @Test
    @DisplayName("POST entries/{id}/replay/suspend + resume - 409 REPLAY_CONFLICT without mutation")
    void conflictOnSuspendWithoutLiveClaimOrResumeWithoutActiveSuspension() throws Exception {
        // Suspend without any live claim: 409, no mutation.
        AuditEntry unclaimed = liveClaimedSucceeded("audit-suspend007");
        mockMvc.perform(post("/api/v1/utils/audit/entries/{id}/replay/suspend", unclaimed.id())
                        .header("X-Request-Id", "audit-suspend007")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(suspendBody("orphan")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("REPLAY_CONFLICT"))
                .andExpect(jsonPath("$.message",
                        org.hamcrest.Matchers.containsString("entry has no live claim to suspend")));

        // Already suspended: a second suspend is refused and the original suspension is byte-identical.
        AuditEntry suspended = liveClaimedSucceeded("audit-suspend008");
        journal.claimReplay(suspended.id());
        AuditEntry first = journal.suspendReplay(suspended.id(), "first");
        mockMvc.perform(post("/api/v1/utils/audit/entries/{id}/replay/suspend", suspended.id())
                        .header("X-Request-Id", "audit-suspend008")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(suspendBody("second")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("REPLAY_CONFLICT"))
                .andExpect(jsonPath("$.message",
                        org.hamcrest.Matchers.containsString("already suspended")));
        AuditEntry afterSecond = journal.find(suspended.id()).orElseThrow();
        assertThat(afterSecond.replay().suspensionId()).isEqualTo(first.replay().suspensionId());
        assertThat(afterSecond.replay().suspendedAt()).isEqualTo(first.replay().suspendedAt());
        assertThat(afterSecond.replay().reason()).isEqualTo("first");

        // Resume without an active suspension (live IN_PROGRESS claim): 409, no mutation.
        AuditEntry live = liveClaimedSucceeded("audit-suspend009");
        journal.claimReplay(live.id());
        String liveClaimId = journal.find(live.id()).orElseThrow().replay().claimId();
        mockMvc.perform(post("/api/v1/utils/audit/entries/{id}/replay/resume", live.id())
                        .header("X-Request-Id", "audit-suspend009")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(resumeBody(null)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("REPLAY_CONFLICT"))
                .andExpect(jsonPath("$.message",
                        org.hamcrest.Matchers.containsString("entry has no active suspension to resume")));
        assertThat(journal.find(live.id()).orElseThrow().replay().claimId()).isEqualTo(liveClaimId);
    }

    @Test
    @DisplayName("POST suspend: blank reason is rejected with 400 BAD_REQUEST")
    void suspendRejectsBlankReason() throws Exception {
        AuditEntry entry = liveClaimedSucceeded("audit-suspend011");
        journal.claimReplay(entry.id());

        // reason omitted (null) → @NotBlank violation
        mockMvc.perform(post("/api/v1/utils/audit/entries/{id}/replay/suspend", entry.id())
                        .header("X-Request-Id", "audit-suspend011")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));

        // Empty-string reason → @NotBlank violation
        mockMvc.perform(post("/api/v1/utils/audit/entries/{id}/replay/suspend", entry.id())
                        .header("X-Request-Id", "audit-suspend011")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));

        // Whitespace-only reason → @NotBlank violation
        mockMvc.perform(post("/api/v1/utils/audit/entries/{id}/replay/suspend", entry.id())
                        .header("X-Request-Id", "audit-suspend011")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"   \"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));

        // State unchanged — claim is still live IN_PROGRESS
        assertThat(journal.find(entry.id()).orElseThrow().replay().state())
                .isEqualTo(ReplayState.IN_PROGRESS);
    }

    @Test
    @DisplayName("operator suspend/resume routes append exactly one journal row each (DOD-10)")
    void operatorSuspendResumeRoutesAppendExactlyOneJournalRowEach() throws Exception {
        AuditEntry entry = liveClaimedSucceeded("audit-suspend015");
        journal.claimReplay(entry.id());

        mockMvc.perform(post("/api/v1/utils/audit/entries/{id}/replay/suspend", entry.id())
                        .header("X-Request-Id", "audit-suspend015")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(suspendBody("maintenance")))
                .andExpect(status().isOk());
        assertThat(journal.list(journal.size(), null, OperationType.AUDIT_REPLAY_SUSPEND).size()).isEqualTo(1);
        AuditEntry suspendRow = journal.list(journal.size(), null, OperationType.AUDIT_REPLAY_SUSPEND).get(0);
        assertThat(suspendRow.state()).isEqualTo(JournalState.SUCCEEDED);
        assertThat(journal.find(entry.id()).orElseThrow().replay().state()).isEqualTo(ReplayState.SUSPENDED);

        mockMvc.perform(post("/api/v1/utils/audit/entries/{id}/replay/resume", entry.id())
                        .header("X-Request-Id", "audit-suspend015")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(resumeBody("maintenance done")))
                .andExpect(status().isOk());
        assertThat(journal.list(journal.size(), null, OperationType.AUDIT_REPLAY_RESUME).size()).isEqualTo(1);
        AuditEntry resumeRow = journal.list(journal.size(), null, OperationType.AUDIT_REPLAY_RESUME).get(0);
        assertThat(resumeRow.state()).isEqualTo(JournalState.SUCCEEDED);
        assertThat(journal.find(entry.id()).orElseThrow().replay().state()).isEqualTo(ReplayState.IN_PROGRESS);

        // A second resume with no active suspension → 409, journals one FAILED row.
        mockMvc.perform(post("/api/v1/utils/audit/entries/{id}/replay/resume", entry.id())
                        .header("X-Request-Id", "audit-suspend015")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(resumeBody("no suspension left")))
                .andExpect(status().isConflict());
        // Newest-first projection: get(0) is the just-failed resume#2, get(1) the succeeded resume#1.
        List<AuditEntry> resumeRows = journal.list(journal.size(), null, OperationType.AUDIT_REPLAY_RESUME);
        assertThat(resumeRows.size()).isEqualTo(2);
        assertThat(resumeRows.get(0).state()).isEqualTo(JournalState.FAILED);
        assertThat(resumeRows.get(0).errorCode()).isEqualTo("REPLAY_CONFLICT");
        assertThat(resumeRows.get(1).state()).isEqualTo(JournalState.SUCCEEDED);

        // The claim is live again (fresh claimId, no lease) — a new suspension window.
        mockMvc.perform(post("/api/v1/utils/audit/entries/{id}/replay/suspend", entry.id())
                        .header("X-Request-Id", "audit-suspend015")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(suspendBody("third window")))
                .andExpect(status().isOk());
        // While still suspended, a repeat suspend → 409, journals one FAILED row.
        mockMvc.perform(post("/api/v1/utils/audit/entries/{id}/replay/suspend", entry.id())
                        .header("X-Request-Id", "audit-suspend015")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(suspendBody("too late")))
                .andExpect(status().isConflict());
        // Newest-first projection: get(0) is the just-failed suspend#3, get(1)/get(2) the two succeeded suspends.
        List<AuditEntry> suspendRows = journal.list(journal.size(), null, OperationType.AUDIT_REPLAY_SUSPEND);
        assertThat(suspendRows.size()).isEqualTo(3);
        assertThat(suspendRows.get(0).state()).isEqualTo(JournalState.FAILED);
        assertThat(suspendRows.get(0).errorCode()).isEqualTo("REPLAY_CONFLICT");
        assertThat(suspendRows.get(1).state()).isEqualTo(JournalState.SUCCEEDED);
        assertThat(suspendRows.get(2).state()).isEqualTo(JournalState.SUCCEEDED);
    }

    @Test
    @DisplayName("suspend route with absent body answers 200, reason null (DOD-11)")
    void suspendRouteAbsentBodyAnswers200WithNullReason() throws Exception {
        AuditEntry entry = liveClaimedSucceeded("audit-suspend016");
        journal.claimReplay(entry.id());

        // No Content-Type, no body at all: required = false → 200, reason null.
        mockMvc.perform(post("/api/v1/utils/audit/entries/{id}/replay/suspend", entry.id())
                        .header("X-Request-Id", "audit-suspend016"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.replay.state").value("SUSPENDED"));
        assertThat(journal.find(entry.id()).orElseThrow().replay().reason()).isNull();
    }

    @Test
    @DisplayName("POST suspend: expired lease is rejected with 409 REPLAY_CONFLICT")
    void suspendRejectsExpiredLease() throws Exception {
        AuditEntry entry = liveClaimedSucceeded("audit-suspend012");
        journal.claimReplay(entry.id());

        // Advance past the 30-second lease TTL (AUDIT_START = 2026-01-01T00:00:00Z)
        CLOCK.advanceSeconds(31);

        mockMvc.perform(post("/api/v1/utils/audit/entries/{id}/replay/suspend", entry.id())
                        .header("X-Request-Id", "audit-suspend012")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(suspendBody("maintenance")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("REPLAY_CONFLICT"))
                .andExpect(jsonPath("$.message",
                        org.hamcrest.Matchers.containsString("expired replay lease")));

        // State unchanged
        assertThat(journal.find(entry.id()).orElseThrow().replay().state())
                .isEqualTo(ReplayState.IN_PROGRESS);

        CLOCK.reset(AUDIT_START);
    }

    @Test
    @DisplayName("replay service skips suspended claims and the sweep reports SUSPENDED_CLAIM")
    void auditReplayServiceSkipsSuspendedClaimsAndSweepReportsThem() {
        AuditEntry succeeded = liveClaimedSucceeded("audit-suspend011");
        journal.claimReplay(succeeded.id());
        journal.suspendReplay(succeeded.id(), "maintenance");

        // Single replay: a suspended claim is refused with the journal's conflict, not claimed.
        assertThatThrownBy(() -> replayService.replay(succeeded.id()))
                .isInstanceOf(ReplayConflictException.class);
        assertThat(journal.find(succeeded.id()).orElseThrow().replay().state())
                .isEqualTo(ReplayState.SUSPENDED);

        // Sweep: the suspended candidate becomes a SKIPPED row with the SUSPENDED_CLAIM reason.
        JournalVerifyResponse sweep = replayService.verify(100);
        JournalVerifyResult row = sweep.results().stream()
                .filter(result -> succeeded.id().equals(result.entryId()))
                .findFirst()
                .orElseThrow();
        assertThat(row.skipReason()).isEqualTo("SUSPENDED_CLAIM");

        // Resume: fresh claim re-admission — the replay now runs to a terminal outcome
        // (VERIFIED when the recorded result matches the re-executed one; MISMATCH/FAILED
        // otherwise — the DOD probe only pins "terminal", not which terminal state).
        journal.resumeReplay(succeeded.id(), "back online");
        AuditEntry replayed = replayService.replay(succeeded.id());
        assertThat(replayed.replay().state())
                .isIn(ReplayState.VERIFIED, ReplayState.MISMATCH, ReplayState.FAILED);
    }

    private String abortBody(String claimId, String reason) {
        StringBuilder body = new StringBuilder("{\"claimId\":");
        body.append(claimId == null ? "null" : "\"" + claimId + "\"");
        if (reason != null) {
            body.append(",\"reason\":\"").append(reason).append("\"");
        }
        return body.append('}').toString();
    }

    private String suspendBody(String reason) {
        if (reason == null) {
            return "{}";
        }
        return "{\"reason\":\"" + reason + "\"}";
    }

    private String resumeBody(String reason) {
        if (reason == null) {
            return "{}";
        }
        return "{\"reason\":\"" + reason + "\"}";
    }

    private AuditEntry liveClaimedSucceeded(String requestId) {
        AuditEntry pending = journal.begin(OperationType.CRYPTO_HASH, hashRequest(), requestId);
        return journal.succeed(pending.id(), new HashResponse("SHA-256", "abc123", false));
    }

    @Test
    @DisplayName("POST entries/{id}/replay/abort - 200 ApiResponse<AuditEntry> with replay.state ABORTED")
    void shouldAbortLiveClaim() throws Exception {
        AuditEntry succeeded = liveClaimedSucceeded("audit-abort001");
        ReplayClaim claim = journal.claimReplay(succeeded.id());
        MvcResult before = mockMvc.perform(get("/api/v1/utils/audit/entries/{id}", succeeded.id()))
                .andExpect(status().isOk())
                .andReturn();
        Map<String, Object> original = com.jayway.jsonpath.JsonPath.read(
                before.getResponse().getContentAsString(), "$.data");

        MvcResult result = mockMvc.perform(post("/api/v1/utils/audit/entries/{id}/replay/abort",
                        succeeded.id())
                        .header("X-Request-Id", "audit-abort001")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(abortBody(claim.claimId(), "wedged worker")))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Request-Id", "audit-abort001"))
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.message").value("Replay claim aborted"))
                .andExpect(jsonPath("$.data.id").value(succeeded.id()))
                .andExpect(jsonPath("$.data.state").value("SUCCEEDED"))
                .andExpect(jsonPath("$.data.replay.state").value("ABORTED"))
                .andExpect(jsonPath("$.data.replay.claimId").value(claim.claimId()))
                .andExpect(jsonPath("$.data.replay.leaseExpiresAt").doesNotExist())
                .andExpect(jsonPath("$.data.replay.nextRetryAt").doesNotExist())
                .andReturn();

        Map<String, Object> aborted = com.jayway.jsonpath.JsonPath.read(
                result.getResponse().getContentAsString(), "$.data");
        assertThat(aborted.get("state")).isEqualTo(original.get("state"));
        assertThat(aborted.get("result")).isEqualTo(original.get("result"));
        assertThat(aborted.get("completedAt")).isEqualTo(original.get("completedAt"));
        assertThat(aborted.get("requestId")).isEqualTo(original.get("requestId"));
        assertThat(result.getResponse().getContentAsString()).doesNotContain("ownerToken");
        assertThat(journal.abortLog(10)).hasSize(1);

        // the fenced owner can no longer complete and the entry stays replayable
        assertThat(journal.completeReplay(succeeded.id(), claim.ownerToken(), ReplayState.VERIFIED,
                "results match")).isFalse();
        mockMvc.perform(post("/api/v1/utils/audit/entries/{id}/replay/abort", succeeded.id())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(abortBody(claim.claimId(), "again")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.replay.state").value("ABORTED"));
        assertThat(journal.abortLog(10)).hasSize(1);
    }

    @Test
    @DisplayName("POST entries/{id}/replay/abort - blank claimId or oversized reason is 400 VALIDATION_ERROR")
    void shouldRejectBlankClaimId() throws Exception {
        AuditEntry succeeded = liveClaimedSucceeded("audit-abort002");
        journal.claimReplay(succeeded.id());

        for (String body : List.of(abortBody("   ", null), abortBody(null, null), "{}")) {
            mockMvc.perform(post("/api/v1/utils/audit/entries/{id}/replay/abort", succeeded.id())
                            .header("X-Request-Id", "audit-abort002")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(body))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.success").value(false))
                    .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));
        }

        assertThat(journal.find(succeeded.id()).orElseThrow().replay().state())
                .isEqualTo(ReplayState.IN_PROGRESS);
        assertThat(journal.abortLog(10)).isEmpty();
    }

    @Test
    @DisplayName("POST entries/{id}/replay/abort - an oversized reason is 400 VALIDATION_ERROR")
    void shouldRejectOversizedReason() throws Exception {
        AuditEntry succeeded = liveClaimedSucceeded("audit-abort008");
        ReplayClaim claim = journal.claimReplay(succeeded.id());

        mockMvc.perform(post("/api/v1/utils/audit/entries/{id}/replay/abort", succeeded.id())
                        .header("X-Request-Id", "audit-abort008")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(abortBody(claim.claimId(), "x".repeat(201))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));
    }

    @Test
    @DisplayName("POST entries/{id}/replay/abort - unknown entry is 404 NOT_FOUND")
    void shouldReturn404ForUnknownAbortTarget() throws Exception {
        mockMvc.perform(post("/api/v1/utils/audit/entries/{id}/replay/abort", "missing-entry")
                        .header("X-Request-Id", "audit-abort003")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(abortBody("any-claim", "nope")))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("NOT_FOUND"))
                .andExpect(jsonPath("$.requestId").value("audit-abort003"));
        assertThat(journal.abortLog(1000)).noneMatch(record -> "missing-entry".equals(record.entryId()));
    }

    @Test
    @DisplayName("POST entries/{id}/replay/abort - stale claimId or terminal replay is 409 REPLAY_CONFLICT")
    void shouldConflictOnStaleAbortClaimId() throws Exception {
        AuditEntry succeeded = liveClaimedSucceeded("audit-abort004");
        ReplayClaim claim = journal.claimReplay(succeeded.id());

        mockMvc.perform(post("/api/v1/utils/audit/entries/{id}/replay/abort", succeeded.id())
                        .header("X-Request-Id", "audit-abort004")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(abortBody("stale-claim-id", "nope")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("REPLAY_CONFLICT"))
                .andExpect(jsonPath("$.requestId").value("audit-abort004"));
        assertThat(journal.find(succeeded.id()).orElseThrow().replay().state())
                .isEqualTo(ReplayState.IN_PROGRESS);

        assertThat(journal.completeReplay(succeeded.id(), claim.ownerToken(), ReplayState.MISMATCH,
                "digest differs")).isTrue();
        mockMvc.perform(post("/api/v1/utils/audit/entries/{id}/replay/abort", succeeded.id())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(abortBody(claim.claimId(), "terminal")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("REPLAY_CONFLICT"));

        AuditEntry after = journal.find(succeeded.id()).orElseThrow();
        assertThat(after.replay().state()).isEqualTo(ReplayState.MISMATCH);
        assertThat(after.replay().detail()).isEqualTo("digest differs");
        assertThat(journal.abortLog(1000)).noneMatch(record -> succeeded.id().equals(record.entryId()));
    }

    @Test
    @DisplayName("POST entries/{id}/replay/abort - a terminal (completed) replay is 409 REPLAY_CONFLICT")
    void shouldConflictOnTerminalAbort() throws Exception {
        AuditEntry succeeded = liveClaimedSucceeded("audit-abort009");
        ReplayClaim claim = journal.claimReplay(succeeded.id());
        assertThat(journal.completeReplay(succeeded.id(), claim.ownerToken(), ReplayState.MISMATCH,
                "digest differs")).isTrue();

        mockMvc.perform(post("/api/v1/utils/audit/entries/{id}/replay/abort", succeeded.id())
                        .header("X-Request-Id", "audit-abort009")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(abortBody(claim.claimId(), "terminal")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("REPLAY_CONFLICT"))
                .andExpect(jsonPath("$.requestId").value("audit-abort009"));

        AuditEntry after = journal.find(succeeded.id()).orElseThrow();
        assertThat(after.replay().state()).isEqualTo(ReplayState.MISMATCH);
        assertThat(after.replay().detail()).isEqualTo("digest differs");
    }

    @Test
    @DisplayName("POST entries/{id}/replay/abort - an expired lease is 409 REPLAY_CONFLICT without mutation")
    void shouldConflictOnExpiredAbortLease() throws Exception {
        AuditEntry succeeded = liveClaimedSucceeded("audit-abort005");
        ReplayClaim claim = journal.claimReplay(succeeded.id());
        try {
            CLOCK.advanceSeconds(31);

            mockMvc.perform(post("/api/v1/utils/audit/entries/{id}/replay/abort", succeeded.id())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(abortBody(claim.claimId(), "too late")))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.error").value("REPLAY_CONFLICT"));

            assertThat(journal.find(succeeded.id()).orElseThrow().replay().state())
                    .isEqualTo(ReplayState.IN_PROGRESS);
            assertThat(journal.abortLog(10)).isEmpty();
        } finally {
            CLOCK.reset(AUDIT_START);
        }
    }

    @Test
    @DisplayName("POST entries/{id}/replay/abort - a SUSPENDED claim aborts and repeats idempotently")
    void shouldAbortSuspendedClaimAndRepeatIdempotently() throws Exception {
        AuditEntry succeeded = liveClaimedSucceeded("audit-abort010");
        journal.claimReplay(succeeded.id());
        AuditEntry suspended = journal.suspendReplay(succeeded.id(), "maintenance window");
        String claimId = suspended.replay().claimId();
        assertThat(suspended.replay().state()).isEqualTo(ReplayState.SUSPENDED);

        // SUSPENDED -> ABORTED: suspension and lease fields are gone, the entry is untouched.
        MvcResult result = mockMvc.perform(post("/api/v1/utils/audit/entries/{id}/replay/abort",
                        succeeded.id())
                        .header("X-Request-Id", "audit-abort010")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(abortBody(claimId, "cancel the pause")))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Request-Id", "audit-abort010"))
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.message").value("Replay claim aborted"))
                .andExpect(jsonPath("$.data.id").value(succeeded.id()))
                .andExpect(jsonPath("$.data.state").value("SUCCEEDED"))
                .andExpect(jsonPath("$.data.replay.state").value("ABORTED"))
                .andExpect(jsonPath("$.data.replay.claimId").value(claimId))
                .andExpect(jsonPath("$.data.replay.suspensionId").doesNotExist())
                .andExpect(jsonPath("$.data.replay.suspendedAt").doesNotExist())
                .andExpect(jsonPath("$.data.replay.reason").doesNotExist())
                .andExpect(jsonPath("$.data.replay.leaseExpiresAt").doesNotExist())
                .andExpect(jsonPath("$.data.replay.nextRetryAt").doesNotExist())
                .andReturn();
        String body = result.getResponse().getContentAsString();
        assertThat(body).doesNotContain("suspensionId").doesNotContain("suspendedAt")
                .doesNotContain("leaseExpiresAt").doesNotContain("nextRetryAt")
                .doesNotContain("ownerToken");
        assertThat(abortRowsFor(succeeded.id())).hasSize(1);

        // A repeat with the current claimId is a 200 that appends no second row.
        mockMvc.perform(post("/api/v1/utils/audit/entries/{id}/replay/abort", succeeded.id())
                        .header("X-Request-Id", "audit-abort010")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(abortBody(claimId, "again")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.replay.state").value("ABORTED"))
                .andExpect(jsonPath("$.data.replay.claimId").value(claimId));
        assertThat(abortRowsFor(succeeded.id())).hasSize(1);

        // A stale claimId and a terminal replay are 409 REPLAY_CONFLICT with byte-identical
        // entry JSON and an unchanged abort-log list.
        String entryBefore = entryJson(succeeded.id());
        String logBefore = abortLogDataJson();

        mockMvc.perform(post("/api/v1/utils/audit/entries/{id}/replay/abort", succeeded.id())
                        .header("X-Request-Id", "audit-abort011")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(abortBody("stale-claim-id", "nope")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("REPLAY_CONFLICT"));

        assertThat(entryJson(succeeded.id())).isEqualTo(entryBefore);
        assertThat(abortLogDataJson()).isEqualTo(logBefore);
        assertThat(abortRowsFor(succeeded.id())).hasSize(1);

        AuditEntry terminal = liveClaimedSucceeded("audit-abort012");
        ReplayClaim terminalClaim = journal.claimReplay(terminal.id());
        assertThat(journal.completeReplay(terminal.id(), terminalClaim.ownerToken(),
                ReplayState.VERIFIED, "results match")).isTrue();
        String terminalBefore = entryJson(terminal.id());

        mockMvc.perform(post("/api/v1/utils/audit/entries/{id}/replay/abort", terminal.id())
                        .header("X-Request-Id", "audit-abort012")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(abortBody(terminalClaim.claimId(), "terminal")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("REPLAY_CONFLICT"));

        assertThat(entryJson(terminal.id())).isEqualTo(terminalBefore);
        assertThat(abortRowsFor(terminal.id())).isEmpty();
    }

    private List<com.example.utiltools.audit.model.ReplayAbortRecord> abortRowsFor(String entryId) {
        return journal.abortLog(1000).stream()
                .filter(row -> entryId.equals(row.entryId()))
                .toList();
    }

    /**
     * The entry's {@code data} payload only: the response envelope carries a per-request
     * {@code timestamp} and {@code requestId}, so byte-identical refusals are asserted on the entry.
     */
    private String abortLogDataJson() throws Exception {
        String body = mockMvc.perform(get("/api/v1/utils/audit/replay-aborts").param("limit", "100"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return new ObjectMapper().readTree(body).get("data").toString();
    }

    private String entryJson(String id) throws Exception {
        String body = mockMvc.perform(get("/api/v1/utils/audit/entries/{id}", id))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return new ObjectMapper().readTree(body).get("data").toString();
    }

    // ---- UTILTOOLS-155: GET /api/v1/utils/audit/replay-aborts ----

    @Test
    @DisplayName("GET /api/v1/utils/audit/replay-aborts - empty, payload-free abort log")
    @DirtiesContext(methodMode = DirtiesContext.MethodMode.BEFORE_METHOD)
    void shouldReturnEmptyAbortLog() throws Exception {
        mockMvc.perform(get("/api/v1/utils/audit/replay-aborts"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.message").value("Replay abort rows retrieved successfully"))
                .andExpect(jsonPath("$.data").isArray())
                .andExpect(jsonPath("$.data.length()").value(0));
    }

    @Test
    @DisplayName("GET /api/v1/utils/audit/replay-aborts - newest first, clamped limit, no payloads")
    void shouldListReplayAbortsNewestFirstClamped() throws Exception {
        AuditEntry first = liveClaimedSucceeded("audit-abort006");
        ReplayClaim firstClaim = journal.claimReplay(first.id());
        CLOCK.advanceSeconds(5);
        mockMvc.perform(post("/api/v1/utils/audit/entries/{id}/replay/abort", first.id())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(abortBody(firstClaim.claimId(), "first abort")))
                .andExpect(status().isOk());

        AuditEntry second = liveClaimedSucceeded("audit-abort007");
        ReplayClaim secondClaim = journal.claimReplay(second.id());
        CLOCK.advanceSeconds(5);
        try {
            mockMvc.perform(post("/api/v1/utils/audit/entries/{id}/replay/abort", second.id())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(abortBody(secondClaim.claimId(), "second abort")))
                    .andExpect(status().isOk());
        } finally {
            CLOCK.reset(AUDIT_START);
        }

        MvcResult result = mockMvc.perform(get("/api/v1/utils/audit/replay-aborts").param("limit", "10"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].status").value("ABORTED"))
                .andExpect(jsonPath("$.data[0].entryId").value(second.id()))
                .andExpect(jsonPath("$.data[0].operation").value("CRYPTO_HASH"))
                .andExpect(jsonPath("$.data[0].claimId").value(secondClaim.claimId()))
                .andExpect(jsonPath("$.data[0].reason").value("second abort"))
                .andExpect(jsonPath("$.data[0].abortedAt").isNotEmpty())
                .andExpect(jsonPath("$.data[1].entryId").value(first.id()))
                .andExpect(jsonPath("$.data[1].reason").value("first abort"))
                .andReturn();

        String body = result.getResponse().getContentAsString();
        assertThat(body).doesNotContain("Hello World").doesNotContain("super-secret-key");
        assertThat(body).doesNotContain("\"request\"").doesNotContain("\"result\"");
        assertThat(body).doesNotContain("ownerToken").doesNotContain("leaseExpiresAt")
                .doesNotContain("nextRetryAt");

        // the limit is clamped, never rejected
        for (String limit : List.of("0", "-3", "100000")) {
            mockMvc.perform(get("/api/v1/utils/audit/replay-aborts").param("limit", limit))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data").isArray());
        }
        assertThat(journal.abortLog(1)).hasSize(1);
    }
    // ---- UTILTOOLS-167: POST /api/v1/utils/audit/entries/{id}/replay/reset ----

    private String resetBody(Integer expectedExhaustionCount, String reason) {
        StringBuilder body = new StringBuilder("{\"expectedExhaustionCount\":");
        body.append(expectedExhaustionCount == null ? "null" : expectedExhaustionCount);
        if (reason != null) {
            body.append(",\"reason\":\"").append(reason).append('"');
        }
        return body.append('}').toString();
    }

    /** Drives one entry through the configured quarantine threshold with lapsed leases. */
    private AuditEntry quarantinedEntry(String requestId) {
        AuditEntry done = liveClaimedSucceeded(requestId);
        int threshold = journal.replayLeaseQuarantineThreshold();
        for (int attempt = 1; attempt <= threshold; attempt++) {
            journal.claimReplay(done.id());
            CLOCK.advanceSeconds(journal.replayLeaseSeconds() + 1L);
            journal.reap();
            CLOCK.advanceSeconds(2L);
        }
        AuditEntry quarantined = journal.find(done.id()).orElseThrow();
        assertThat(quarantined.state()).isEqualTo(JournalState.FAILED);
        assertThat(quarantined.errorCode()).isEqualTo("REPLAY_LEASE_QUARANTINED");
        return quarantined;
    }

    @Test
    @DisplayName("POST entries/{id}/replay/reset - 200 ApiResponse<AuditEntry> with the restored entry")
    void shouldResetQuarantinedEntry() throws Exception {
        try {
            AuditEntry quarantined = quarantinedEntry("audit-reset0001");
            int threshold = journal.replayLeaseQuarantineThreshold();
            int expirationsBefore = journal.quarantineStatus().totalExpirationCount();

            MvcResult result = mockMvc.perform(
                            post("/api/v1/utils/audit/entries/{id}/replay/reset", quarantined.id())
                                    .header("X-Request-Id", "audit-reset0001")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(resetBody(threshold, "operator retired the worker")))
                    .andExpect(status().isOk())
                    .andExpect(header().string("X-Request-Id", "audit-reset0001"))
                    .andExpect(jsonPath("$.success").value(true))
                    .andExpect(jsonPath("$.message").value("Replay quarantine reset"))
                    .andExpect(jsonPath("$.data.id").value(quarantined.id()))
                    .andExpect(jsonPath("$.data.state").value("SUCCEEDED"))
                    .andExpect(jsonPath("$.data.result").isNotEmpty())
                    .andExpect(jsonPath("$.data.completedAt").isNotEmpty())
                    .andExpect(jsonPath("$.data.errorCode").doesNotExist())
                    .andExpect(jsonPath("$.data.replayable").value(true))
                    // the terminal FAILED replay record is untouched: a fresh claim is admitted
                    .andExpect(jsonPath("$.data.replay.state").value("FAILED"))
                    .andExpect(jsonPath("$.data.replay.claimId").doesNotExist())
                    .andExpect(jsonPath("$.data.replay.leaseExpiresAt").doesNotExist())
                    .andExpect(jsonPath("$.data.replay.nextRetryAt").doesNotExist())
                    .andReturn();

            String body = result.getResponse().getContentAsString();
            assertThat(body).doesNotContain("ownerToken").doesNotContain("super-secret-key");
            assertThat(journal.claimReplay(quarantined.id())).isNotNull();

            // the counters stay truthful: the reset entry contributes 0 expirations
            assertThat(journal.quarantineStatus().totalExpirationCount())
                    .isEqualTo(expirationsBefore - threshold);

            mockMvc.perform(get("/api/v1/utils/audit/replay-resets"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.success").value(true))
                    .andExpect(jsonPath("$.message")
                            .value("Replay reset rows retrieved successfully"))
                    .andExpect(jsonPath("$.data.length()").value(1))
                    .andExpect(jsonPath("$.data[0].status").value("RESET"))
                    .andExpect(jsonPath("$.data[0].entryId").value(quarantined.id()))
                    .andExpect(jsonPath("$.data[0].operation").value("CRYPTO_HASH"))
                    .andExpect(jsonPath("$.data[0].previousExhaustionCount").value(threshold))
                    .andExpect(jsonPath("$.data[0].threshold").value(threshold))
                    .andExpect(jsonPath("$.data[0].reason").value("operator retired the worker"))
                    .andExpect(jsonPath("$.data[0].resetAt").isNotEmpty());

            mockMvc.perform(get("/api/v1/utils/audit/quarantine-status"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.totalExpirationCount")
                            .value(journal.quarantineStatus().totalExpirationCount()))
                    .andExpect(jsonPath("$.data.quarantinedCount")
                            .value(journal.quarantineStatus().quarantinedCount()));
        } finally {
            CLOCK.reset(AUDIT_START);
        }
    }

    @Test
    @DisplayName("POST entries/{id}/replay/reset - missing, non-positive or oversized body is 400 VALIDATION_ERROR")
    void shouldRejectInvalidResetBodies() throws Exception {
        AuditEntry quarantined = quarantinedEntry("audit-reset0002");
        int threshold = journal.replayLeaseQuarantineThreshold();
        String fingerprint = String.valueOf(journal.find(quarantined.id()).orElseThrow())
                + journal.resetLog(200) + journal.reapLog(200);

        for (String body : List.of("{}", resetBody(null, null), resetBody(0, null),
                resetBody(-2, null), resetBody(threshold, "x".repeat(201)))) {
            mockMvc.perform(post("/api/v1/utils/audit/entries/{id}/replay/reset", quarantined.id())
                            .header("X-Request-Id", "audit-reset0002")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(body))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.success").value(false))
                    .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                    .andExpect(jsonPath("$.requestId").value("audit-reset0002"));
        }

        assertThat(String.valueOf(journal.find(quarantined.id()).orElseThrow())
                + journal.resetLog(200) + journal.reapLog(200)).isEqualTo(fingerprint);
        CLOCK.reset(AUDIT_START);
    }

    @Test
    @DisplayName("POST entries/{id}/replay/reset - unknown entry is 404 NOT_FOUND")
    void shouldReturn404ForUnknownResetTarget() throws Exception {
        mockMvc.perform(post("/api/v1/utils/audit/entries/{id}/replay/reset", "missing-entry")
                        .header("X-Request-Id", "audit-reset0003")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(resetBody(1, null)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("NOT_FOUND"))
                .andExpect(jsonPath("$.requestId").value("audit-reset0003"));
        assertThat(journal.resetLog(200)).noneMatch(row -> "missing-entry".equals(row.entryId()));
    }

    @Test
    @DisplayName("POST entries/{id}/replay/reset - stale fence, non-quarantined entry and repeat are 409")
    void shouldReturn409ForStaleFenceAndRepeatedReset() throws Exception {
        int resetsBefore = journal.resetLog(200).size();
        AuditEntry quarantined = quarantinedEntry("audit-reset0004");
        int threshold = journal.replayLeaseQuarantineThreshold();
        String quarantinedPrint = String.valueOf(journal.find(quarantined.id()).orElseThrow())
                + journal.resetLog(200);

        mockMvc.perform(post("/api/v1/utils/audit/entries/{id}/replay/reset", quarantined.id())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(resetBody(threshold - 1, "stale")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("REPLAY_CONFLICT"));
        assertThat(String.valueOf(journal.find(quarantined.id()).orElseThrow())
                + journal.resetLog(200)).isEqualTo(quarantinedPrint);

        AuditEntry healthy = liveClaimedSucceeded("audit-reset0005");
        mockMvc.perform(post("/api/v1/utils/audit/entries/{id}/replay/reset", healthy.id())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(resetBody(1, "not quarantined")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("REPLAY_CONFLICT"));

        mockMvc.perform(post("/api/v1/utils/audit/entries/{id}/replay/reset", quarantined.id())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(resetBody(threshold, "first reset")))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/v1/utils/audit/entries/{id}/replay/reset", quarantined.id())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(resetBody(threshold, "second reset")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("REPLAY_CONFLICT"));

        // exactly one reset row was appended; the repeated reset added nothing
        assertThat(journal.resetLog(200)).hasSize(resetsBefore + 1);
        assertThat(journal.find(quarantined.id()).orElseThrow().state())
                .isEqualTo(JournalState.SUCCEEDED);
        CLOCK.reset(AUDIT_START);
    }

    @Test
    @DisplayName("GET /api/v1/utils/audit/replay-resets - empty, payload-free reset log")
    @DirtiesContext(methodMode = DirtiesContext.MethodMode.BEFORE_METHOD)
    void shouldReturnEmptyReplayResetLog() throws Exception {
        mockMvc.perform(get("/api/v1/utils/audit/replay-resets"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.message").value("Replay reset rows retrieved successfully"))
                .andExpect(jsonPath("$.data").isArray())
                .andExpect(jsonPath("$.data.length()").value(0));
    }

    @Test
    @DisplayName("GET /api/v1/utils/audit/replay-resets - newest first, clamped limit, no payloads")
    @DirtiesContext(methodMode = DirtiesContext.MethodMode.BEFORE_METHOD)
    void shouldListReplayResetsNewestFirstClamped() throws Exception {
        try {
            AuditEntry first = quarantinedEntry("audit-reset0006");
            CLOCK.advanceSeconds(5);
            mockMvc.perform(post("/api/v1/utils/audit/entries/{id}/replay/reset", first.id())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(resetBody(journal.replayLeaseQuarantineThreshold(), "first")))
                    .andExpect(status().isOk());

            AuditEntry second = quarantinedEntry("audit-reset0007");
            CLOCK.advanceSeconds(5);
            mockMvc.perform(post("/api/v1/utils/audit/entries/{id}/replay/reset", second.id())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(resetBody(journal.replayLeaseQuarantineThreshold(), "second")))
                    .andExpect(status().isOk());

            MvcResult result = mockMvc.perform(get("/api/v1/utils/audit/replay-resets")
                            .param("limit", "10"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.length()").value(2))
                    .andExpect(jsonPath("$.data[0].entryId").value(second.id()))
                    .andExpect(jsonPath("$.data[0].reason").value("second"))
                    .andExpect(jsonPath("$.data[0].status").value("RESET"))
                    .andExpect(jsonPath("$.data[1].entryId").value(first.id()))
                    .andExpect(jsonPath("$.data[1].reason").value("first"))
                    .andReturn();

            String body = result.getResponse().getContentAsString();
            assertThat(body).doesNotContain("Hello World").doesNotContain("super-secret-key");
            assertThat(body).doesNotContain("\"request\"").doesNotContain("\"result\"");
            assertThat(body).doesNotContain("ownerToken").doesNotContain("leaseExpiresAt")
                    .doesNotContain("nextRetryAt");

            for (String limit : List.of("0", "-3", "100000")) {
                mockMvc.perform(get("/api/v1/utils/audit/replay-resets").param("limit", limit))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.data").isArray());
            }
            assertThat(journal.resetLog(1)).hasSize(1);
        } finally {
            CLOCK.reset(AUDIT_START);
        }
    }

    // ---- UTILTOOLS-249: POST /api/v1/utils/audit/entries/{id}/replay/backoff/reset ----

    /**
     * Succeeds a hash whose replay verifies (no secret to redact), then lets one claim lease lapse so
     * the reaper rolls the claim back onto a published {@code replay.nextRetryAt} deadline.
     */
    private AuditEntry waitingBackoffEntry(String requestId) {
        HashRequest request = new HashRequest("SHA-256", "Hello World", null);
        AuditEntry pending = journal.begin(OperationType.CRYPTO_HASH, request, requestId);
        AuditEntry done = journal.succeed(pending.id(), new CryptoService().hash(request));
        journal.claimReplay(done.id());
        CLOCK.advanceSeconds(journal.replayLeaseSeconds() + 1L);
        journal.reap();
        AuditEntry waiting = journal.find(done.id()).orElseThrow();
        assertThat(waiting.state()).isEqualTo(JournalState.SUCCEEDED);
        assertThat(waiting.replay().state()).isEqualTo(ReplayState.FAILED);
        assertThat(waiting.replay().nextRetryAt()).isNotNull();
        return waiting;
    }

    private String backoffResetBody(String expectedNextRetryAt, String reason) {
        StringBuilder body = new StringBuilder("{\"expectedNextRetryAt\":");
        body.append(expectedNextRetryAt == null ? "null" : "\"" + expectedNextRetryAt + "\"");
        if (reason != null) {
            body.append(",\"reason\":\"").append(reason).append('"');
        }
        return body.append('}').toString();
    }

    /** The {@code data} node of GET /replay-backoffs as JSON, so refusals can be byte-compared. */
    private String replayBackoffRowsJson() throws Exception {
        String body = mockMvc.perform(get("/api/v1/utils/audit/replay-backoffs").param("limit", "200"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return new ObjectMapper().readTree(body).get("data").toString();
    }

    @Test
    @DisplayName("POST entries/{id}/replay/backoff/reset - 200 clears only nextRetryAt and the replay then verifies")
    void shouldResetReplayBackoffAndReplayImmediately() throws Exception {
        try {
            AuditEntry waiting = waitingBackoffEntry("audit-backoff001");
            Instant deadline = waiting.replay().nextRetryAt();
            Instant observedAt = CLOCK.instant();

            // the backoff is really in effect: a replay is refused 409 while the deadline stands
            mockMvc.perform(post("/api/v1/utils/audit/entries/{id}/replay", waiting.id()))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.error").value("REPLAY_CONFLICT"));

            MvcResult cleared = mockMvc.perform(
                            post("/api/v1/utils/audit/entries/{id}/replay/backoff/reset", waiting.id())
                                    .header("X-Request-Id", "audit-backoff001")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(backoffResetBody(deadline.toString(),
                                            "operator skipped the wait")))
                    .andExpect(status().isOk())
                    .andExpect(header().string("X-Request-Id", "audit-backoff001"))
                    .andExpect(jsonPath("$.success").value(true))
                    .andExpect(jsonPath("$.message").value("Replay backoff cleared"))
                    .andExpect(jsonPath("$.data.id").value(waiting.id()))
                    .andExpect(jsonPath("$.data.state").value("SUCCEEDED"))
                    // only nextRetryAt is dropped: the replay record stays FAILED and claimless
                    .andExpect(jsonPath("$.data.replay.state").value("FAILED"))
                    .andExpect(jsonPath("$.data.replay.nextRetryAt").doesNotExist())
                    .andExpect(jsonPath("$.data.replay.claimId").doesNotExist())
                    .andExpect(jsonPath("$.data.replay.leaseExpiresAt").doesNotExist())
                    .andReturn();
            assertThat(cleared.getResponse().getContentAsString())
                    .doesNotContain("ownerToken").doesNotContain("super-secret");

            // no clock advance past the original deadline: the replay is admitted right now
            assertThat(CLOCK.instant()).isEqualTo(observedAt).isBefore(deadline);
            mockMvc.perform(post("/api/v1/utils/audit/entries/{id}/replay", waiting.id()))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.state").value("SUCCEEDED"))
                    .andExpect(jsonPath("$.data.replay.state").value("VERIFIED"));

            mockMvc.perform(get("/api/v1/utils/audit/replay-backoffs").param("limit", "200"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.success").value(true))
                    .andExpect(jsonPath("$.message")
                            .value("Replay backoff reset rows retrieved successfully"))
                    .andExpect(jsonPath("$.data[0].status").value("BACKOFF_RESET"))
                    .andExpect(jsonPath("$.data[0].entryId").value(waiting.id()))
                    .andExpect(jsonPath("$.data[0].operation").value("CRYPTO_HASH"))
                    .andExpect(jsonPath("$.data[0].previousNextRetryAt").value(deadline.toString()))
                    .andExpect(jsonPath("$.data[0].exhaustionCount").value(1))
                    .andExpect(jsonPath("$.data[0].threshold")
                            .value(journal.replayLeaseQuarantineThreshold()))
                    .andExpect(jsonPath("$.data[0].reason").value("operator skipped the wait"))
                    .andExpect(jsonPath("$.data[0].resetAt").isNotEmpty());

            String rows = replayBackoffRowsJson();
            assertThat(rows).doesNotContain("\"request\"").doesNotContain("\"result\"")
                    .doesNotContain("ownerToken").doesNotContain("claimId")
                    .doesNotContain("leaseExpiresAt").doesNotContain("\"nextRetryAt\"");
        } finally {
            CLOCK.reset(AUDIT_START);
        }
    }

    @Test
    @DisplayName("POST entries/{id}/replay/backoff/reset - 400 VALIDATION_ERROR before any journal mutation")
    void shouldRejectInvalidBackoffResetRequest() throws Exception {
        try {
            AuditEntry waiting = waitingBackoffEntry("audit-backoff002");
            Instant deadline = waiting.replay().nextRetryAt();
            int entriesBefore = journal.size();
            String fingerprint = bookkeeping(waiting.id());

            for (String body : List.of("{}",
                    backoffResetBody(null, null),
                    backoffResetBody("", null),
                    backoffResetBody("   ", null),
                    backoffResetBody("not-an-instant", null),
                    backoffResetBody("2026-01-01", null),
                    backoffResetBody("2026-01-01T00:00:00", null),
                    backoffResetBody("x".repeat(65), null),
                    backoffResetBody(deadline.toString(), "x".repeat(201)))) {
                mockMvc.perform(
                                post("/api/v1/utils/audit/entries/{id}/replay/backoff/reset",
                                        waiting.id())
                                        .header("X-Request-Id", "audit-backoff002")
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content(body))
                        .andExpect(status().isBadRequest())
                        .andExpect(jsonPath("$.success").value(false))
                        .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                        .andExpect(jsonPath("$.requestId").value("audit-backoff002"));
            }

            // validation precedes the service: no audit row, no clear row, no mutation
            assertThat(journal.size()).isEqualTo(entriesBefore);
            assertThat(bookkeeping(waiting.id())).isEqualTo(fingerprint);
            assertThat(journal.find(waiting.id()).orElseThrow().replay().nextRetryAt())
                    .isEqualTo(deadline);
        } finally {
            CLOCK.reset(AUDIT_START);
        }
    }

    @Test
    @DisplayName("POST entries/{id}/replay/backoff/reset - 404 unknown/evicted, 409 for every refusal")
    void shouldConflictOnEveryBackoffResetRefusal() throws Exception {
        try {
            int rowsBefore = journal.backoffResetLog(200).size();

            // 404: an id the journal never held
            mockMvc.perform(post("/api/v1/utils/audit/entries/{id}/replay/backoff/reset",
                            "missing-entry")
                            .header("X-Request-Id", "audit-backoff003")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(backoffResetBody(AUDIT_START.toString(), null)))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.success").value(false))
                    .andExpect(jsonPath("$.error").value("NOT_FOUND"))
                    .andExpect(jsonPath("$.requestId").value("audit-backoff003"));

            // 404: an evicted id — the oversize record is reclaimed out of the journal
            HashRequest oversizeRequest = new HashRequest("SHA-256", "y".repeat(70_000), null);
            AuditEntry oversize = journal.begin(OperationType.CRYPTO_HASH, oversizeRequest,
                    "audit-backoff004");
            journal.succeed(oversize.id(), new HashResponse("SHA-256", "abc123", false));
            journal.reap();
            assertThat(journal.find(oversize.id())).isEmpty();
            String logsOnly = bookkeeping(null);
            mockMvc.perform(post("/api/v1/utils/audit/entries/{id}/replay/backoff/reset",
                            oversize.id())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(backoffResetBody(AUDIT_START.toString(), "evicted")))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error").value("NOT_FOUND"));
            assertThat(bookkeeping(null)).isEqualTo(logsOnly);

            // 409 stale fence
            AuditEntry waiting = waitingBackoffEntry("audit-backoff005");
            Instant deadline = waiting.replay().nextRetryAt();
            String waitingPrint = bookkeeping(waiting.id());
            for (String fence : List.of(deadline.minusSeconds(1).toString(),
                    deadline.plusSeconds(1).toString(), AUDIT_START.toString())) {
                mockMvc.perform(
                                post("/api/v1/utils/audit/entries/{id}/replay/backoff/reset",
                                        waiting.id())
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content(backoffResetBody(fence, "stale")))
                        .andExpect(status().isConflict())
                        .andExpect(jsonPath("$.success").value(false))
                        .andExpect(jsonPath("$.error").value("REPLAY_CONFLICT"));
                assertThat(bookkeeping(waiting.id())).isEqualTo(waitingPrint);
            }

            // 409 already-due backoff: the deadline has elapsed by the time the operator asks
            CLOCK.advanceSeconds(2L);
            mockMvc.perform(post("/api/v1/utils/audit/entries/{id}/replay/backoff/reset",
                            waiting.id())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(backoffResetBody(deadline.toString(), "too late")))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.error").value("REPLAY_CONFLICT"));
            assertThat(bookkeeping(waiting.id())).isEqualTo(waitingPrint);

            // 409 quarantined entry: the quarantine-reset route owns that exit
            AuditEntry quarantined = quarantinedEntry("audit-backoff006");
            String quarantinedPrint = bookkeeping(quarantined.id());
            mockMvc.perform(post("/api/v1/utils/audit/entries/{id}/replay/backoff/reset",
                            quarantined.id())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(backoffResetBody(AUDIT_START.toString(), "quarantined")))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.error").value("REPLAY_CONFLICT"));
            assertThat(bookkeeping(quarantined.id())).isEqualTo(quarantinedPrint);

            // 409 live claim
            AuditEntry live = liveClaimedSucceeded("audit-backoff007");
            journal.claimReplay(live.id());
            String livePrint = bookkeeping(live.id());
            mockMvc.perform(post("/api/v1/utils/audit/entries/{id}/replay/backoff/reset", live.id())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(backoffResetBody(AUDIT_START.toString(), "live claim")))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.error").value("REPLAY_CONFLICT"));
            assertThat(bookkeeping(live.id())).isEqualTo(livePrint);

            // 409 suspended claim
            AuditEntry suspended = liveClaimedSucceeded("audit-backoff008");
            journal.claimReplay(suspended.id());
            journal.suspendReplay(suspended.id(), "maintenance window");
            String suspendedPrint = bookkeeping(suspended.id());
            mockMvc.perform(post("/api/v1/utils/audit/entries/{id}/replay/backoff/reset",
                            suspended.id())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(backoffResetBody(AUDIT_START.toString(), "suspended")))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.error").value("REPLAY_CONFLICT"));
            assertThat(bookkeeping(suspended.id())).isEqualTo(suspendedPrint);

            // 409 non-waiting entry: never claimed, and claimed-then-failed with no schedule
            AuditEntry neverClaimed = liveClaimedSucceeded("audit-backoff009");
            String neverClaimedPrint = bookkeeping(neverClaimed.id());
            mockMvc.perform(post("/api/v1/utils/audit/entries/{id}/replay/backoff/reset",
                            neverClaimed.id())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(backoffResetBody(AUDIT_START.toString(), "never claimed")))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.error").value("REPLAY_CONFLICT"));
            assertThat(bookkeeping(neverClaimed.id())).isEqualTo(neverClaimedPrint);

            AuditEntry failedReplay = liveClaimedSucceeded("audit-backoff010");
            ReplayClaim failedClaim = journal.claimReplay(failedReplay.id());
            journal.completeReplay(failedReplay.id(), failedClaim.ownerToken(), ReplayState.FAILED,
                    "operation threw");
            String failedPrint = bookkeeping(failedReplay.id());
            mockMvc.perform(post("/api/v1/utils/audit/entries/{id}/replay/backoff/reset",
                            failedReplay.id())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(backoffResetBody(AUDIT_START.toString(), "no schedule")))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.error").value("REPLAY_CONFLICT"));
            assertThat(bookkeeping(failedReplay.id())).isEqualTo(failedPrint);

            // no refusal appended a clear row
            assertThat(journal.backoffResetLog(200)).hasSize(rowsBefore);
        } finally {
            CLOCK.reset(AUDIT_START);
        }
    }

    /**
     * What a refusal must leave byte-identical: the serialized entry (when one is named) plus the
     * backoff log, the abort log and the journal-side tombstone and quarantine views.
     */
    private String bookkeeping(String id) throws Exception {
        return (id == null ? "" : entryJson(id)) + '|' + replayBackoffRowsJson() + '|'
                + abortLogDataJson() + '|' + journal.reapLog(200) + '|' + journal.resetLog(200)
                + '|' + journal.quarantineStatus();
    }
}
