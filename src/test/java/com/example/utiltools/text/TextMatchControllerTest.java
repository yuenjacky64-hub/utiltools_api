package com.example.utiltools.text;

import com.example.utiltools.audit.AuditTestSupport;
import com.example.utiltools.audit.controller.AuditController;
import com.example.utiltools.audit.model.AuditEntry;
import com.example.utiltools.audit.model.OperationType;
import com.example.utiltools.audit.service.AuditJournalService;
import com.example.utiltools.audit.service.AuditReplayService;
import com.example.utiltools.audit.service.AuditedOperations;
import com.example.utiltools.common.GlobalExceptionHandler;
import com.example.utiltools.crypto.service.CryptoService;
import com.example.utiltools.datetime.service.DateTimeService;
import com.example.utiltools.json.service.JsonService;
import com.example.utiltools.resilience.ResilienceConfig;
import com.example.utiltools.text.controller.TextController;
import com.example.utiltools.text.service.TextService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * HTTP contract of {@code POST /api/v1/utils/text/matches} (REQ-04, REQ-05, REQ-07): the success
 * envelope, both {@code 400} bands, the {@code 422 REGEX_TIMEOUT} band and the journal/replay cycle.
 */
@WebMvcTest({TextController.class, AuditController.class})
@Import({AuditTestSupport.class, AuditJournalService.class, AuditedOperations.class, AuditReplayService.class,
        CryptoService.class, DateTimeService.class, JsonService.class, TextService.class,
        GlobalExceptionHandler.class, ResilienceConfig.class})
