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
 * Route-level proof that the optional {@code separator} on {@code POST /api/v1/utils/json/flatten}
 * and {@code POST /api/v1/utils/json/unflatten} is bounded at the request boundary: an omitted
 * separator and every separator of 1..8 characters are accepted, while a blank or over-8-character
 * separator is refused by bean validation with 400 {@code VALIDATION_ERROR} before
 * {@code AuditedOperations} opens a journal entry, so the audit journal is untouched.
 */
@WebMvcTest({JsonController.class, AuditController.class})
@Import({AuditTestSupport.class, AuditJournalService.class, AuditedOperations.class, AuditReplayService.class,
        CryptoService.class, DateTimeService.class,
        JsonService.class, TextService.class, GlobalExceptionHandler.class, ResilienceConfig.class})
@TestPropertySource(properties = {"utiltools.audit.max-entries=200", "utiltools.audit.max-replay-bytes=65536"})
@DisplayName("JSON separator bound - controller routes")
class JsonSeparatorBoundControllerTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String DOC = "{\"a\":1}";
    private static final String BLANK_MESSAGE = "separator must not be blank";
    private static final String OVER_MESSAGE = "separator must be at most 8 characters";

    @Autowired
    private MockMvc mockMvc;

    /** One separator route POST under test: the label and the mapped path. */
    private record RouteCase(String label, String path) {}

    private static List<RouteCase> routes() {
        List<RouteCase> cases = new ArrayList<>();
        cases.add(new RouteCase("POST /json/flatten", "/api/v1/utils/json/flatten"));
        cases.add(new RouteCase("POST /json/unflatten", "/api/v1/utils/json/unflatten"));
        return cases;
    }

    private static String body(String separator) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("json", DOC);
        if (separator != null) {
            node.put("separator", separator);
        }
        return node.toString();
    }

    @Test
    @DisplayName("shouldAcceptOmittedAndEightCharacterSeparatorOnBothRoutes")
    void shouldAcceptOmittedAndEightCharacterSeparatorOnBothRoutes() throws Exception {
        String exact = "abcd1234";
        assertThat(exact).hasSize(8);

        for (RouteCase route : routes()) {
            mockMvc.perform(post(route.path())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(body(null)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.success").value(true));

            mockMvc.perform(post(route.path())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(body(exact)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.success").value(true));
        }
    }

    @Test
    @DisplayName("shouldRejectBlankAndOverlongSeparatorsWithValidationErrorOnBothRoutes")
    void shouldRejectBlankAndOverlongSeparatorsWithValidationErrorOnBothRoutes() throws Exception {
        for (RouteCase route : routes()) {
            for (String separator : new String[] {"", "   "}) {
                mockMvc.perform(post(route.path())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(body(separator)))
                        .andExpect(status().isBadRequest())
                        .andExpect(jsonPath("$.success").value(false))
                        .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                        .andExpect(jsonPath("$.details[0]", containsString(BLANK_MESSAGE)));
            }

            String over = "abcdefghi";
            assertThat(over).hasSize(9);
            mockMvc.perform(post(route.path())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(body(over)))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.success").value(false))
                    .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                    .andExpect(jsonPath("$.details[0]", containsString(OVER_MESSAGE)));
        }
    }

    @Test
    @DisplayName("shouldNotJournalAnyRejectedSeparatorRequest")
    void shouldNotJournalAnyRejectedSeparatorRequest() throws Exception {
        // An accepted request does append a journal entry, so the equality below is real proof.
        for (RouteCase route : routes()) {
            int beforeAccepted = auditEntryCount();
            mockMvc.perform(post(route.path())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(body(null)))
                    .andExpect(status().isOk());
            assertThat(auditEntryCount())
                    .as("%s appends an audit entry for an accepted request", route.label())
                    .isEqualTo(beforeAccepted + 1);
        }

        for (RouteCase route : routes()) {
            for (String separator : new String[] {"", "   ", "abcdefghi"}) {
                int before = auditEntryCount();
                mockMvc.perform(post(route.path())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(body(separator)))
                        .andExpect(status().isBadRequest())
                        .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));
                int after = auditEntryCount();
                assertThat(after)
                        .as("%s must not append an audit entry for separator '%s'", route.label(), separator)
                        .isEqualTo(before);
            }
        }
    }

    private int auditEntryCount() throws Exception {
        String entries = mockMvc.perform(get("/api/v1/utils/audit/entries"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return MAPPER.readTree(entries).path("data").size();
    }
}
