package com.example.utiltools.resilience;

import com.example.utiltools.common.GlobalExceptionHandler;
import com.example.utiltools.json.dto.JsonQueryRequest;
import com.example.utiltools.json.dto.JsonQueryResponse;
import com.example.utiltools.json.service.JsonService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Route-level proof for the {@code json} (1,000,000 characters) and {@code jsonPath} (4096
 * characters) bounds on {@code POST /api/v1/utils/resilience/probe}: an oversized payload is refused
 * by bean validation with 400 {@code VALIDATION_ERROR} before {@link JsonService#query} or any
 * breaker probe runs (state, counters, probe lease and audit trail untouched), while values exactly
 * at the documented limits and the absent/blank-body default probe still succeed.
 */
@WebMvcTest(ResilienceController.class)
@Import({ResilienceConfig.class, GlobalExceptionHandler.class})
@DisplayName("Resilience probe payload bounds - controller route")
class ProbeRequestBoundControllerTest {

    private static final int JSON_CAP = 1000000;
    private static final int PATH_CAP = 4096;
    private static final String PROBE_PATH = "/api/v1/utils/resilience/probe";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private CircuitBreaker circuitBreaker;

    @MockitoBean
    private JsonService jsonService;

    @BeforeEach
    void setUp() {
        // Every probe in this class that reaches the delegate succeeds, so the shared default
        // machine stays CLOSED; normalise it anyway so the tests are order-independent.
        if (circuitBreaker.state() == CircuitState.OPEN && !circuitBreaker.probeInFlight()) {
            circuitBreaker.reset(Fingerprints.DEFAULT, CircuitState.OPEN,
                    circuitBreaker.consecutiveFailures());
        }
        given(jsonService.query(any(JsonQueryRequest.class)))
                .willReturn(new JsonQueryResponse("$.k", "ok"));
    }

    /** A syntactically valid JSON document of exactly {@code length} characters. */
    private static String documentOf(int length) {
        return "{\"k\":\"" + "a".repeat(length - 8) + "\"}";
    }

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

    /** The shared breaker surfaces a refusal path must leave byte-identical. */
    private record BreakerSnapshot(CircuitState state, int consecutiveFailures, int consecutiveSuccesses,
                                   int auditRows, boolean probeInFlight, long rejectedAdmissions,
                                   long evictedClosed) {}

    private BreakerSnapshot snapshot() {
        return new BreakerSnapshot(
                circuitBreaker.state(),
                circuitBreaker.consecutiveFailures(),
                circuitBreaker.consecutiveSuccesses(),
                circuitBreaker.auditTrail().recent(circuitBreaker.auditTrail().capacity()).size(),
                circuitBreaker.probeInFlight(),
                circuitBreaker.rejectedAdmissions(),
                circuitBreaker.evictedClosed());
    }

    @Test
    @DisplayName("shouldRejectOversizedJsonWithValidationErrorAndNoProbeExecution")
    void shouldRejectOversizedJsonWithValidationErrorAndNoProbeExecution() throws Exception {
        String over = documentOf(JSON_CAP + 1);
        assertThat(over).hasSize(JSON_CAP + 1);
        BreakerSnapshot before = snapshot();

        mockMvc.perform(post(PROBE_PATH)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(rawBody("json", over, "jsonPath", "$.k")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details[0]", containsString("json must be at most 1000000 characters")))
                .andExpect(jsonPath("$.data").doesNotExist());

        verify(jsonService, never()).query(any(JsonQueryRequest.class));
        verify(jsonService, never()).query(any(JsonQueryRequest.class), any());
        assertThat(snapshot())
                .as("a refused probe must not touch breaker state, counters or the audit trail")
                .isEqualTo(before);
    }

    @Test
    @DisplayName("shouldRejectOversizedJsonPathWithValidationErrorAndNoProbeExecution")
    void shouldRejectOversizedJsonPathWithValidationErrorAndNoProbeExecution() throws Exception {
        String over = pathOf(PATH_CAP + 1);
        assertThat(over).hasSize(PATH_CAP + 1);
        BreakerSnapshot before = snapshot();

        mockMvc.perform(post(PROBE_PATH)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(rawBody("json", "{\"k\":1}", "jsonPath", over)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details[0]", containsString("jsonPath must be at most 4096 characters")))
                .andExpect(jsonPath("$.data").doesNotExist());

        verify(jsonService, never()).query(any(JsonQueryRequest.class));
        verify(jsonService, never()).query(any(JsonQueryRequest.class), any());
        assertThat(snapshot())
                .as("a refused probe must not touch breaker state, counters or the audit trail")
                .isEqualTo(before);
    }

    @Test
    @DisplayName("shouldAcceptJsonAndJsonPathAtTheDocumentedLimits")
    void shouldAcceptJsonAndJsonPathAtTheDocumentedLimits() throws Exception {
        String maxJson = documentOf(JSON_CAP);
        String maxPath = pathOf(PATH_CAP);
        assertThat(maxJson).hasSize(JSON_CAP);
        assertThat(maxPath).hasSize(PATH_CAP);

        mockMvc.perform(post(PROBE_PATH)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(rawBody("json", maxJson, "jsonPath", "$.k")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.probeSucceeded").value(true));

        mockMvc.perform(post(PROBE_PATH)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(rawBody("json", "{\"k\":1}", "jsonPath", maxPath)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.probeSucceeded").value(true));

        ArgumentCaptor<JsonQueryRequest> captor = ArgumentCaptor.forClass(JsonQueryRequest.class);
        verify(jsonService, times(2)).query(captor.capture());
        JsonQueryRequest atJsonCap = captor.getAllValues().get(0);
        JsonQueryRequest atPathCap = captor.getAllValues().get(1);

        assertThat(atJsonCap.json()).isEqualTo(maxJson).hasSize(JSON_CAP);
        assertThat(atJsonCap.jsonPath()).isEqualTo("$.k");
        assertThat(atPathCap.json()).isEqualTo("{\"k\":1}");
        assertThat(atPathCap.jsonPath()).isEqualTo(maxPath).hasSize(PATH_CAP);
        assertThat(List.of(atJsonCap, atPathCap))
                .allSatisfy(sent -> assertThat(sent.allowStaleFallback()).isNull());
    }

    @Test
    @DisplayName("shouldKeepDefaultProbeForMissingEmptyAndBlankBodies")
    void shouldKeepDefaultProbeForMissingEmptyAndBlankBodies() throws Exception {
        List<String> bodies = Arrays.asList(null, "{}", "{\"json\":\"   \"}",
                "{\"jsonPath\":\"  \"}", "{\"json\":\"\",\"jsonPath\":\"\"}");

        for (String body : bodies) {
            MockHttpServletRequestBuilder request = post(PROBE_PATH)
                    .contentType(MediaType.APPLICATION_JSON);
            if (body != null) {
                request = request.content(body);
            }
            mockMvc.perform(request)
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.success").value(true))
                    .andExpect(jsonPath("$.data.probeSucceeded").value(true));
        }

        ArgumentCaptor<JsonQueryRequest> captor = ArgumentCaptor.forClass(JsonQueryRequest.class);
        verify(jsonService, times(bodies.size())).query(captor.capture());
        assertThat(captor.getAllValues())
                .hasSize(bodies.size())
                .allSatisfy(sent -> {
                    assertThat(sent.json()).isEqualTo("{\"probe\":true}");
                    assertThat(sent.jsonPath()).isEqualTo("$.probe");
                    assertThat(sent.allowStaleFallback()).isNull();
                });
    }
}
