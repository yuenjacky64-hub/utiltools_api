package com.example.utiltools.json;

import com.example.utiltools.audit.AuditTestSupport;
import com.example.utiltools.audit.controller.AuditController;
import com.example.utiltools.audit.service.AuditJournalService;
import com.example.utiltools.audit.service.AuditReplayService;
import com.example.utiltools.audit.service.AuditedOperations;
import com.example.utiltools.common.GlobalExceptionHandler;
import com.example.utiltools.crypto.service.CryptoService;
import com.example.utiltools.datetime.service.DateTimeService;
import com.example.utiltools.json.controller.JsonController;
import com.example.utiltools.json.service.JsonService;
import com.example.utiltools.resilience.ResilienceConfig;
import com.example.utiltools.text.service.TextService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Route-level proof for the 4096-character {@code jsonPath} bound on
 * {@code POST /api/v1/utils/json/query}: an oversized path is refused by bean validation with 400
 * {@code VALIDATION_ERROR} before the service runs (so the audit journal is untouched), while a
 * blank path keeps its existing message and a valid path still returns its query result.
 */
@WebMvcTest({JsonController.class, AuditController.class})
@Import({AuditTestSupport.class, AuditJournalService.class, AuditedOperations.class, AuditReplayService.class,
        CryptoService.class, DateTimeService.class,
        JsonService.class, TextService.class, GlobalExceptionHandler.class, ResilienceConfig.class})
@TestPropertySource(properties = {"utiltools.audit.max-entries=200", "utiltools.audit.max-replay-bytes=65536"})
@DisplayName("JSON query jsonPath bound - controller route")
class JsonQueryPathBoundControllerTest {

    private static final int CAP = 4096;
    private static final String QUERY_PATH = "/api/v1/utils/json/query";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Autowired
    private MockMvc mockMvc;

    /** A path-shaped string of exactly {@code length} characters. */
    private static String pathOf(int length) {
        return "$." + "a".repeat(length - 2);
    }

    private static String rawBody(String... pairs) {
        ObjectNode node = MAPPER.createObjectNode();
        for (int i = 0; i < pairs.length; i += 2) {
            node.put(pairs[i], pairs[i + 1]);
        }
        return node.toString();
    }

    @Test
    @DisplayName("shouldReturn400ValidationErrorAndAppendNoAuditEntryForOversizedJsonPath")
    void shouldReturn400ValidationErrorAndAppendNoAuditEntryForOversizedJsonPath() throws Exception {
        String over = pathOf(CAP + 1);
        assertThat(over).hasSize(CAP + 1);

        int before = auditEntryCount();

        mockMvc.perform(post(QUERY_PATH)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(rawBody("json", "{\"k\":1}", "jsonPath", over)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details[0]", containsString("jsonPath must be at most 4096 characters")))
                .andExpect(jsonPath("$.data").doesNotExist());

        assertThat(auditEntryCount())
                .as("the rejected request must not append an audit entry")
                .isEqualTo(before);
    }

    @Test
    @DisplayName("shouldKeepBlankJsonPathValidationError")
    void shouldKeepBlankJsonPathValidationError() throws Exception {
        mockMvc.perform(post(QUERY_PATH)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(rawBody("json", "{\"k\":1}", "jsonPath", "   ")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details[0]", containsString("jsonPath expression is required")));
    }

    @Test
    @DisplayName("shouldStillReturnQueryResultForValidJsonPath")
    void shouldStillReturnQueryResultForValidJsonPath() throws Exception {
        mockMvc.perform(post(QUERY_PATH)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(rawBody("json", "{\"items\":[10,20,30]}", "jsonPath", "$.items[1]")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.result").value(20));
    }

    private int auditEntryCount() throws Exception {
        String entries = mockMvc.perform(get("/api/v1/utils/audit/entries"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return MAPPER.readTree(entries).path("data").size();
    }
}