@TestPropertySource(properties = {"utiltools.audit.max-entries=200", "utiltools.audit.max-replay-bytes=65536"})
class TextMatchControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private AuditJournalService journal;

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    @DisplayName("POST /api/v1/utils/text/matches - answers 200 with the standard envelope and code-point spans")
    void shouldAnswer200WithStandardEnvelope() throws Exception {
        mockMvc.perform(post("/api/v1/utils/text/matches")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                    "text": "due 2026-12-31, also 2027-01-15",
                                    "pattern": "\\\\d{4}-\\\\d{2}-\\\\d{2}"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.message").value("Text matches extracted successfully"))
                .andExpect(jsonPath("$.data.matches.length()").value(2))
                .andExpect(jsonPath("$.data.matches[0].value").value("2026-12-31"))
                .andExpect(jsonPath("$.data.matches[0].startCodePoint").value(4))
                .andExpect(jsonPath("$.data.matches[0].endCodePoint").value(14))
                .andExpect(jsonPath("$.data.matches[1].value").value("2027-01-15"))
                .andExpect(jsonPath("$.data.totalMatches").value(2))
                .andExpect(jsonPath("$.data.truncated").value(false))
                .andExpect(jsonPath("$.data.caseSensitive").value(true));

        // caseInsensitive=true is echoed as caseSensitive=false and reports every folded occurrence.
        mockMvc.perform(post("/api/v1/utils/text/matches")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"text": "foo Foo FOO", "pattern": "foo", "caseInsensitive": true}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.matches.length()").value(3))
                .andExpect(jsonPath("$.data.totalMatches").value(3))
                .andExpect(jsonPath("$.data.truncated").value(false))
                .andExpect(jsonPath("$.data.caseSensitive").value(false));
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/matches - blank, oversized and non-compiling patterns answer 400")
    void shouldAnswer400ForBlankOversizedAndInvalidPatterns() throws Exception {
        // Bean validation: blank pattern, answered VALIDATION_ERROR and never journalled.
        mockMvc.perform(post("/api/v1/utils/text/matches")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"text": "abc", "pattern": "   "}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.message").value("Validation failed"))
                .andExpect(jsonPath("$.details", hasItem("pattern is required")));

        // Bean validation: a 513-character pattern is over the 512 bound.
        String body = objectMapper.writeValueAsString(java.util.Map.of(
                "text", "abc", "pattern", "a".repeat(513)));
        mockMvc.perform(post("/api/v1/utils/text/matches")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.message").value("Validation failed"));

        // Service-level: a pattern that does not compile is a 400 BAD_REQUEST, never a 422.
        mockMvc.perform(post("/api/v1/utils/text/matches")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"text": "abc", "pattern": "a("}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.message").value(containsString("Invalid regex pattern 'a('")));

        // limit / timeoutMs bounds are bean validation too.
        mockMvc.perform(post("/api/v1/utils/text/matches")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"text": "abc", "pattern": "a", "limit": 0}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details", hasItem("limit must be at least 1")));
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/matches - an exhausted budget answers 422 REGEX_TIMEOUT with details.timeoutMs")
    void shouldAnswer422RegexTimeoutWithTimeoutDetails() throws Exception {
        String body = objectMapper.writeValueAsString(java.util.Map.of(
                "text", "a".repeat(1999) + "!", "pattern", "(a+)+$", "timeoutMs", 1));

        mockMvc.perform(post("/api/v1/utils/text/matches")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("REGEX_TIMEOUT"))
                .andExpect(jsonPath("$.details.timeoutMs").value(1));

        mockMvc.perform(get("/api/v1/utils/audit/entries"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].operation").value("TEXT_REGEX_MATCHES"))
                .andExpect(jsonPath("$.data[0].state").value("FAILED"))
                .andExpect(jsonPath("$.data[0].errorCode").value("REGEX_TIMEOUT"));
    }

    @Test
    @DisplayName("a matches call is journalled as TEXT_REGEX_MATCHES and replays as VERIFIED without a new entry")
    void shouldJournalAndReplayVerified() throws Exception {
        mockMvc.perform(post("/api/v1/utils/text/matches")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"text": "a1 b2 c3", "pattern": "\\\\d", "limit": 2}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.matches.length()").value(2))
                .andExpect(jsonPath("$.data.totalMatches").value(3))
                .andExpect(jsonPath("$.data.truncated").value(true));

        MvcResult entries = mockMvc.perform(get("/api/v1/utils/audit/entries"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].operation").value("TEXT_REGEX_MATCHES"))
                .andExpect(jsonPath("$.data[0].state").value("SUCCEEDED"))
                .andExpect(jsonPath("$.data[0].result.totalMatches").value(3))
                .andExpect(jsonPath("$.data[0].result.truncated").value(true))
                .andReturn();

        JsonNode entry = objectMapper.readTree(entries.getResponse().getContentAsString()).get("data").get(0);
        String id = entry.get("id").asText();
        AuditEntry before = journal.find(id).orElseThrow();
        Instant completedAt = before.completedAt();
        int sizeBefore = journal.size();

        mockMvc.perform(post("/api/v1/utils/audit/entries/{id}/replay", id))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.operation").value("TEXT_REGEX_MATCHES"))
                .andExpect(jsonPath("$.data.state").value("SUCCEEDED"))
                .andExpect(jsonPath("$.data.result.matches[0].value").value("1"))
                .andExpect(jsonPath("$.data.result.matches[0].startCodePoint").value(1))
                .andExpect(jsonPath("$.data.result.matches[0].endCodePoint").value(2))
                .andExpect(jsonPath("$.data.result.totalMatches").value(3))
                .andExpect(jsonPath("$.data.result.truncated").value(true))
                .andExpect(jsonPath("$.data.result.caseSensitive").value(true))
                .andExpect(jsonPath("$.data.replay.state").value("VERIFIED"))
                .andExpect(jsonPath("$.data.replay.detail").value("results match"));

        AuditEntry after = journal.find(id).orElseThrow();
        assertThat(after.operation()).isEqualTo(OperationType.TEXT_REGEX_MATCHES);
        assertThat(after.completedAt()).isEqualTo(completedAt);
        assertThat(after.result()).isEqualTo(before.result());
        assertThat(journal.size()).isEqualTo(sizeBefore);
    }
}
