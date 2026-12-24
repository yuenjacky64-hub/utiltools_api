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
import java.util.ArrayList;
import java.util.List;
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
 * Route-level proof for the 1,000,000-character document bound on the ten older JSON routes:
 * oversized documents are refused by bean validation with 400 {@code VALIDATION_ERROR} before the
 * service runs (so the audit journal is untouched), while a service-legal document of exactly
 * 1,000,000 characters is still accepted.
 */
@WebMvcTest({JsonController.class, AuditController.class})
@Import({AuditTestSupport.class, AuditJournalService.class, AuditedOperations.class, AuditReplayService.class,
        CryptoService.class, DateTimeService.class,
        JsonService.class, TextService.class, GlobalExceptionHandler.class, ResilienceConfig.class})
@TestPropertySource(properties = {"utiltools.audit.max-entries=200", "utiltools.audit.max-replay-bytes=65536"})
@DisplayName("JSON document bound - controller routes")
class JsonDocumentBoundControllerTest {

    private static final int CAP = 1_000_000;
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String PATCH_OPERATIONS =
            "[{\"op\":\"add\",\"path\":\"/b\",\"value\":1}]";

    @Autowired
    private MockMvc mockMvc;

    /**
     * One route POST under test. {@code body} builds the request JSON for the supplied document
     * value; {@code journalled} records whether the route appends an audit-journal entry today.
     */
    private record RouteCase(
            String label,
            String path,
            java.util.function.Function<String, String> body,
            String overMessage,
            boolean journalled) {}

    /** A syntactically valid JSON object of exactly {@code length} characters. */
    private static String document(int length, char filler) {
        return "{\"k\":\"" + String.valueOf(filler).repeat(length - 8) + "\"}";
    }

    private static String rawBody(String... pairs) {
        ObjectNode node = MAPPER.createObjectNode();
        for (int i = 0; i < pairs.length; i += 2) {
            node.put(pairs[i], pairs[i + 1]);
        }
        return node.toString();
    }

    private static String patchBody(String json, String operationsJson) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("json", json);
        try {
            node.set("operations", MAPPER.readTree(operationsJson));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        return node.toString();
    }

    /** All ten routes; pair routes appear once per bounded document field (13 fields in total). */
    private static List<RouteCase> routeCases() {
        List<RouteCase> cases = new ArrayList<>();
        cases.add(new RouteCase("POST /json/format - json", "/api/v1/utils/json/format",
                doc -> rawBody("json", doc), "json string must be at most 1000000 characters", true));
        cases.add(new RouteCase("POST /json/validate - json", "/api/v1/utils/json/validate",
                doc -> rawBody("json", doc), "json string must be at most 1000000 characters", true));
        cases.add(new RouteCase("POST /json/query - json", "/api/v1/utils/json/query",
                doc -> rawBody("json", doc, "jsonPath", "$.k"),
                "json content must be at most 1000000 characters", true));
        cases.add(new RouteCase("POST /json/flatten - json", "/api/v1/utils/json/flatten",
                doc -> rawBody("json", doc), "json content must be at most 1000000 characters", true));
        cases.add(new RouteCase("POST /json/unflatten - json", "/api/v1/utils/json/unflatten",
                doc -> rawBody("json", doc), "json content must be at most 1000000 characters", true));
        cases.add(new RouteCase("POST /json/merge-patch - json", "/api/v1/utils/json/merge-patch",
                doc -> rawBody("json", doc, "patch", "{}"),
                "json content must be at most 1000000 characters", true));
        cases.add(new RouteCase("POST /json/merge-patch - patch", "/api/v1/utils/json/merge-patch",
                doc -> rawBody("json", "{}", "patch", doc),
                "patch content must be at most 1000000 characters", true));
        // The /patch route is not journalled today (no JSON_PATCH operation), so its entry count is
        // trivially unchanged; the assertion is kept for all ten routes for uniformity.
        cases.add(new RouteCase("POST /json/patch - json", "/api/v1/utils/json/patch",
                doc -> patchBody(doc, PATCH_OPERATIONS),
                "json document must be at most 1000000 characters", false));
        cases.add(new RouteCase("POST /json/pointer - json", "/api/v1/utils/json/pointer",
                doc -> rawBody("json", doc, "pointer", "/k"),
                "json content must be at most 1000000 characters", true));
        cases.add(new RouteCase("POST /json/diff - jsonA", "/api/v1/utils/json/diff",
                doc -> rawBody("jsonA", doc, "jsonB", "{}"),
                "jsonA content must be at most 1000000 characters", true));
        cases.add(new RouteCase("POST /json/diff - jsonB", "/api/v1/utils/json/diff",
                doc -> rawBody("jsonA", "{}", "jsonB", doc),
                "jsonB content must be at most 1000000 characters", true));
        cases.add(new RouteCase("POST /json/patch/generate - jsonA", "/api/v1/utils/json/patch/generate",
                doc -> rawBody("jsonA", doc, "jsonB", "{}"),
                "jsonA content must be at most 1000000 characters", true));
        cases.add(new RouteCase("POST /json/patch/generate - jsonB", "/api/v1/utils/json/patch/generate",
                doc -> rawBody("jsonA", "{}", "jsonB", doc),
                "jsonB content must be at most 1000000 characters", true));
        return cases;
    }

