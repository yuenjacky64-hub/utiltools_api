package com.example.utiltools.resilience;

import com.example.utiltools.audit.model.AuditEntry;
import com.example.utiltools.audit.model.JournalState;
import com.example.utiltools.audit.model.OperationType;
import com.example.utiltools.audit.model.ReplayState;
import com.example.utiltools.audit.service.AuditJournalService;
import com.example.utiltools.audit.service.AuditReplayService;
import com.example.utiltools.audit.service.AuditedOperations;
import com.example.utiltools.common.GlobalExceptionHandler;
import com.example.utiltools.crypto.service.CryptoService;
import com.example.utiltools.datetime.service.DateTimeService;
import com.example.utiltools.json.controller.JsonController;
import com.example.utiltools.json.dto.JsonQueryRequest;
import com.example.utiltools.json.service.JsonQueryFallbackCache;
import com.example.utiltools.json.service.JsonService;
import com.example.utiltools.text.service.TextService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Caller isolation across the whole JSONPath query path (REQ-01..REQ-06): the {@code
 * X-Client-Fingerprint} header selects the breaker machine the live route consults, the journal
 * stores only the normalized key, an {@code OPEN} machine refuses only its own fingerprint, and a
 * replay of a {@code SUCCEEDED} entry runs on the query engine rather than the live breaker.
 */
class JsonQueryFingerprintIsolationTest {

    private static final String DOCUMENT = "{\"a\": 1}";
    private static final String PATH = "$.a";

    private static final String VALID_QUERY = """
            {
                "json": "{\\"a\\": 1}",
                "jsonPath": "$.a"
            }
            """;

    private static final String OPT_IN_QUERY = """
            {
                "json": "{\\"a\\": 1}",
                "jsonPath": "$.a",
                "allowStaleFallback": true
            }
            """;

    private static final String MALFORMED_QUERY = """
            {
                "json": "{\\"a\\": 1}",
                "jsonPath": "invalid$$path["
            }
            """;

    /** Malformed on purpose: the route must fall back to {@code default}, never 400 on the header. */
    private static final String MALFORMED_FINGERPRINT = "not a fingerprint?!";

