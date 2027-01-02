package com.example.utiltools.contact;

import com.example.utiltools.common.GlobalExceptionHandler;
import com.example.utiltools.ratelimit.RateLimitProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * MockMvc surface of the per-client pending-admission budget (REQ-03 / REQ-06): the 429 refusal
 * envelope carries the two bounded integers only, and the read-only quarantine projection reports
 * the effective {@code max-pending-submissions-per-client} bound.
 *
 * <p>The refusal body is parsed as JSON so the assertion is on the emitted tree, not on a
 * substring match: {@code details} must hold exactly {@code limit} and {@code pending}, and no
 * client identity, submission id or submission payload may appear anywhere in the body.</p>
 */
@WebMvcTest(ContactController.class)
@Import(GlobalExceptionHandler.class)
@EnableConfigurationProperties(RateLimitProperties.class)
class ContactPendingBudgetControllerTest {

    private static final String BASE = "/api/v1/utils/contact/submissions";
    private static final String NAME = "Ada Lovelace";
    private static final String EMAIL = "ada@example.com";
    private static final String MESSAGE = "Saturday in June - is the venue step-free?";
    private static final String IDEMPOTENCY_KEY = "pending-budget-key-1";

    private static final String VALID_BODY = """
            {"name": "Ada Lovelace", "email": "ada@example.com",
             "message": "Saturday in June - is the venue step-free?",
             "idempotencyKey": "pending-budget-key-1"}""";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @MockBean
    private ContactSubmissionService service;

    /**
     * DOD-10 / REQ-03 / REQ-06: a submit refused by the per-client pending budget answers 429
     * {@code CONTACT_PENDING_LIMIT_EXCEEDED} with {@code details} holding exactly the effective
     * {@code limit} and the client's current {@code pending} count.
     */
    @Test
    @DisplayName("DOD-10: POST answers 429 CONTACT_PENDING_LIMIT_EXCEEDED carrying only limit and pending")
    void pendingLimitRefusalEnvelopeCarriesLimitAndPendingOnly() throws Exception {
        when(service.submit(any(ContactSubmissionRequest.class), anyString()))
                .thenThrow(new ContactPendingLimitExceededException(2, 2));

        MvcResult result = mockMvc.perform(post(BASE).contentType(MediaType.APPLICATION_JSON)
                        .content(VALID_BODY))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("CONTACT_PENDING_LIMIT_EXCEEDED"))
                .andExpect(jsonPath("$.details.limit").value(2))
                .andExpect(jsonPath("$.details.pending").value(2))
                // The quota sibling's detail key never leaks into this envelope.
                .andExpect(jsonPath("$.details.activeSubmissions").doesNotExist())
                .andExpect(jsonPath("$.details.id").doesNotExist())
                .andExpect(jsonPath("$.details.clientKey").doesNotExist())
                .andExpect(jsonPath("$.data").doesNotExist())
                .andReturn();

        String body = result.getResponse().getContentAsString();
        JsonNode details = objectMapper.readTree(body).get("details");
        List<String> detailNames = new ArrayList<>();
        details.fieldNames().forEachRemaining(detailNames::add);
        assertThat(detailNames).containsExactly("limit", "pending");
        assertThat(details.get("limit").isInt()).isTrue();
        assertThat(details.get("pending").isInt()).isTrue();

        // No client identity, submission id or payload field anywhere in the refusal body.
        assertThat(body).doesNotContain(NAME, EMAIL, MESSAGE, IDEMPOTENCY_KEY, "client");
        List<String> envelopeNames = new ArrayList<>();
        objectMapper.readTree(body).fieldNames().forEachRemaining(envelopeNames::add);
        assertThat(envelopeNames).containsExactly("success", "message", "error", "details",
                "timestamp", "requestId");

        verify(service, times(1)).submit(any(ContactSubmissionRequest.class), anyString());
        verify(service, never()).quarantineStatus();
        verify(service, never()).resume(anyString(), org.mockito.ArgumentMatchers.anyInt());
        verify(service, never()).retry(anyString());
    }

    /**
     * DOD-11 / REQ-06: the read-only projection reports the effective per-client pending ceiling as
     * {@code maxPendingSubmissionsPerClient} - the disabled default {@code 0} as well as a
     * configured value - next to the existing global pending gate and the
     * {@code maxDispatchingPerClient} cap, and polling it mutates nothing.
     */
    @Test
    @DisplayName("DOD-11: GET quarantine-status reports maxPendingSubmissionsPerClient for 0 and a configured value")
    void quarantineStatusReportsMaxPendingSubmissionsPerClient() throws Exception {
        when(service.quarantineStatus())
                .thenReturn(new ContactQuarantineStatusResponse(3, 0, 0, 2, 9, 2, 20, 2, 0, 0, 0));

        mockMvc.perform(get(BASE + "/quarantine-status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.pendingDispatchGate").value(9))
                .andExpect(jsonPath("$.data.maxDispatchingPerClient").value(2))
                .andExpect(jsonPath("$.data.maxPendingSubmissionsPerClient").value(0))
                .andExpect(jsonPath("$.data.id").doesNotExist())
                .andExpect(jsonPath("$.data.name").doesNotExist())
                .andExpect(jsonPath("$.data.email").doesNotExist())
                .andExpect(jsonPath("$.data.message").doesNotExist());

        // The configured value is projected verbatim, next to the gate it subdivides.
        when(service.quarantineStatus())
                .thenReturn(new ContactQuarantineStatusResponse(3, 0, 0, 1, 9, 1, 20, 2, 2, 0, 0));

        MvcResult configured = mockMvc.perform(get(BASE + "/quarantine-status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.maxPendingSubmissionsPerClient").value(2))
                .andExpect(jsonPath("$.data.pendingCount").value(1))
                .andExpect(jsonPath("$.data.pendingDispatchGate").value(9))
                .andReturn();

        JsonNode data = objectMapper.readTree(configured.getResponse().getContentAsString())
                .get("data");
        List<String> fieldNames = new ArrayList<>();
        data.fieldNames().forEachRemaining(fieldNames::add);
        assertThat(fieldNames).containsExactly("maxRedrives", "deadLetteredCount",
                "redriveExhaustedCount", "pendingCount", "pendingDispatchGate",
                "retainedSubmissionCount", "maxActiveSubmissionsPerClient",
                "maxDispatchingPerClient", "maxPendingSubmissionsPerClient", "purgedCount",
                "maxPauseSeconds");
        assertThat(configured.getResponse().getContentAsString()).doesNotContain(NAME, EMAIL,
                MESSAGE, "client");

        verify(service, times(2)).quarantineStatus();
        verify(service, never()).submit(any(ContactSubmissionRequest.class), anyString());
        verify(service, never()).pause(anyString(), org.mockito.ArgumentMatchers.anyInt(),
                anyString());
    }
}