    private static List<RouteCase> acceptedCases() {
        List<RouteCase> cases = new ArrayList<>();
        cases.add(new RouteCase("POST /json/format", "/api/v1/utils/json/format",
                doc -> rawBody("json", doc), "", true));
        cases.add(new RouteCase("POST /json/validate", "/api/v1/utils/json/validate",
                doc -> rawBody("json", doc), "", true));
        cases.add(new RouteCase("POST /json/query", "/api/v1/utils/json/query",
                doc -> rawBody("json", doc, "jsonPath", "$.k"), "", true));
        cases.add(new RouteCase("POST /json/flatten", "/api/v1/utils/json/flatten",
                doc -> rawBody("json", doc), "", true));
        cases.add(new RouteCase("POST /json/unflatten", "/api/v1/utils/json/unflatten",
                doc -> rawBody("json", doc), "", true));
        cases.add(new RouteCase("POST /json/merge-patch", "/api/v1/utils/json/merge-patch",
                doc -> rawBody("json", doc, "patch", "{}"), "", true));
        cases.add(new RouteCase("POST /json/patch", "/api/v1/utils/json/patch",
                doc -> patchBody(doc, PATCH_OPERATIONS), "", false));
        cases.add(new RouteCase("POST /json/pointer", "/api/v1/utils/json/pointer",
                doc -> rawBody("json", doc, "pointer", "/k"), "", true));
        cases.add(new RouteCase("POST /json/diff", "/api/v1/utils/json/diff",
                doc -> rawBody("jsonA", doc, "jsonB", doc.replace('a', 'b')), "", true));
        cases.add(new RouteCase("POST /json/patch/generate", "/api/v1/utils/json/patch/generate",
                doc -> rawBody("jsonA", doc, "jsonB", doc.replace('a', 'b')), "", true));
        return cases;
    }

    @Test
    @DisplayName("shouldReturn400ValidationErrorAndAppendNoAuditEntryForOversizedDocumentOnAllTenRoutes")
    void shouldRejectOversizedDocumentWithValidationErrorAndNoJournalEntry() throws Exception {
        String over = document(CAP + 1, 'a');
        assertThat(over.length()).isEqualTo(CAP + 1);

        for (RouteCase route : routeCases()) {
            int before = auditEntryCount();

            mockMvc.perform(post(route.path())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(route.body().apply(over)))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.success").value(false))
                    .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                    .andExpect(jsonPath("$.details[0]", containsString(route.overMessage())));

            int after = auditEntryCount();
            assertThat(after)
                    .as("%s must not append an audit entry (journalled today: %s)",
                            route.label(), route.journalled())
                    .isEqualTo(before);
        }
    }

    @Test
    @DisplayName("shouldReturn200ForServiceLegalDocumentOfExactlyOneMillionCharactersOnAllTenRoutes")
    void shouldAcceptDocumentOfExactlyOneMillionCharacters() throws Exception {
        String exact = document(CAP, 'a');
        assertThat(exact.length()).isEqualTo(CAP);

        for (RouteCase route : acceptedCases()) {
            mockMvc.perform(post(route.path())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(route.body().apply(exact)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.success").value(true));
        }
    }

    @Test
    @DisplayName("shouldLeaveAuditJournalSizeUnchangedForEveryOversizedRoute")
    void shouldNotJournalAnyOversizedValidationFailure() throws Exception {
        String over = document(CAP + 1, 'a');

        for (RouteCase route : routeCases()) {
            int before = auditEntryCount();
            mockMvc.perform(post(route.path())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(route.body().apply(over)))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));
            int after = auditEntryCount();

            // The /patch route appends no audit entry even for accepted requests today (no
            // JSON_PATCH audit operation), so its equality is trivially true rather than new proof.
            assertThat(after)
                    .as("pre-journal == post-journal for %s (journalled today: %s)",
                            route.label(), route.journalled())
                    .isEqualTo(before);
        }
    }

    private int auditEntryCount() throws Exception {
        String entries = mockMvc.perform(get("/api/v1/utils/audit/entries"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return MAPPER.readTree(entries).path("data").size();
    }
}