    private final ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());

    private MutableClock clock;
    private CircuitBreaker breaker;
    private JsonQueryFallbackCache cache;
    private JsonService jsonService;
    private AuditJournalService journal;
    private AuditReplayService replayService;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        // One failing call trips the machine and a one-hour cooldown keeps it OPEN, so no HALF_OPEN
        // probe is ever admitted while the isolation cases below run.
        breaker = new CircuitBreaker("json-query",
                new CircuitBreakerConfig(1, 1, Duration.ofHours(1)), new AuditTrail(32, clock), clock);
        cache = new JsonQueryFallbackCache(Duration.ofSeconds(60), 8, clock, objectMapper);
        jsonService = new JsonService(objectMapper, breaker, cache);
        journal = new AuditJournalService(objectMapper, 200, 65536, 300L);
        AuditedOperations auditedOperations = new AuditedOperations(
                new DateTimeService(), new CryptoService(), jsonService, new TextService(), journal);
        replayService = new AuditReplayService(journal, auditedOperations, objectMapper);
        mockMvc = MockMvcBuilders.standaloneSetup(
                        new JsonController(auditedOperations, jsonService),
                        new ResilienceController(breaker, jsonService, cache))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Test
    @DisplayName("an OPEN fingerprint fast-fails only itself; other fingerprints and default keep serving")
    void shouldIsolateOpenFingerprintFromOtherFingerprintsAndDefault() throws Exception {
        trip("fp-a");

        // fp-a is refused before the engine runs...
        queryWithFingerprint(MALFORMED_QUERY, "fp-a")
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error").value("CIRCUIT_OPEN"));
        // ...while an identical body under fp-b still reaches the engine and succeeds.
        queryWithFingerprint(VALID_QUERY, "fp-b")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));
        // ...and the default machine is untouched.
        queryWithFingerprint(VALID_QUERY, null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));

        // GET /api/v1/utils/resilience reports the quarantine per fingerprint.
        mockMvc.perform(get("/api/v1/utils/resilience"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.fingerprints[?(@.fingerprint == 'fp-a')].quarantined").value(true))
                .andExpect(jsonPath("$.data.fingerprints[?(@.fingerprint == 'fp-b')].state").value("CLOSED"))
                .andExpect(jsonPath("$.data.fingerprints[?(@.fingerprint == 'default')].state").value("CLOSED"));

        assertThat(breaker.state("fp-a")).isEqualTo(CircuitState.OPEN);
        assertThat(breaker.state("fp-b")).isEqualTo(CircuitState.CLOSED);
        assertThat(breaker.state()).isEqualTo(CircuitState.CLOSED);
    }

    @Test
    @DisplayName("operator reset of fp-a recovers only fp-a; fp-b stays byte-for-byte identical")
    void shouldRecoverOnlyTheResetFingerprint() throws Exception {
        trip("fp-a");
        queryWithFingerprint(VALID_QUERY, "fp-b").andExpect(status().isOk());

        CircuitBreaker.FingerprintStateView before = fingerprintState("fp-b");
        Instant defaultResetAt = breaker.resetAt();
        int defaultFailures = breaker.consecutiveFailures();

        mockMvc.perform(post("/api/v1/utils/resilience/reset")
                        .header(Fingerprints.HEADER, "fp-a")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedState\":\"OPEN\",\"expectedConsecutiveFailures\":1}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.fingerprint").value("fp-a"));

        // Only fp-a recovered: its next query is served again.
        queryWithFingerprint(VALID_QUERY, "fp-a")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));

        assertThat(breaker.state("fp-a")).isEqualTo(CircuitState.CLOSED);
        assertThat(fingerprintState("fp-b")).isEqualTo(before);
        assertThat(breaker.state()).isEqualTo(CircuitState.CLOSED);
        assertThat(breaker.resetAt()).isEqualTo(defaultResetAt);
        assertThat(breaker.consecutiveFailures()).isEqualTo(defaultFailures);
    }

    @Test
    @DisplayName("the journal stores only the normalized fingerprint with the query")
    void shouldJournalOnlyTheNormalizedFingerprint() throws Exception {
        // " fp-a " is trimmed; the raw header text never reaches the entry.
        queryWithFingerprint(VALID_QUERY, " fp-a ").andExpect(status().isOk());
        AuditEntry live = newest(OperationType.JSON_QUERY);
        JsonNode fingerprintNode = live.request().path("fingerprint");
        assertThat(fingerprintNode.asText()).isEqualTo("fp-a");
        assertThat(fingerprintNode.asText().length()).isLessThanOrEqualTo(64);
        assertThat(live.request().toString()).doesNotContain(" fp-a ");
        // The query itself is still journalled intact inside the internal wrapper.
        assertThat(live.request().path("request").path("jsonPath").asText()).isEqualTo(PATH);

        // A malformed header maps to the default key instead of failing the request.
        queryWithFingerprint(VALID_QUERY, MALFORMED_FINGERPRINT).andExpect(status().isOk());
        AuditEntry malformed = newest(OperationType.JSON_QUERY);
        assertThat(malformed.request().path("fingerprint").asText()).isEqualTo(Fingerprints.DEFAULT);
        assertThat(malformed.request().toString()).doesNotContain(MALFORMED_FINGERPRINT);

        // The degraded path journals the same field on the JSON_QUERY_FALLBACK entry.
        queryWithFingerprint(VALID_QUERY, "fp-c").andExpect(status().isOk());
        trip("fp-c");
        queryWithFingerprint(OPT_IN_QUERY, "fp-c")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.staleFallback").value(true));
        AuditEntry fallback = newest(OperationType.JSON_QUERY_FALLBACK);
        assertThat(fallback.request().path("fingerprint").asText()).isEqualTo("fp-c");
    }

    @Test
    @DisplayName("a SUCCEEDED query replays VERIFIED while its fingerprint is OPEN, moving nothing")
    void shouldReplaySucceededQueryWhileItsFingerprintIsOpen() throws Exception {
        queryWithFingerprint(VALID_QUERY, "fp-a").andExpect(status().isOk());
        String entryId = newest(OperationType.JSON_QUERY).id();

        trip("fp-a");
        assertThat(breaker.state("fp-a")).isEqualTo(CircuitState.OPEN);

        CircuitBreaker.FingerprintStateView before = fingerprintState("fp-a");
        List<CircuitBreaker.FingerprintStateView> allBefore = breaker.fingerprintStates();
        JsonQueryFallbackCache.Stats cacheBefore = cache.stats();

        AuditEntry replayed = replayService.replay(entryId);

        assertThat(replayed.replay()).isNotNull();
        assertThat(replayed.replay().state()).isEqualTo(ReplayState.VERIFIED);
        assertThat(replayed.state()).isEqualTo(JournalState.SUCCEEDED);
        // Replay never touched the breaker: the OPEN quarantine and its counters are unchanged.
        assertThat(breaker.state("fp-a")).isEqualTo(CircuitState.OPEN);
        assertThat(fingerprintState("fp-a")).isEqualTo(before);
        assertThat(breaker.fingerprintStates()).isEqualTo(allBefore);
        // ...and it populated no fallback entry.
        assertThat(cache.stats()).isEqualTo(cacheBefore);
    }

    @Test
    @DisplayName("the public JsonQueryRequest schema carries no fingerprint component")
    void shouldKeepPublicQueryRequestSchemaUnchanged() {
        List<String> components = Arrays.stream(JsonQueryRequest.class.getRecordComponents())
                .map(component -> component.getName())
                .collect(Collectors.toList());
        assertThat(components).containsExactly("json", "jsonPath", "allowStaleFallback");
        assertThat(Arrays.stream(JsonQueryRequest.class.getMethods())
                .map(method -> method.getName())
                .collect(Collectors.toList())).doesNotContain("fingerprint");
    }

    @Test
    @DisplayName("the one-arg JsonService.query still targets the default machine")
    void shouldKeepDefaultMachineForTheOneArgQuery() throws Exception {
        trip("fp-a");

        Instant defaultResetAt = breaker.resetAt();
        int defaultFailures = breaker.consecutiveFailures();
        int fpAFailures = breaker.consecutiveFailures("fp-a");

        // The tripped fingerprint does not refuse the default-machine entry point.
        assertThat(jsonService.query(new JsonQueryRequest(DOCUMENT, PATH))).isNotNull();

        assertThat(breaker.state()).isEqualTo(CircuitState.CLOSED);
        assertThat(breaker.resetAt()).isEqualTo(defaultResetAt);
        assertThat(breaker.consecutiveFailures()).isEqualTo(defaultFailures);
        assertThat(breaker.state("fp-a")).isEqualTo(CircuitState.OPEN);
        assertThat(breaker.consecutiveFailures("fp-a")).isEqualTo(fpAFailures);
    }

    /** One failing call trips the threshold-1 machine for {@code fingerprint}. */
    private void trip(String fingerprint) throws Exception {
        queryWithFingerprint(MALFORMED_QUERY, fingerprint).andExpect(status().isBadRequest());
        assertThat(breaker.state(fingerprint)).isEqualTo(CircuitState.OPEN);
    }

    private org.springframework.test.web.servlet.ResultActions queryWithFingerprint(
            String body, String fingerprint) throws Exception {
        var request = post("/api/v1/utils/json/query")
                .contentType(MediaType.APPLICATION_JSON)
                .content(body);
        if (fingerprint != null) {
            request = request.header(Fingerprints.HEADER, fingerprint);
        }
        return mockMvc.perform(request);
    }

    private AuditEntry newest(OperationType operation) {
        List<AuditEntry> entries = journal.list(journal.maxEntries(), null);
        Optional<AuditEntry> match = entries.stream()
                .filter(entry -> entry.operation() == operation)
                .findFirst();
        assertThat(match).as("journalled %s entry", operation).isPresent();
        return match.orElseThrow();
    }

    private CircuitBreaker.FingerprintStateView fingerprintState(String fingerprint) {
        return breaker.fingerprintStates().stream()
                .filter(view -> view.fingerprint().equals(fingerprint))
                .findFirst()
                .orElseThrow();
    }

    static final class MutableClock extends Clock {

        private final Instant instant;

        MutableClock(Instant start) {
            this.instant = start;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return instant;
        }
    }
}
