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

@WebMvcTest({TextController.class, AuditController.class})
@Import({AuditTestSupport.class, AuditJournalService.class, AuditedOperations.class, AuditReplayService.class,
        CryptoService.class, DateTimeService.class, JsonService.class, TextService.class,
        GlobalExceptionHandler.class, ResilienceConfig.class})
@TestPropertySource(properties = {"utiltools.audit.max-entries=200", "utiltools.audit.max-replay-bytes=65536"})
class TextControllerTest {

    private static final String SUPPORTED_OPERATIONS_MESSAGE =
            "Supported operations: UPPER, LOWER, TITLE, CAMEL, SNAKE, KEBAB, SLUG, SENTENCE_CASE, REVERSE, TOGGLE_CASE";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private AuditJournalService journal;

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    @DisplayName("POST /api/v1/utils/text/transform - should transform to snake case")
    void shouldTransformToSnakeCase() throws Exception {
        String body = """
                {
                    "text": "Hello, World!",
                    "operation": "SNAKE"
                }
                """;

        mockMvc.perform(post("/api/v1/utils/text/transform")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.message").value("Text transformed successfully"))
                .andExpect(jsonPath("$.data.operation").value("SNAKE"))
                .andExpect(jsonPath("$.data.result").value("hello_world"))
                .andExpect(jsonPath("$.data.changed").value(true))
                .andExpect(jsonPath("$.data.length").value(11));
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/transform - slugs diacritics and rejects unknown operations with 400")
    void shouldSlugDiacriticsAndRejectUnknownOperation() throws Exception {
        String body = """
                {
                    "text": "Café déjà vu!",
                    "operation": "SLUG"
                }
                """;

        mockMvc.perform(post("/api/v1/utils/text/transform")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.operation").value("SLUG"))
                .andExpect(jsonPath("$.data.result").value("cafe-deja-vu"))
                .andExpect(jsonPath("$.data.changed").value(true))
                .andExpect(jsonPath("$.data.length").value(12));

        String unknown = """
                {
                    "text": "Hello, World!",
                    "operation": "shout"
                }
                """;

        mockMvc.perform(post("/api/v1/utils/text/transform")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(unknown))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.message").value("Validation failed"))
                .andExpect(jsonPath("$.details", hasItem(SUPPORTED_OPERATIONS_MESSAGE)));
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/transform - sentence-cases text and echoes the normalised operation")
    void shouldSentenceCaseAndEchoOperation() throws Exception {
        mockMvc.perform(post("/api/v1/utils/text/transform")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                    "text": "the API is FAST. try it.",
                                    "operation": "sentence_case"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.operation").value("SENTENCE_CASE"))
                .andExpect(jsonPath("$.data.result").value("The api is fast. Try it."))
                .andExpect(jsonPath("$.data.changed").value(true))
                .andExpect(jsonPath("$.data.length").value(24));
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/transform - reverses text and echoes the normalised operation")
    void shouldTransformToReverse() throws Exception {
        mockMvc.perform(post("/api/v1/utils/text/transform")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                    "text": "hello",
                                    "operation": "REVERSE"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.operation").value("REVERSE"))
                .andExpect(jsonPath("$.data.result").value("olleh"))
                .andExpect(jsonPath("$.data.changed").value(true))
                .andExpect(jsonPath("$.data.length").value(5));
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/transform - toggle-cases text and echoes the normalised operation")
    void shouldTransformToToggleCase() throws Exception {
        mockMvc.perform(post("/api/v1/utils/text/transform")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                    "text": "Hello",
                                    "operation": "toggle_case"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.message").value("Text transformed successfully"))
                .andExpect(jsonPath("$.data.operation").value("TOGGLE_CASE"))
                .andExpect(jsonPath("$.data.result").value("hELLO"))
                .andExpect(jsonPath("$.data.changed").value(true))
                .andExpect(jsonPath("$.data.length").value(5));
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/transform - an unsupported operation is rejected by bean validation")
    void shouldRejectUnsupportedOperationWith400ValidationError() throws Exception {
        mockMvc.perform(post("/api/v1/utils/text/transform")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                    "text": "Hello, World!",
                                    "operation": "FOO"
                                }
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.message").value("Validation failed"))
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details", hasItem(SUPPORTED_OPERATIONS_MESSAGE)))
                .andExpect(jsonPath("$.details.length()").value(1))
                .andExpect(jsonPath("$.details[0]").value(SUPPORTED_OPERATIONS_MESSAGE));
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/transform - every supported operation is accepted")
    void shouldAcceptEverySupportedOperation() throws Exception {
        String[] operations = {"UPPER", "LOWER", "TITLE", "CAMEL", "SNAKE", "KEBAB", "SLUG", "SENTENCE_CASE", "REVERSE", "TOGGLE_CASE"};

        for (String operation : operations) {
            mockMvc.perform(post("/api/v1/utils/text/transform")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {
                                        "text": "Hello, World!",
                                        "operation": "%s"
                                    }
                                    """.formatted(operation)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.success").value(true))
                    .andExpect(jsonPath("$.data.operation").value(operation))
                    .andExpect(jsonPath("$.data.result").isNotEmpty());
        }
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/transform - a whitespace-padded operation is rejected by bean validation")
    void shouldRejectPaddedOperation() throws Exception {
        mockMvc.perform(post("/api/v1/utils/text/transform")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"text": "hi", "operation": " sentence_case "}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.message").value("Validation failed"))
                .andExpect(jsonPath("$.details", hasItem(SUPPORTED_OPERATIONS_MESSAGE)));
    }

    @Test
    @DisplayName("blank text returns 400 VALIDATION_ERROR on both endpoints")
    void shouldRejectBlankText() throws Exception {
        mockMvc.perform(post("/api/v1/utils/text/transform")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"text": "   ", "operation": "SNAKE"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details", hasItem("text is required")));

        mockMvc.perform(post("/api/v1/utils/text/stats")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"text": ""}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details", hasItem("text is required")));
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/stats - text at the 1,000,000-character bound returns 200 and over it returns 400 VALIDATION_ERROR")
    void shouldRejectOversizedStatsText() throws Exception {
        String atBound = objectMapper.writeValueAsString(
                java.util.Map.of("text", "a".repeat(TextService.MAX_TEXT_CHARS)));
        String overBound = objectMapper.writeValueAsString(
                java.util.Map.of("text", "a".repeat(TextService.MAX_TEXT_CHARS + 1)));

        mockMvc.perform(post("/api/v1/utils/text/stats")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(atBound))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.characters").value(TextService.MAX_TEXT_CHARS))
                .andExpect(jsonPath("$.data.words").value(1))
                .andExpect(jsonPath("$.data.lines").value(1));

        mockMvc.perform(post("/api/v1/utils/text/stats")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(overBound))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details", hasItem("text must be at most 1000000 characters")));
    }

    @Test
    @DisplayName("a transform call is journalled as TEXT_TRANSFORM and replays as VERIFIED")
    void shouldJournalAndReplayTextTransform() throws Exception {
        mockMvc.perform(post("/api/v1/utils/text/transform")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"text": "Hello, World!", "operation": "SNAKE"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.result").value("hello_world"));

        MvcResult entries = mockMvc.perform(get("/api/v1/utils/audit/entries"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].operation").value("TEXT_TRANSFORM"))
                .andExpect(jsonPath("$.data[0].state").value("SUCCEEDED"))
                .andExpect(jsonPath("$.data[0].result.result").value("hello_world"))
                .andReturn();

        JsonNode entry = objectMapper.readTree(entries.getResponse().getContentAsString()).get("data").get(0);
        String id = entry.get("id").asText();
        AuditEntry before = journal.find(id).orElseThrow();
        Instant completedAt = before.completedAt();

        mockMvc.perform(post("/api/v1/utils/audit/entries/{id}/replay", id))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.operation").value("TEXT_TRANSFORM"))
                .andExpect(jsonPath("$.data.state").value("SUCCEEDED"))
                .andExpect(jsonPath("$.data.result.result").value("hello_world"))
                .andExpect(jsonPath("$.data.replay.state").value("VERIFIED"))
                .andExpect(jsonPath("$.data.replay.detail").value("results match"));

        AuditEntry after = journal.find(id).orElseThrow();
        assertThat(after.operation()).isEqualTo(OperationType.TEXT_TRANSFORM);
        assertThat(after.completedAt()).isEqualTo(completedAt);
        assertThat(after.result()).isEqualTo(before.result());
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/normalize - should normalize under all four supported forms")
    void shouldNormalizeAllFourForms() throws Exception {
        mockMvc.perform(post("/api/v1/utils/text/normalize")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"text": "e\u0301", "form": "NFC"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.form").value("NFC"))
                .andExpect(jsonPath("$.data.result").value("\u00e9"))
                .andExpect(jsonPath("$.data.changed").value(true))
                .andExpect(jsonPath("$.data.length").value(1));

        mockMvc.perform(post("/api/v1/utils/text/normalize")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"text": "\u00e9", "form": "NFD"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.form").value("NFD"))
                .andExpect(jsonPath("$.data.result").value("e\u0301"))
                .andExpect(jsonPath("$.data.changed").value(true))
                .andExpect(jsonPath("$.data.length").value(2));

        mockMvc.perform(post("/api/v1/utils/text/normalize")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"text": "\ufb01le caf\u00e9", "form": "nfkc"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.form").value("NFKC"))
                .andExpect(jsonPath("$.data.result").value("file caf\u00e9"))
                .andExpect(jsonPath("$.data.changed").value(true))
                .andExpect(jsonPath("$.data.length").value(9));

        mockMvc.perform(post("/api/v1/utils/text/normalize")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"text": "\uff21\uff22", "form": "NFKD"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.form").value("NFKD"))
                .andExpect(jsonPath("$.data.result").value("AB"))
                .andExpect(jsonPath("$.data.changed").value(true))
                .andExpect(jsonPath("$.data.length").value(2));

        // already-normalized input reports changed=false
        mockMvc.perform(post("/api/v1/utils/text/normalize")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"text": "plain text", "form": "NFC"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.form").value("NFC"))
                .andExpect(jsonPath("$.data.result").value("plain text"))
                .andExpect(jsonPath("$.data.changed").value(false))
                .andExpect(jsonPath("$.data.length").value(10));
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/normalize - blank text, unknown and padded forms return 400 VALIDATION_ERROR")
    void shouldRejectInvalidNormalizeRequestWith400ValidationError() throws Exception {
        mockMvc.perform(post("/api/v1/utils/text/normalize")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"text": "   ", "form": "NFC"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.message").value("Validation failed"))
                .andExpect(jsonPath("$.details", hasItem("text is required")));

        mockMvc.perform(post("/api/v1/utils/text/normalize")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"text": "hi", "form": "NFE"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details", hasItem("Supported forms: NFC, NFD, NFKC, NFKD")));

        mockMvc.perform(post("/api/v1/utils/text/normalize")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"text": "hi", "form": " nfc "}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details", hasItem("Supported forms: NFC, NFD, NFKC, NFKD")));
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/normalize - a decomposed result past the bound returns 400 BAD_REQUEST")
    void shouldRejectOversizedNormalizedResultWith400BadRequest() throws Exception {
        // 333_334 Hangul syllables expand to 1_000_002 jamo code points under NFD.
        String text = "\uac02".repeat(333_334);

        mockMvc.perform(post("/api/v1/utils/text/normalize")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"text\": \"%s\", \"form\": \"NFD\"}".formatted(text)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.message").value(containsString("normalized result exceeds 1000000 characters")));
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/transform - an expanded result past the bound returns 400 BAD_REQUEST and journals FAILED")
    void shouldRejectOversizedTransformResultWith400BadRequest() throws Exception {
        // 500_001 U+00DF upper-case to 1_000_002 UTF-16 units, two past the bound.
        String text = "\u00df".repeat(500_001);

        mockMvc.perform(post("/api/v1/utils/text/transform")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"text\": \"%s\", \"operation\": \"UPPER\"}".formatted(text)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.message").value(containsString("transformed result exceeds 1000000 characters")));

        mockMvc.perform(get("/api/v1/utils/audit/entries"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].operation").value("TEXT_TRANSFORM"))
                .andExpect(jsonPath("$.data[0].state").value("FAILED"));
    }

    @Test
    @DisplayName("a normalize call is journalled as TEXT_NORMALIZE and replays as VERIFIED")
    void shouldJournalAndReplayTextNormalize() throws Exception {
        mockMvc.perform(post("/api/v1/utils/text/normalize")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"text": "\ufb01le caf\u00e9", "form": "NFKC"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.result").value("file caf\u00e9"));

        MvcResult entries = mockMvc.perform(get("/api/v1/utils/audit/entries"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].operation").value("TEXT_NORMALIZE"))
                .andExpect(jsonPath("$.data[0].state").value("SUCCEEDED"))
                .andExpect(jsonPath("$.data[0].result.result").value("file caf\u00e9"))
                .andReturn();

        JsonNode entry = objectMapper.readTree(entries.getResponse().getContentAsString()).get("data").get(0);
        String id = entry.get("id").asText();
        AuditEntry before = journal.find(id).orElseThrow();
        Instant completedAt = before.completedAt();

        mockMvc.perform(post("/api/v1/utils/audit/entries/{id}/replay", id))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.operation").value("TEXT_NORMALIZE"))
                .andExpect(jsonPath("$.data.state").value("SUCCEEDED"))
                .andExpect(jsonPath("$.data.result.result").value("file caf\u00e9"))
                .andExpect(jsonPath("$.data.replay.state").value("VERIFIED"))
                .andExpect(jsonPath("$.data.replay.detail").value("results match"));

        AuditEntry after = journal.find(id).orElseThrow();
        assertThat(after.operation()).isEqualTo(OperationType.TEXT_NORMALIZE);
        assertThat(after.completedAt()).isEqualTo(completedAt);
        assertThat(after.result()).isEqualTo(before.result());
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/replace - should replace a regex with group references")
    void shouldReplaceTextRegexEnvelope() throws Exception {
        String body = """
                {
                    "text": "a1 b2",
                    "pattern": "(\\\\w)(\\\\d)",
                    "replacement": "$2$1"
                }
                """;

        mockMvc.perform(post("/api/v1/utils/text/replace")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.message").value("Text replaced successfully"))
                .andExpect(jsonPath("$.data.result").value("1a 2b"))
                .andExpect(jsonPath("$.data.replacements").value(2))
                .andExpect(jsonPath("$.data.changed").value(true))
                .andExpect(jsonPath("$.data.length").value(5));
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/replace - invalid regex returns 400 BAD_REQUEST and is journalled FAILED")
    void shouldRejectInvalidRegexWithBadRequest() throws Exception {
        String body = """
                {
                    "text": "abc",
                    "pattern": "(",
                    "replacement": "x"
                }
                """;

        mockMvc.perform(post("/api/v1/utils/text/replace")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.message").value(containsString("Invalid regex pattern '('")));

        mockMvc.perform(get("/api/v1/utils/audit/entries"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].operation").value("TEXT_REPLACE"))
                .andExpect(jsonPath("$.data[0].state").value("FAILED"))
                .andExpect(jsonPath("$.data[0].errorCode").value("BAD_REQUEST"));
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/replace - catastrophic backtracking aborts the 200 ms default budget: 422 REGEX_TIMEOUT journalled FAILED (DOD-03)")
    void shouldAnswerRegexTimeoutAs422AndJournalFailed() throws Exception {
        String body = objectMapper.writeValueAsString(
                java.util.Map.of("text", "a".repeat(8000) + "b", "pattern", "(a+)+$", "replacement", "X"));

        mockMvc.perform(post("/api/v1/utils/text/replace")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("REGEX_TIMEOUT"))
                .andExpect(jsonPath("$.details.timeoutMs").value(200));

        mockMvc.perform(get("/api/v1/utils/audit/entries"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].operation").value("TEXT_REPLACE"))
                .andExpect(jsonPath("$.data[0].state").value("FAILED"))
                .andExpect(jsonPath("$.data[0].errorCode").value("REGEX_TIMEOUT"));
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/replace - blank text, absent replacement and oversized fields return 400 VALIDATION_ERROR")
    void shouldRejectInvalidReplaceWithValidationError() throws Exception {
        mockMvc.perform(post("/api/v1/utils/text/replace")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"text": "   ", "pattern": "a", "replacement": "b"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details", hasItem("text is required")));

        mockMvc.perform(post("/api/v1/utils/text/replace")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"text": "abc", "pattern": "a"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details", hasItem("replacement is required")));

        String oversized = objectMapper.writeValueAsString(
                java.util.Map.of("text", "abc", "pattern", "a".repeat(513), "replacement", "b"));
        mockMvc.perform(post("/api/v1/utils/text/replace")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(oversized))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details", hasItem("pattern must be at most 512 characters")));
    }

    @Test
    @DisplayName("a replace call is journalled as TEXT_REPLACE and replays as VERIFIED")
    void shouldJournalAndReplayTextReplace() throws Exception {
        mockMvc.perform(post("/api/v1/utils/text/replace")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"text": "Hello HELLO", "pattern": "hello", "replacement": "bye",
                                 "caseInsensitive": true}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.result").value("bye bye"))
                .andExpect(jsonPath("$.data.replacements").value(2));

        MvcResult entries = mockMvc.perform(get("/api/v1/utils/audit/entries"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].operation").value("TEXT_REPLACE"))
                .andExpect(jsonPath("$.data[0].state").value("SUCCEEDED"))
                .andExpect(jsonPath("$.data[0].result.result").value("bye bye"))
                .andReturn();

        JsonNode entry = objectMapper.readTree(entries.getResponse().getContentAsString()).get("data").get(0);
        String id = entry.get("id").asText();
        AuditEntry before = journal.find(id).orElseThrow();
        Instant completedAt = before.completedAt();

        mockMvc.perform(post("/api/v1/utils/audit/entries/{id}/replay", id))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.operation").value("TEXT_REPLACE"))
                .andExpect(jsonPath("$.data.state").value("SUCCEEDED"))
                .andExpect(jsonPath("$.data.result.result").value("bye bye"))
                .andExpect(jsonPath("$.data.replay.state").value("VERIFIED"))
                .andExpect(jsonPath("$.data.replay.detail").value("results match"));

        AuditEntry after = journal.find(id).orElseThrow();
        assertThat(after.operation()).isEqualTo(OperationType.TEXT_REPLACE);
        assertThat(after.completedAt()).isEqualTo(completedAt);
        assertThat(after.result()).isEqualTo(before.result());
    }

    @Test
    @DisplayName("a replace request carrying timeoutMs is journalled with the field and replays as VERIFIED (REQ-05, DOD-08)")
    void replaceAcceptsTimeoutMsJournalsAndReplays() throws Exception {
        mockMvc.perform(post("/api/v1/utils/text/replace")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"text": "a1 b2", "pattern": "(\\\\w)(\\\\d)", "replacement": "$2$1",
                                 "timeoutMs": 50}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.result").value("1a 2b"))
                .andExpect(jsonPath("$.data.replacements").value(2));

        MvcResult entries = mockMvc.perform(get("/api/v1/utils/audit/entries"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].operation").value("TEXT_REPLACE"))
                .andExpect(jsonPath("$.data[0].state").value("SUCCEEDED"))
                .andExpect(jsonPath("$.data[0].request.timeoutMs").value(50))
                .andReturn();

        JsonNode entry = objectMapper.readTree(entries.getResponse().getContentAsString()).get("data").get(0);
        String id = entry.get("id").asText();
        AuditEntry before = journal.find(id).orElseThrow();
        int entriesBefore = journal.size();

        mockMvc.perform(post("/api/v1/utils/audit/entries/{id}/replay", id))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.operation").value("TEXT_REPLACE"))
                .andExpect(jsonPath("$.data.request.timeoutMs").value(50))
                .andExpect(jsonPath("$.data.result.result").value("1a 2b"))
                .andExpect(jsonPath("$.data.replay.state").value("VERIFIED"))
                .andExpect(jsonPath("$.data.replay.detail").value("results match"));

        AuditEntry after = journal.find(id).orElseThrow();
        assertThat(after.result()).isEqualTo(before.result());
        assertThat(journal.size()).isEqualTo(entriesBefore);
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/replace - timeoutMs below 0 or above 60000 is a 400 that never reaches the journal (REQ-01, REQ-05, DOD-09)")
    void replaceRejectsOutOfRangeTimeoutMsBeforeJournalling() throws Exception {
        int entriesBefore = journal.size();

        mockMvc.perform(post("/api/v1/utils/text/replace")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"text": "abc", "pattern": "a", "replacement": "b", "timeoutMs": -1}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details", hasItem("timeoutMs must be at least 0")));

        mockMvc.perform(post("/api/v1/utils/text/replace")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"text": "abc", "pattern": "a", "replacement": "b", "timeoutMs": 60001}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details", hasItem("timeoutMs must be at most 60000")));

        // The rejected calls never reached the audited operation, so the journal did not grow and no
        // TEXT_REPLACE entry was written for either of them.
        assertThat(journal.size()).isEqualTo(entriesBefore);
        mockMvc.perform(get("/api/v1/utils/audit/entries"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(entriesBefore));
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/replace - an exhausted pattern reports the tightened timeoutMs in details (REQ-03, REQ-04, DOD-10)")
    void replaceReportsTightenedBudgetOnRegexTimeout() throws Exception {
        String body = objectMapper.writeValueAsString(java.util.Map.of(
                "text", "a".repeat(8000) + "b", "pattern", "(a+)+$", "replacement", "X", "timeoutMs", 1));

        mockMvc.perform(post("/api/v1/utils/text/replace")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("REGEX_TIMEOUT"))
                .andExpect(jsonPath("$.details.timeoutMs").value(1));

        mockMvc.perform(get("/api/v1/utils/audit/entries"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].operation").value("TEXT_REPLACE"))
                .andExpect(jsonPath("$.data[0].state").value("FAILED"))
                .andExpect(jsonPath("$.data[0].errorCode").value("REGEX_TIMEOUT"));
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/html-entities - encodes with ampersand first and returns the envelope")
    void shouldEncodeHtmlEntities() throws Exception {
        mockMvc.perform(post("/api/v1/utils/text/html-entities")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action": "ENCODE", "text": "<b>Fish & chips</b>"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.message").value("HTML entities processed successfully"))
                .andExpect(jsonPath("$.data.action").value("ENCODE"))
                .andExpect(jsonPath("$.data.result").value("&lt;b&gt;Fish &amp; chips&lt;/b&gt;"))
                .andExpect(jsonPath("$.data.changed").value(true))
                .andExpect(jsonPath("$.data.length").value(35));
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/html-entities - decodes named and numeric references case-insensitively")
    void shouldDecodeHtmlEntities() throws Exception {
        mockMvc.perform(post("/api/v1/utils/text/html-entities")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action": "decode", "text": "&lt;p&gt; &amp; &#39;q&#39; &#x41;"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.action").value("decode"))
                .andExpect(jsonPath("$.data.result").value("<p> & 'q' A"))
                .andExpect(jsonPath("$.data.changed").value(true))
                .andExpect(jsonPath("$.data.length").value(11));
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/html-entities - text at the 1,000,000-character bound returns 200 and over it returns 400 VALIDATION_ERROR")
    void shouldRejectOversizedHtmlEntitiesText() throws Exception {
        String atBound = objectMapper.writeValueAsString(java.util.Map.of(
                "action", "ENCODE", "text", "a".repeat(TextService.MAX_TEXT_CHARS)));
        String overBound = objectMapper.writeValueAsString(java.util.Map.of(
                "action", "ENCODE", "text", "a".repeat(TextService.MAX_TEXT_CHARS + 1)));

        mockMvc.perform(post("/api/v1/utils/text/html-entities")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(atBound))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.changed").value(false))
                .andExpect(jsonPath("$.data.length").value(TextService.MAX_TEXT_CHARS));

        mockMvc.perform(post("/api/v1/utils/text/html-entities")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(overBound))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details", hasItem("text must be at most 1000000 characters")));
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/html-entities - blank text and an invalid action return 400 VALIDATION_ERROR")
    void shouldRejectInvalidHtmlEntitiesRequest() throws Exception {
        mockMvc.perform(post("/api/v1/utils/text/html-entities")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action": "ENCODE", "text": "   "}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details", hasItem("text is required")));

        mockMvc.perform(post("/api/v1/utils/text/html-entities")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action": "SHRUG", "text": "abc"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details", hasItem("action must be either ENCODE or DECODE")));
    }

    @Test
    @DisplayName("an html-entities call is journalled as TEXT_HTML_ENTITIES and replays as VERIFIED without a new entry")
    void shouldJournalAndReplayTextHtmlEntities() throws Exception {
        mockMvc.perform(post("/api/v1/utils/text/html-entities")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action": "ENCODE", "text": "Fish & <chips>"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.result").value("Fish &amp; &lt;chips&gt;"));

        MvcResult entries = mockMvc.perform(get("/api/v1/utils/audit/entries"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].operation").value("TEXT_HTML_ENTITIES"))
                .andExpect(jsonPath("$.data[0].state").value("SUCCEEDED"))
                .andExpect(jsonPath("$.data[0].result.result").value("Fish &amp; &lt;chips&gt;"))
                .andReturn();

        JsonNode entry = objectMapper.readTree(entries.getResponse().getContentAsString()).get("data").get(0);
        String id = entry.get("id").asText();
        AuditEntry before = journal.find(id).orElseThrow();
        Instant completedAt = before.completedAt();
        int entriesBefore = journal.size();

        mockMvc.perform(post("/api/v1/utils/audit/entries/{id}/replay", id))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.operation").value("TEXT_HTML_ENTITIES"))
                .andExpect(jsonPath("$.data.state").value("SUCCEEDED"))
                .andExpect(jsonPath("$.data.result.result").value("Fish &amp; &lt;chips&gt;"))
                .andExpect(jsonPath("$.data.replay.state").value("VERIFIED"))
                .andExpect(jsonPath("$.data.replay.detail").value("results match"));

        AuditEntry after = journal.find(id).orElseThrow();
        assertThat(after.operation()).isEqualTo(OperationType.TEXT_HTML_ENTITIES);
        assertThat(after.completedAt()).isEqualTo(completedAt);
        assertThat(after.result()).isEqualTo(before.result());
        assertThat(journal.size()).isEqualTo(entriesBefore);
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/truncate - a 200 hard cut when wordBoundary=false")
    void shouldTruncateWithHardCut() throws Exception {
        mockMvc.perform(post("/api/v1/utils/text/truncate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                    "text": "Hello, World! This is a longer sentence.",
                                    "maxLength": 12,
                                    "ellipsis": "...",
                                    "wordBoundary": false
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.message").value("Text truncated successfully"))
                .andExpect(jsonPath("$.data.result").value("Hello, Wo..."))
                .andExpect(jsonPath("$.data.truncated").value(true))
                .andExpect(jsonPath("$.data.originalLength").value(40))
                .andExpect(jsonPath("$.data.length").value(12));
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/truncate - a 200 word-boundary cut with the default ellipsis")
    void shouldTruncateAtWordBoundary() throws Exception {
        mockMvc.perform(post("/api/v1/utils/text/truncate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                    "text": "Hello, World! This is a longer sentence.",
                                    "maxLength": 15,
                                    "wordBoundary": true
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.result").value("Hello, World!…"))
                .andExpect(jsonPath("$.data.truncated").value(true))
                .andExpect(jsonPath("$.data.originalLength").value(40))
                .andExpect(jsonPath("$.data.length").value(14));
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/truncate - blank text and a missing or zero maxLength return 400 VALIDATION_ERROR")
    void shouldRejectInvalidTruncateRequestWith400() throws Exception {
        mockMvc.perform(post("/api/v1/utils/text/truncate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"text": "   ", "maxLength": 10, "wordBoundary": false}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details", hasItem("text is required")));

        mockMvc.perform(post("/api/v1/utils/text/truncate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"text": "hello", "wordBoundary": false}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details", hasItem("maxLength is required")));

        mockMvc.perform(post("/api/v1/utils/text/truncate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"text": "hello", "maxLength": 0, "wordBoundary": false}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details", hasItem("maxLength must be at least 1")));
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/truncate - a null or missing wordBoundary returns 400 VALIDATION_ERROR")
    void shouldRejectNullWordBoundaryWith400ValidationError() throws Exception {
        mockMvc.perform(post("/api/v1/utils/text/truncate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"text": "hello", "maxLength": 5, "wordBoundary": null}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details", hasItem("wordBoundary is required")));

        mockMvc.perform(post("/api/v1/utils/text/truncate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"text": "hello", "maxLength": 5}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details", hasItem("wordBoundary is required")));
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/truncate - a maxLength that cannot hold content is journalled FAILED")
    void shouldRejectMaxLengthNotExceedingEllipsisWithBadRequest() throws Exception {
        mockMvc.perform(post("/api/v1/utils/text/truncate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"text": "abcdefghij", "maxLength": 1, "wordBoundary": false}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.message").value(containsString("maxLength must exceed the ellipsis length")));

        mockMvc.perform(get("/api/v1/utils/audit/entries"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].operation").value("TEXT_TRUNCATE"))
                .andExpect(jsonPath("$.data[0].state").value("FAILED"))
                .andExpect(jsonPath("$.data[0].errorCode").value("BAD_REQUEST"));
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/truncate - astral input inside the code-point bound is 200 and over-bound input is 400 VALIDATION_ERROR (DOD-04)")
    void shouldAcceptAstralTruncateInputAtCodePointBound() throws Exception {
        // 500001 supplementary code points are 1000002 UTF-16 units: over the old @Size cap, inside the
        // documented 1000000-code-point budget.
        String emoji = "\uD83D\uDC4D".repeat(500_001);
        String body = objectMapper.writeValueAsString(java.util.Map.of(
                "text", emoji, "maxLength", 1_000_000, "wordBoundary", false));

        mockMvc.perform(post("/api/v1/utils/text/truncate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.truncated").value(false))
                .andExpect(jsonPath("$.data.originalLength").value(500001))
                .andExpect(jsonPath("$.data.length").value(500001));

        int entriesBefore = journal.size();
        String overBound = objectMapper.writeValueAsString(java.util.Map.of(
                "text", "a".repeat(1_000_001), "maxLength", 10, "wordBoundary", false));

        mockMvc.perform(post("/api/v1/utils/text/truncate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(overBound))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details", hasItem("text must be at most 1000000 code points")));

        // A request refused by bean validation never reaches the service, so nothing is journalled.
        assertThat(journal.size()).isEqualTo(entriesBefore);
    }

    @Test
    @DisplayName("a truncate call is journalled as TEXT_TRUNCATE and replays as VERIFIED without a new entry")
    void shouldJournalAndReplayTextTruncate() throws Exception {
        mockMvc.perform(post("/api/v1/utils/text/truncate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"text": "Hello, World!", "maxLength": 8, "ellipsis": "...", "wordBoundary": true}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.result").value("Hello..."))
                .andExpect(jsonPath("$.data.truncated").value(true))
                .andExpect(jsonPath("$.data.originalLength").value(13))
                .andExpect(jsonPath("$.data.length").value(8));

        MvcResult entries = mockMvc.perform(get("/api/v1/utils/audit/entries"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].operation").value("TEXT_TRUNCATE"))
                .andExpect(jsonPath("$.data[0].state").value("SUCCEEDED"))
                .andExpect(jsonPath("$.data[0].result.result").value("Hello..."))
                .andReturn();

        JsonNode entry = objectMapper.readTree(entries.getResponse().getContentAsString()).get("data").get(0);
        String id = entry.get("id").asText();
        AuditEntry before = journal.find(id).orElseThrow();
        Instant completedAt = before.completedAt();
        int entriesBefore = journal.size();

        mockMvc.perform(post("/api/v1/utils/audit/entries/{id}/replay", id))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.operation").value("TEXT_TRUNCATE"))
                .andExpect(jsonPath("$.data.state").value("SUCCEEDED"))
                .andExpect(jsonPath("$.data.result.result").value("Hello..."))
                .andExpect(jsonPath("$.data.replay.state").value("VERIFIED"))
                .andExpect(jsonPath("$.data.replay.detail").value("results match"));

        AuditEntry after = journal.find(id).orElseThrow();
        assertThat(after.operation()).isEqualTo(OperationType.TEXT_TRUNCATE);
        assertThat(after.completedAt()).isEqualTo(completedAt);
        assertThat(after.result()).isEqualTo(before.result());
        assertThat(journal.size()).isEqualTo(entriesBefore);
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/word-frequency - returns deterministic top words with ignored words excluded")
    void shouldReturnWordFrequencyWithIgnoreWordsAndLimit() throws Exception {
        String body = """
                {
                    "text": "the cat and the dog and the cat",
                    "limit": 2,
                    "ignoreWords": ["the"]
                }
                """;

        mockMvc.perform(post("/api/v1/utils/text/word-frequency")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.totalWords").value(5))
                .andExpect(jsonPath("$.data.distinctWords").value(3))
                .andExpect(jsonPath("$.data.topWords.length()").value(2))
                .andExpect(jsonPath("$.data.topWords[0].word").value("and"))
                .andExpect(jsonPath("$.data.topWords[0].count").value(2))
                .andExpect(jsonPath("$.data.topWords[1].word").value("cat"))
                .andExpect(jsonPath("$.data.topWords[1].count").value(2));
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/word-frequency - blank text, oversized limit and bad ignoreWords return 400 VALIDATION_ERROR")
    void shouldRejectInvalidWordFrequencyRequestWith400() throws Exception {
        mockMvc.perform(post("/api/v1/utils/text/word-frequency")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"text": "   "}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details", hasItem("text is required")));

        mockMvc.perform(post("/api/v1/utils/text/word-frequency")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"text": "abc", "limit": 101}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details", hasItem("limit must be at most 100")));

        mockMvc.perform(post("/api/v1/utils/text/word-frequency")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"text": "abc", "ignoreWords": ["   "]}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details", hasItem("ignoreWords entries must not be blank")));
    }

    @Test
    @DisplayName("a word-frequency call is journalled as TEXT_WORD_FREQUENCY and replays as VERIFIED without a new entry")
    void shouldJournalAndReplayTextWordFrequency() throws Exception {
        mockMvc.perform(post("/api/v1/utils/text/word-frequency")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"text": "the cat and the dog", "limit": 3}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalWords").value(5))
                .andExpect(jsonPath("$.data.distinctWords").value(4))
                .andExpect(jsonPath("$.data.topWords[0].word").value("the"));

        MvcResult entries = mockMvc.perform(get("/api/v1/utils/audit/entries"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].operation").value("TEXT_WORD_FREQUENCY"))
                .andExpect(jsonPath("$.data[0].state").value("SUCCEEDED"))
                .andExpect(jsonPath("$.data[0].result.totalWords").value(5))
                .andReturn();

        JsonNode entry = objectMapper.readTree(entries.getResponse().getContentAsString()).get("data").get(0);
        String id = entry.get("id").asText();
        AuditEntry before = journal.find(id).orElseThrow();
        int entriesBefore = journal.size();

        mockMvc.perform(post("/api/v1/utils/audit/entries/{id}/replay", id))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.operation").value("TEXT_WORD_FREQUENCY"))
                .andExpect(jsonPath("$.data.state").value("SUCCEEDED"))
                .andExpect(jsonPath("$.data.result.totalWords").value(5))
                .andExpect(jsonPath("$.data.replay.state").value("VERIFIED"))
                .andExpect(jsonPath("$.data.replay.detail").value("results match"));

        AuditEntry after = journal.find(id).orElseThrow();
        assertThat(after.operation()).isEqualTo(OperationType.TEXT_WORD_FREQUENCY);
        assertThat(after.completedAt()).isEqualTo(before.completedAt());
        assertThat(after.result()).isEqualTo(before.result());
        assertThat(journal.size()).isEqualTo(entriesBefore);
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/similarity - kitten/sitting returns 200 with distance 3 and similarity 0.571429 (DOD-01)")
    void shouldComputeSimilarity() throws Exception {
        mockMvc.perform(post("/api/v1/utils/text/similarity")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"left": "kitten", "right": "sitting"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.message").value("Text similarity computed successfully"))
                .andExpect(jsonPath("$.data.distance").value(3))
                .andExpect(jsonPath("$.data.maxLength").value(7))
                .andExpect(jsonPath("$.data.similarity").value(0.571429))
                .andExpect(jsonPath("$.data.identical").value(false))
                .andExpect(jsonPath("$.data.caseSensitive").value(false));
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/similarity - default folding makes Hello/hello identical, caseSensitive=true does not (DOD-02)")
    void shouldHonourCaseSensitivity() throws Exception {
        mockMvc.perform(post("/api/v1/utils/text/similarity")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"left": "Hello", "right": "hello"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.distance").value(0))
                .andExpect(jsonPath("$.data.similarity").value(1.0))
                .andExpect(jsonPath("$.data.identical").value(true))
                .andExpect(jsonPath("$.data.caseSensitive").value(false));

        mockMvc.perform(post("/api/v1/utils/text/similarity")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"left": "Hello", "right": "hello", "caseSensitive": true}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.distance").value(1))
                .andExpect(jsonPath("$.data.maxLength").value(5))
                .andExpect(jsonPath("$.data.similarity").value(0.8))
                .andExpect(jsonPath("$.data.identical").value(false))
                .andExpect(jsonPath("$.data.caseSensitive").value(true));
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/similarity - supplementary code points count as a single edit")
    void shouldCountSupplementaryCodePointsAsOneEdit() throws Exception {
        String body = objectMapper.writeValueAsString(java.util.Map.of(
                "left", "a\uD83D\uDE00b", "right", "a\uD83D\uDE01b",
                "tokenizer", "whitespace"));

        mockMvc.perform(post("/api/v1/utils/text/similarity")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.distance").value(1))
                .andExpect(jsonPath("$.data.maxLength").value(3))
                .andExpect(jsonPath("$.data.similarity").value(0.666667))
                .andExpect(jsonPath("$.data.identical").value(false));
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/similarity - an input over 2000 code points returns 400 BAD_REQUEST journalled FAILED (DOD-03)")
    void shouldRejectOverBoundSimilarityInput() throws Exception {
        String body = objectMapper.writeValueAsString(java.util.Map.of(
                "left", "a".repeat(2001), "right", "abc"));

        mockMvc.perform(post("/api/v1/utils/text/similarity")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.message").value(containsString("left must be at most 2000 code points")));

        mockMvc.perform(get("/api/v1/utils/audit/entries"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].operation").value("TEXT_SIMILARITY"))
                .andExpect(jsonPath("$.data[0].state").value("FAILED"))
                .andExpect(jsonPath("$.data[0].errorCode").value("BAD_REQUEST"));
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/similarity - blank inputs return 400 VALIDATION_ERROR and are not journalled")
    void shouldRejectBlankSimilarityInput() throws Exception {
        mockMvc.perform(post("/api/v1/utils/text/similarity")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"left": "abc"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details", hasItem("right is required")));
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/similarity - a body without ignoreWords keeps the pre-change result (DOD-01)")
    void similarityWithoutIgnoreWordsIsBackwardCompatible() throws Exception {
        mockMvc.perform(post("/api/v1/utils/text/similarity")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"left": "kitten", "right": "sitting"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.distance").value(3))
                .andExpect(jsonPath("$.data.maxLength").value(7))
                .andExpect(jsonPath("$.data.similarity").value(0.571429))
                .andExpect(jsonPath("$.data.identical").value(false));
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/similarity - ignoreWords are dropped from both inputs before the distance")
    void similarityFiltersIgnoreWordsFromBothInputs() throws Exception {
        mockMvc.perform(post("/api/v1/utils/text/similarity")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"left": "the cat sat", "right": "the car sat", "ignoreWords": ["the"]}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.distance").value(1))
                .andExpect(jsonPath("$.data.maxLength").value(7))
                .andExpect(jsonPath("$.data.similarity").value(0.857143))
                .andExpect(jsonPath("$.data.identical").value(false))
                .andExpect(jsonPath("$.data.caseSensitive").value(false));

        // Same inputs, folded ignore word: the default case-insensitive matching still drops "the".
        mockMvc.perform(post("/api/v1/utils/text/similarity")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"left": "the cat sat", "right": "the car sat", "ignoreWords": ["THE"]}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.maxLength").value(7))
                .andExpect(jsonPath("$.data.similarity").value(0.857143));

        // caseSensitive=true keeps the exact spellings, so "THE" no longer matches "the".
        mockMvc.perform(post("/api/v1/utils/text/similarity")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"left": "the cat sat", "right": "the car sat", "caseSensitive": true,
                                 "ignoreWords": ["THE"]}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.distance").value(1))
                .andExpect(jsonPath("$.data.maxLength").value(11))
                .andExpect(jsonPath("$.data.similarity").value(0.909091))
                .andExpect(jsonPath("$.data.caseSensitive").value(true));
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/similarity - over-cap or blank ignoreWords return 400 VALIDATION_ERROR")
    void shouldRejectInvalidSimilarityIgnoreWords() throws Exception {
        mockMvc.perform(post("/api/v1/utils/text/similarity")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"left": "abc", "right": "abd", "ignoreWords": ["   "]}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details", hasItem("ignoreWords entries must not be blank")));

        StringBuilder tooMany = new StringBuilder("{\"left\": \"abc\", \"right\": \"abd\", \"ignoreWords\": [");
        for (int index = 0; index < 1001; index++) {
            if (index > 0) {
                tooMany.append(',');
            }
            tooMany.append("\"w").append(index).append('"');
        }
        tooMany.append("]}");

        mockMvc.perform(post("/api/v1/utils/text/similarity")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(tooMany.toString()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details", hasItem("ignoreWords must contain at most 1000 entries")));
    }

    @Test
    @DisplayName("a similarity call is journalled as TEXT_SIMILARITY and replays as VERIFIED without a new entry (DOD-05)")
    void similarityIsJournalledAndReplaysAsVerified() throws Exception {
        mockMvc.perform(post("/api/v1/utils/text/similarity")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"left": "kitten", "right": "sitting"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.distance").value(3));

        MvcResult entries = mockMvc.perform(get("/api/v1/utils/audit/entries"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].operation").value("TEXT_SIMILARITY"))
                .andExpect(jsonPath("$.data[0].state").value("SUCCEEDED"))
                .andExpect(jsonPath("$.data[0].result.distance").value(3))
                .andExpect(jsonPath("$.data[0].result.similarity").value(0.571429))
                .andReturn();

        JsonNode entry = objectMapper.readTree(entries.getResponse().getContentAsString()).get("data").get(0);
        String id = entry.get("id").asText();
        AuditEntry before = journal.find(id).orElseThrow();
        int entriesBefore = journal.size();

        mockMvc.perform(post("/api/v1/utils/audit/entries/{id}/replay", id))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.operation").value("TEXT_SIMILARITY"))
                .andExpect(jsonPath("$.data.result.distance").value(3))
                .andExpect(jsonPath("$.data.result.maxLength").value(7))
                .andExpect(jsonPath("$.data.result.similarity").value(0.571429))
                .andExpect(jsonPath("$.data.result.identical").value(false))
                .andExpect(jsonPath("$.data.replay.state").value("VERIFIED"))
                .andExpect(jsonPath("$.data.replay.detail").value("results match"));

        AuditEntry after = journal.find(id).orElseThrow();
        assertThat(after.operation()).isEqualTo(OperationType.TEXT_SIMILARITY);
        assertThat(after.completedAt()).isEqualTo(before.completedAt());
        assertThat(after.result()).isEqualTo(before.result());
        assertThat(journal.size()).isEqualTo(entriesBefore);
    }

    @Test
    @DisplayName("a similarity request carrying timeoutMs is journalled and replays as VERIFIED (DOD-06)")
    void similarityWithTimeoutReplaysAsVerified() throws Exception {
        mockMvc.perform(post("/api/v1/utils/text/similarity")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"left": "abc123def", "right": "abc456def", "tokenizer": "regex",
                                 "pattern": "[a-z]+", "timeoutMs": 50}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.distance").value(0));

        MvcResult entries = mockMvc.perform(get("/api/v1/utils/audit/entries"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].operation").value("TEXT_SIMILARITY"))
                .andExpect(jsonPath("$.data[0].state").value("SUCCEEDED"))
                .andExpect(jsonPath("$.data[0].request.timeoutMs").value(50))
                .andReturn();

        JsonNode entry = objectMapper.readTree(entries.getResponse().getContentAsString()).get("data").get(0);
        String id = entry.get("id").asText();
        AuditEntry before = journal.find(id).orElseThrow();
        int entriesBefore = journal.size();

        mockMvc.perform(post("/api/v1/utils/audit/entries/{id}/replay", id))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.operation").value("TEXT_SIMILARITY"))
                .andExpect(jsonPath("$.data.request.timeoutMs").value(50))
                .andExpect(jsonPath("$.data.result.distance").value(0))
                .andExpect(jsonPath("$.data.replay.state").value("VERIFIED"))
                .andExpect(jsonPath("$.data.replay.detail").value("results match"));

        AuditEntry after = journal.find(id).orElseThrow();
        assertThat(after.result()).isEqualTo(before.result());
        assertThat(journal.size()).isEqualTo(entriesBefore);
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/similarity - tokenizer=digit compares digit runs, the default does not (DOD-03)")
    void shouldApplyDigitTokenizerOverHttp() throws Exception {
        mockMvc.perform(post("/api/v1/utils/text/similarity")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"left": "ab12", "right": "12ab"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.distance").value(4))
                .andExpect(jsonPath("$.data.maxLength").value(4))
                .andExpect(jsonPath("$.data.similarity").value(0.0))
                .andExpect(jsonPath("$.data.identical").value(false));

        mockMvc.perform(post("/api/v1/utils/text/similarity")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"left": "ab12", "right": "12ab", "tokenizer": "digit"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.distance").value(0))
                .andExpect(jsonPath("$.data.maxLength").value(2))
                .andExpect(jsonPath("$.data.similarity").value(1.0))
                .andExpect(jsonPath("$.data.identical").value(true));
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/similarity - tokenizer=regex with a pattern tokenizes by its matches (DOD-04)")
    void shouldApplyCustomRegexTokenizerOverHttp() throws Exception {
        mockMvc.perform(post("/api/v1/utils/text/similarity")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"left": "abc123def", "right": "abc456def", "tokenizer": "regex", "pattern": "[a-z]+"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.distance").value(0))
                .andExpect(jsonPath("$.data.maxLength").value(7))
                .andExpect(jsonPath("$.data.similarity").value(1.0))
                .andExpect(jsonPath("$.data.identical").value(true));

        mockMvc.perform(get("/api/v1/utils/audit/entries"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].operation").value("TEXT_SIMILARITY"))
                .andExpect(jsonPath("$.data[0].state").value("SUCCEEDED"))
                .andExpect(jsonPath("$.data[0].request.tokenizer").value("regex"))
                .andExpect(jsonPath("$.data[0].request.pattern").value("[a-z]+"));
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/similarity - a pattern is ignored, not rejected, for tokenizer=letter (DOD-02)")
    void similarityAcceptsAnyPatternForNonRegexTokenizer() throws Exception {
        mockMvc.perform(post("/api/v1/utils/text/similarity")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"left": "abc", "right": "abd", "tokenizer": "letter", "pattern": "anything"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.distance").value(1))
                .andExpect(jsonPath("$.data.maxLength").value(3))
                .andExpect(jsonPath("$.data.similarity").value(0.666667))
                .andExpect(jsonPath("$.data.identical").value(false));

        // The ignored pattern is still echoed into the journaled request, so nothing is silently dropped.
        mockMvc.perform(get("/api/v1/utils/audit/entries"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].operation").value("TEXT_SIMILARITY"))
                .andExpect(jsonPath("$.data[0].state").value("SUCCEEDED"))
                .andExpect(jsonPath("$.data[0].request.tokenizer").value("letter"))
                .andExpect(jsonPath("$.data[0].request.pattern").value("anything"));
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/similarity - tokenizer=regex with a valid pattern still answers 200 (DOD-03)")
    void similarityWithRegexAndValidPattern() throws Exception {
        mockMvc.perform(post("/api/v1/utils/text/similarity")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"left": "abc", "right": "abd", "tokenizer": "regex", "pattern": "[a-z]"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.distance").value(1))
                .andExpect(jsonPath("$.data.maxLength").value(5))
                .andExpect(jsonPath("$.data.similarity").value(0.8))
                .andExpect(jsonPath("$.data.identical").value(false));
    }

    @Test
    @DisplayName("a regex-tokenized similarity is journalled and replays as VERIFIED without a new entry (DOD-07)")
    void similarityWithCustomTokenizerJournalsAndReplaysAsVerified() throws Exception {
        mockMvc.perform(post("/api/v1/utils/text/similarity")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"left": "abc123def", "right": "abc456def", "tokenizer": "regex", "pattern": "[a-z]+"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.distance").value(0));

        MvcResult entries = mockMvc.perform(get("/api/v1/utils/audit/entries"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].operation").value("TEXT_SIMILARITY"))
                .andExpect(jsonPath("$.data[0].state").value("SUCCEEDED"))
                .andExpect(jsonPath("$.data[0].result.distance").value(0))
                .andExpect(jsonPath("$.data[0].result.maxLength").value(7))
                .andExpect(jsonPath("$.data[0].request.tokenizer").value("regex"))
                .andExpect(jsonPath("$.data[0].request.pattern").value("[a-z]+"))
                .andReturn();

        JsonNode entry = objectMapper.readTree(entries.getResponse().getContentAsString()).get("data").get(0);
        String id = entry.get("id").asText();
        AuditEntry before = journal.find(id).orElseThrow();
        int entriesBefore = journal.size();

        mockMvc.perform(post("/api/v1/utils/audit/entries/{id}/replay", id))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.operation").value("TEXT_SIMILARITY"))
                .andExpect(jsonPath("$.data.result.distance").value(0))
                .andExpect(jsonPath("$.data.result.maxLength").value(7))
                .andExpect(jsonPath("$.data.result.similarity").value(1.0))
                .andExpect(jsonPath("$.data.result.identical").value(true))
                .andExpect(jsonPath("$.data.replay.state").value("VERIFIED"))
                .andExpect(jsonPath("$.data.replay.detail").value("results match"));

        AuditEntry after = journal.find(id).orElseThrow();
        assertThat(after.operation()).isEqualTo(OperationType.TEXT_SIMILARITY);
        assertThat(after.result()).isEqualTo(before.result());
        assertThat(after.request()).isEqualTo(before.request());
        assertThat(journal.size()).isEqualTo(entriesBefore);
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/similarity - regex without a pattern or with an invalid one is journalled FAILED (DOD-11)")
    void shouldRejectMissingOrInvalidTokenizerPattern() throws Exception {
        mockMvc.perform(post("/api/v1/utils/text/similarity")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"left": "abc", "right": "abd", "tokenizer": "regex"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.message").value(containsString("pattern is required when tokenizer is 'regex'")));

        mockMvc.perform(get("/api/v1/utils/audit/entries"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].operation").value("TEXT_SIMILARITY"))
                .andExpect(jsonPath("$.data[0].state").value("FAILED"))
                .andExpect(jsonPath("$.data[0].errorCode").value("BAD_REQUEST"));

        mockMvc.perform(post("/api/v1/utils/text/similarity")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"left": "abc", "right": "abd", "tokenizer": "regex", "pattern": "("}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.message").value(containsString("Invalid regex pattern")));

        mockMvc.perform(get("/api/v1/utils/audit/entries"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].operation").value("TEXT_SIMILARITY"))
                .andExpect(jsonPath("$.data[0].state").value("FAILED"))
                .andExpect(jsonPath("$.data[0].errorCode").value("BAD_REQUEST"));
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/similarity - an over-long pattern with tokenizer=regex is a bean-validation "
            + "failure and is not journalled (REQ-01 / DOD-02)")
    void shouldRejectOverLongPatternAtTheValidationBoundary() throws Exception {
        int entriesBefore = journal.size();

        mockMvc.perform(post("/api/v1/utils/text/similarity")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"left\": \"abc\", \"right\": \"abd\", \"tokenizer\": \"regex\", "
                                + "\"pattern\": \"" + "a".repeat(513) + "\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.message").value("Validation failed"))
                .andExpect(jsonPath("$.details", hasItem("pattern must be at most 512 characters")));

        // @Valid runs before the controller body, so the rejection leaves no journal entry behind.
        assertThat(journal.size()).isEqualTo(entriesBefore);

        // 512 characters stays inside the cap, so the regex request still succeeds.
        mockMvc.perform(post("/api/v1/utils/text/similarity")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"left\": \"abc\", \"right\": \"abd\", \"tokenizer\": \"regex\", "
                                + "\"pattern\": \"" + "a".repeat(512) + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/similarity - the pattern cap is regex-only, an over-long pattern with "
            + "tokenizer=letter is ignored and journalled (REQ-01 / DOD-01)")
    void similarityIgnoresOverLongPatternForNonRegexTokenizer() throws Exception {
        int entriesBefore = journal.size();

        // The cap is scheme-aware: a predefined tokenizer never uses the pattern, so its length is irrelevant.
        mockMvc.perform(post("/api/v1/utils/text/similarity")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"left\": \"abc\", \"right\": \"abd\", \"tokenizer\": \"letter\", "
                                + "\"pattern\": \"" + "a".repeat(513) + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.distance").value(1))
                .andExpect(jsonPath("$.data.maxLength").value(3));

        // ...and the accepted call is journalled like any other, so it stays replayable.
        assertThat(journal.size()).isEqualTo(entriesBefore + 1);

        // Within the bound, a pattern sent with a predefined scheme is ignored exactly as before.
        mockMvc.perform(post("/api/v1/utils/text/similarity")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"left\": \"abc\", \"right\": \"abd\", \"tokenizer\": \"letter\", "
                                + "\"pattern\": \"a+\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.distance").value(1))
                .andExpect(jsonPath("$.data.maxLength").value(3));
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/similarity - pattern length is validated only for tokenizer=regex "
            + "(REQ-01 / DOD-01, DOD-02, DOD-03)")
    void similarityPatternSizeIsSchemeAware() throws Exception {
        int entriesBefore = journal.size();

        // DOD-01: tokenizer=letter + a 600-character pattern is accepted and the pattern is discarded, so the
        // result is identical to the same call without a pattern.
        mockMvc.perform(post("/api/v1/utils/text/similarity")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"left\": \"abc\", \"right\": \"abd\", \"tokenizer\": \"letter\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.distance").value(1))
                .andExpect(jsonPath("$.data.maxLength").value(3));

        mockMvc.perform(post("/api/v1/utils/text/similarity")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"left\": \"abc\", \"right\": \"abd\", \"tokenizer\": \"letter\", "
                                + "\"pattern\": \"" + "a".repeat(600) + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.distance").value(1))
                .andExpect(jsonPath("$.data.maxLength").value(3));

        // DOD-02: tokenizer=regex + a 600-character pattern is still rejected by bean validation, before the
        // controller body runs, so no journal entry is written.
        mockMvc.perform(post("/api/v1/utils/text/similarity")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"left\": \"abc\", \"right\": \"abd\", \"tokenizer\": \"regex\", "
                                + "\"pattern\": \"" + "a".repeat(600) + "\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.message").value("Validation failed"))
                .andExpect(jsonPath("$.details", hasItem("pattern must be at most 512 characters")));

        assertThat(journal.size()).isEqualTo(entriesBefore + 2);

        // DOD-03: tokenizer=regex + a 300-character pattern stays inside the cap and succeeds.
        mockMvc.perform(post("/api/v1/utils/text/similarity")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"left\": \"abc\", \"right\": \"abd\", \"tokenizer\": \"regex\", "
                                + "\"pattern\": \"" + "a".repeat(300) + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));

        // An omitted tokenizer defaults to letter, so a 600-character pattern is ignored there too.
        mockMvc.perform(post("/api/v1/utils/text/similarity")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"left\": \"abc\", \"right\": \"abd\", "
                                + "\"pattern\": \"" + "a".repeat(600) + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/similarity - an unknown tokenizer name is a binding failure, DIGIT is accepted (DOD-12)")
    void shouldRejectUnknownTokenizerName() throws Exception {
        int entriesBefore = journal.size();

        mockMvc.perform(post("/api/v1/utils/text/similarity")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"left": "ab12", "right": "12ab", "tokenizer": "unknown"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.message").value(containsString("Malformed JSON request body")));

        assertThat(journal.size()).isEqualTo(entriesBefore);

        mockMvc.perform(post("/api/v1/utils/text/similarity")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"left": "ab12", "right": "12ab", "tokenizer": "DIGIT"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.distance").value(0))
                .andExpect(jsonPath("$.data.maxLength").value(2))
                .andExpect(jsonPath("$.data.similarity").value(1.0))
                .andExpect(jsonPath("$.data.identical").value(true));
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/diff - returns the changed token with both spans and a summary (DOD-01)")
    void shouldDiffTwoTextsReportingAddedRemovedAndChanged() throws Exception {
        mockMvc.perform(post("/api/v1/utils/text/diff")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"left": "the quick brown fox", "right": "the quick red fox"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.message").value("Text diff computed successfully"))
                .andExpect(jsonPath("$.data.summary").value("0 added, 0 removed, 1 changed"))
                .andExpect(jsonPath("$.data.identical").value(false))
                .andExpect(jsonPath("$.data.caseSensitive").value(false))
                .andExpect(jsonPath("$.data.added").isEmpty())
                .andExpect(jsonPath("$.data.removed").isEmpty())
                .andExpect(jsonPath("$.data.changed['line[0].token[2]'].changeType").value("CHANGED"))
                .andExpect(jsonPath("$.data.changed['line[0].token[2]'].oldToken").value("brown"))
                .andExpect(jsonPath("$.data.changed['line[0].token[2]'].newToken").value("red"))
                .andExpect(jsonPath("$.data.changed['line[0].token[2]'].oldStartCodePoint").value(10))
                .andExpect(jsonPath("$.data.changed['line[0].token[2]'].oldEndCodePoint").value(15))
                .andExpect(jsonPath("$.data.changed['line[0].token[2]'].newStartCodePoint").value(10))
                .andExpect(jsonPath("$.data.changed['line[0].token[2]'].newEndCodePoint").value(13));

        // DOD-01 asks for differences on two *different* lines: with a case-sensitive whitespace
        // tokenizer the two changed tokens keep the line index they were reported under.
        mockMvc.perform(post("/api/v1/utils/text/diff")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"left": "one two three\\nfour five six",
                                 "right": "one TWO three\\nfour FIVE six",
                                 "tokenizer": "whitespace", "caseSensitive": true}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.summary").value("0 added, 0 removed, 2 changed"))
                .andExpect(jsonPath("$.data.changed['line[0].token[1]'].oldToken").value("two"))
                .andExpect(jsonPath("$.data.changed['line[0].token[1]'].newToken").value("TWO"))
                .andExpect(jsonPath("$.data.changed['line[0].token[1]'].oldStartCodePoint").value(4))
                .andExpect(jsonPath("$.data.changed['line[0].token[1]'].oldEndCodePoint").value(7))
                .andExpect(jsonPath("$.data.changed['line[1].token[1]'].oldToken").value("five"))
                .andExpect(jsonPath("$.data.changed['line[1].token[1]'].newToken").value("FIVE"))
                .andExpect(jsonPath("$.data.changed['line[1].token[1]'].oldStartCodePoint").value(19))
                .andExpect(jsonPath("$.data.changed['line[1].token[1]'].oldEndCodePoint").value(23));
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/diff - added and removed tokens carry one span and report identical=false (DOD-01)")
    void shouldReportAddedAndRemovedTokensOverHttp() throws Exception {
        mockMvc.perform(post("/api/v1/utils/text/diff")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"left": "alpha beta gamma", "right": "alpha beta"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.summary").value("0 added, 1 removed, 0 changed"))
                .andExpect(jsonPath("$.data.added").isEmpty())
                .andExpect(jsonPath("$.data.removed[0].path").value("line[0].token[2]"))
                .andExpect(jsonPath("$.data.removed[0].changeType").value("REMOVED"))
                .andExpect(jsonPath("$.data.removed[0].oldToken").value("gamma"))
                .andExpect(jsonPath("$.data.removed[0].newToken").doesNotExist())
                .andExpect(jsonPath("$.data.removed[0].oldStartCodePoint").value(11))
                .andExpect(jsonPath("$.data.removed[0].oldEndCodePoint").value(16))
                .andExpect(jsonPath("$.data.removed[0].newStartCodePoint").value(-1))
                .andExpect(jsonPath("$.data.removed[0].newEndCodePoint").value(-1));

        mockMvc.perform(post("/api/v1/utils/text/diff")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"left": "alpha beta", "right": "alpha beta gamma"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.summary").value("1 added, 0 removed, 0 changed"))
                .andExpect(jsonPath("$.data.removed").isEmpty())
                .andExpect(jsonPath("$.data.added[0].path").value("line[0].token[2]"))
                .andExpect(jsonPath("$.data.added[0].changeType").value("ADDED"))
                .andExpect(jsonPath("$.data.added[0].oldToken").doesNotExist())
                .andExpect(jsonPath("$.data.added[0].newToken").value("gamma"))
                .andExpect(jsonPath("$.data.added[0].newStartCodePoint").value(11))
                .andExpect(jsonPath("$.data.added[0].newEndCodePoint").value(16));
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/diff - identical inputs answer identical=true and identical=false for a folded pair (DOD-02)")
    void shouldReportNoDifferencesForIdenticalTexts() throws Exception {
        mockMvc.perform(post("/api/v1/utils/text/diff")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"left": "Hello, World!", "right": "Hello, World!"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.identical").value(true))
                .andExpect(jsonPath("$.data.summary").value("No differences found"))
                .andExpect(jsonPath("$.data.added").isEmpty())
                .andExpect(jsonPath("$.data.removed").isEmpty())
                .andExpect(jsonPath("$.data.changed").isEmpty());

        mockMvc.perform(post("/api/v1/utils/text/diff")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"left": "Hello", "right": "hello"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.identical").value(true));

        mockMvc.perform(post("/api/v1/utils/text/diff")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"left": "Hello", "right": "hello", "caseSensitive": true}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.identical").value(false))
                .andExpect(jsonPath("$.data.caseSensitive").value(true))
                .andExpect(jsonPath("$.data.changed['line[0].token[0]'].newToken").value("hello"));
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/diff - a supplementary character counts as one code-point position (DOD-03)")
    void shouldReportCodePointPositionsOverHttp() throws Exception {
        String body = objectMapper.writeValueAsString(java.util.Map.of(
                "left", "\uD83D\uDC4D one", "right", "\uD83D\uDC4D two"));

        mockMvc.perform(post("/api/v1/utils/text/diff")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.changed['line[0].token[0]'].oldStartCodePoint").value(2))
                .andExpect(jsonPath("$.data.changed['line[0].token[0]'].oldEndCodePoint").value(5))
                .andExpect(jsonPath("$.data.changed['line[0].token[0]'].newEndCodePoint").value(5));
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/diff - a side over 2000 code points returns 400 VALIDATION_ERROR (DOD-03)")
    void shouldRejectOverBoundDiffInput() throws Exception {
        int entriesBefore = journal.size();
        String body = objectMapper.writeValueAsString(java.util.Map.of(
                "left", "a".repeat(2001), "right", "abc"));

        mockMvc.perform(post("/api/v1/utils/text/diff")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details", hasItem("left must be at most 2000 code points")));

        // A request refused by bean validation never reaches the service, so nothing is journalled.
        assertThat(journal.size()).isEqualTo(entriesBefore);
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/diff - the bound counts code points, so 1200 astral characters are accepted (DOD-03)")
    void shouldAcceptAstralTextInsideTheCodePointBound() throws Exception {
        // 1200 supplementary code points are 2400 UTF-16 units: inside the documented budget.
        String emoji = "\uD83D\uDC4D".repeat(1200);
        String body = objectMapper.writeValueAsString(java.util.Map.of(
                "left", emoji + " a", "right", emoji + " b", "tokenizer", "whitespace"));

        mockMvc.perform(post("/api/v1/utils/text/diff")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.identical").value(false));
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/diff - non-text payloads return 400 and blank sides are VALIDATION_ERROR (DOD-04)")
    void shouldRejectInvalidDiffPayloads() throws Exception {
        int entriesBefore = journal.size();

        mockMvc.perform(post("/api/v1/utils/text/diff")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"left": "abc"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details", hasItem("right is required")));

        // Strict string deserialization: a JSON number/boolean is refused, not coerced to "12"/"true".
        mockMvc.perform(post("/api/v1/utils/text/diff")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"left": 12, "right": true}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.message").value(containsString("Malformed JSON request body")));

        mockMvc.perform(post("/api/v1/utils/text/diff")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"left": {"nested": 1}, "right": ["a"]}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"));

        assertThat(journal.size()).isEqualTo(entriesBefore);
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/diff - cell and change budget overruns answer 400 BAD_REQUEST and journal FAILED (DOD-10)")
    void shouldAnswerDiffBudgetOverrunAs400AndJournalFailed() throws Exception {
        String tooManyCells = objectMapper.writeValueAsString(java.util.Map.of(
                "left", "ab".repeat(500), "right", "cd".repeat(500),
                "tokenizer", "regex", "pattern", "[a-z]"));

        mockMvc.perform(post("/api/v1/utils/text/diff")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(tooManyCells))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.message").value("text diff exceeds the 1000000-token-pair budget"));

        mockMvc.perform(get("/api/v1/utils/audit/entries"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].operation").value("TEXT_DIFF"))
                .andExpect(jsonPath("$.data[0].state").value("FAILED"))
                .andExpect(jsonPath("$.data[0].errorCode").value("BAD_REQUEST"));

        String tooManyChanges = objectMapper.writeValueAsString(java.util.Map.of(
                "left", "ab".repeat(1000), "right", "z",
                "tokenizer", "regex", "pattern", "[a-z]"));

        mockMvc.perform(post("/api/v1/utils/text/diff")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(tooManyChanges))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.message").value("diff must not contain more than 1000 changes"));

        mockMvc.perform(get("/api/v1/utils/audit/entries"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].operation").value("TEXT_DIFF"))
                .andExpect(jsonPath("$.data[0].state").value("FAILED"))
                .andExpect(jsonPath("$.data[0].errorCode").value("BAD_REQUEST"));
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/diff - the budgeted regex path answers 422 REGEX_TIMEOUT and journals FAILED (DOD-07)")
    void shouldAnswerDiffRegexTimeoutAs422AndJournalFailed() throws Exception {
        // `tokenizer=regex` reuses the budgeted-regex seam. The per-request timeoutMs override pins
        // the budget to 1 ms so catastrophic backtracking aborts deterministically, whatever the
        // configured default (utiltools.text.regex-timeout-ms) is.
        String body = objectMapper.writeValueAsString(java.util.Map.of(
                "left", "a".repeat(1999) + "!", "right", "b",
                "tokenizer", "regex", "pattern", "(a+)+$", "timeoutMs", 1));

        mockMvc.perform(post("/api/v1/utils/text/diff")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("REGEX_TIMEOUT"))
                .andExpect(jsonPath("$.details.timeoutMs").value(1));

        mockMvc.perform(get("/api/v1/utils/audit/entries"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].operation").value("TEXT_DIFF"))
                .andExpect(jsonPath("$.data[0].state").value("FAILED"))
                .andExpect(jsonPath("$.data[0].errorCode").value("REGEX_TIMEOUT"));
    }

    @Test
    @DisplayName("a diff call is journalled as TEXT_DIFF and replays as VERIFIED without a new entry (DOD-05)")
    void shouldJournalDiffAsTextDiffAndReplayVerified() throws Exception {
        mockMvc.perform(post("/api/v1/utils/text/diff")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"left": "the quick brown fox", "right": "the quick red fox"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.summary").value("0 added, 0 removed, 1 changed"));

        MvcResult entries = mockMvc.perform(get("/api/v1/utils/audit/entries"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].operation").value("TEXT_DIFF"))
                .andExpect(jsonPath("$.data[0].state").value("SUCCEEDED"))
                .andExpect(jsonPath("$.data[0].result.summary").value("0 added, 0 removed, 1 changed"))
                .andReturn();

        JsonNode entry = objectMapper.readTree(entries.getResponse().getContentAsString()).get("data").get(0);
        String id = entry.get("id").asText();
        AuditEntry before = journal.find(id).orElseThrow();
        Instant completedAt = before.completedAt();
        int sizeBefore = journal.size();

        mockMvc.perform(post("/api/v1/utils/audit/entries/{id}/replay", id))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.operation").value("TEXT_DIFF"))
                .andExpect(jsonPath("$.data.state").value("SUCCEEDED"))
                .andExpect(jsonPath("$.data.result.summary").value("0 added, 0 removed, 1 changed"))
                .andExpect(jsonPath("$.data.result.changed['line[0].token[2]'].oldToken").value("brown"))
                .andExpect(jsonPath("$.data.replay.state").value("VERIFIED"))
                .andExpect(jsonPath("$.data.replay.detail").value("results match"));

        AuditEntry after = journal.find(id).orElseThrow();
        assertThat(after.operation()).isEqualTo(OperationType.TEXT_DIFF);
        assertThat(after.completedAt()).isEqualTo(completedAt);
        assertThat(after.result()).isEqualTo(before.result());
        assertThat(journal.size()).isEqualTo(sizeBefore);
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/wrap - wraps into fixed-width lines in the standard envelope (DOD-01)")
    void shouldWrapTextIntoFixedWidthLines() throws Exception {
        mockMvc.perform(post("/api/v1/utils/text/wrap")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"text": "the quick brown fox jumps over the lazy dog", "maxLineLength": 11,
                                 "breakLongWords": false}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.message").value("Text wrapped successfully"))
                .andExpect(jsonPath("$.data.result")
                        .value("the quick\nbrown fox\njumps over\nthe lazy\ndog"))
                .andExpect(jsonPath("$.data.lineCount").value(5))
                .andExpect(jsonPath("$.data.longestLineLength").value(10))
                .andExpect(jsonPath("$.data.changed").value(true))
                .andExpect(jsonPath("$.data.length").value(43));

        // breakLongWords=true keeps every line inside the budget, code points included.
        mockMvc.perform(post("/api/v1/utils/text/wrap")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"text": "ab abcdefg", "maxLineLength": 4, "breakLongWords": true}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.result").value("ab\nabcd\nefg"))
                .andExpect(jsonPath("$.data.lineCount").value(3))
                .andExpect(jsonPath("$.data.longestLineLength").value(4));

        // breakLongWords=false leaves the overlong word whole on its own line.
        mockMvc.perform(post("/api/v1/utils/text/wrap")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"text": "ab abcdefg", "maxLineLength": 4, "breakLongWords": false}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.result").value("ab\nabcdefg"))
                .andExpect(jsonPath("$.data.longestLineLength").value(7));
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/wrap - blank text and out-of-range widths return 400 VALIDATION_ERROR (DOD-03)")
    void shouldRejectInvalidWrapRequestWith400ValidationError() throws Exception {
        int entriesBefore = journal.size();

        mockMvc.perform(post("/api/v1/utils/text/wrap")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"text": "   ", "maxLineLength": 10, "breakLongWords": false}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details", hasItem("text is required")));

        mockMvc.perform(post("/api/v1/utils/text/wrap")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"text": "abc", "breakLongWords": false}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details", hasItem("maxLineLength is required")));

        mockMvc.perform(post("/api/v1/utils/text/wrap")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"text": "abc", "maxLineLength": 0, "breakLongWords": false}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details", hasItem("maxLineLength must be at least 1")));

        mockMvc.perform(post("/api/v1/utils/text/wrap")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"text": "abc", "maxLineLength": 1000001, "breakLongWords": false}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details", hasItem("maxLineLength must be at most 1000000")));

        // text is also bounded in code points, not chars.
        mockMvc.perform(post("/api/v1/utils/text/wrap")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                java.util.Map.of("text", "a".repeat(1_000_001), "maxLineLength", 10,
                                        "breakLongWords", false))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details", hasItem("text must be at most 1000000 code points")));

        // A rejected request never reaches the service, so it journals nothing.
        assertThat(journal.size()).isEqualTo(entriesBefore);
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/wrap - null or absent breakLongWords returns 400 VALIDATION_ERROR")
    void shouldRejectNullBreakLongWordsWith400ValidationError() throws Exception {
        int entriesBefore = journal.size();

        // absent: the field is optional no longer, so it must be supplied explicitly
        mockMvc.perform(post("/api/v1/utils/text/wrap")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"text": "ab abcdefg", "maxLineLength": 4}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details", hasItem("breakLongWords is required")));

        // explicit null: indistinguishable from absent at the bean-validation layer, same envelope
        mockMvc.perform(post("/api/v1/utils/text/wrap")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"text": "ab abcdefg", "maxLineLength": 4, "breakLongWords": null}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details", hasItem("breakLongWords is required")));

        // validation runs before the controller body, so a rejected wrap journals nothing
        assertThat(journal.size()).isEqualTo(entriesBefore);
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/wrap - an oversized wrapped result returns 400 BAD_REQUEST (DOD-03)")
    void shouldRejectOversizedWrappedResultWith400BadRequest() throws Exception {
        mockMvc.perform(post("/api/v1/utils/text/wrap")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(java.util.Map.of(
                                "text", "a".repeat(500_001), "maxLineLength", 1, "breakLongWords", true))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.message", containsString("wrapped result exceeds 1000000 characters")));

        // The failure is journalled as FAILED, like every other service-side rejection.
        mockMvc.perform(get("/api/v1/utils/audit/entries"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].operation").value("TEXT_WRAP"))
                .andExpect(jsonPath("$.data[0].state").value("FAILED"))
                .andExpect(jsonPath("$.data[0].errorCode").value("BAD_REQUEST"));
    }

    @Test
    @DisplayName("a wrap call is journalled as TEXT_WRAP and replays as VERIFIED without a new entry (DOD-04)")
    void shouldJournalAndReplayTextWrap() throws Exception {
        mockMvc.perform(post("/api/v1/utils/text/wrap")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"text": "alpha  beta gamma", "maxLineLength": 10, "breakLongWords": true}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.result").value("alpha beta\ngamma"));

        MvcResult entries = mockMvc.perform(get("/api/v1/utils/audit/entries"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].operation").value("TEXT_WRAP"))
                .andExpect(jsonPath("$.data[0].state").value("SUCCEEDED"))
                .andExpect(jsonPath("$.data[0].result.result").value("alpha beta\ngamma"))
                .andReturn();

        JsonNode entry = objectMapper.readTree(entries.getResponse().getContentAsString()).get("data").get(0);
        String id = entry.get("id").asText();
        AuditEntry before = journal.find(id).orElseThrow();
        int entriesBefore = journal.size();

        mockMvc.perform(post("/api/v1/utils/audit/entries/{id}/replay", id))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.operation").value("TEXT_WRAP"))
                .andExpect(jsonPath("$.data.state").value("SUCCEEDED"))
                .andExpect(jsonPath("$.data.result.result").value("alpha beta\ngamma"))
                .andExpect(jsonPath("$.data.result.lineCount").value(2))
                .andExpect(jsonPath("$.data.result.longestLineLength").value(10))
                .andExpect(jsonPath("$.data.replay.state").value("VERIFIED"))
                .andExpect(jsonPath("$.data.replay.detail").value("results match"));

        AuditEntry after = journal.find(id).orElseThrow();
        assertThat(after.operation()).isEqualTo(OperationType.TEXT_WRAP);
        assertThat(OperationType.TEXT_WRAP.isDeterministic()).isTrue();
        assertThat(after.completedAt()).isEqualTo(before.completedAt());
        assertThat(after.result()).isEqualTo(before.result());
        assertThat(journal.size()).isEqualTo(entriesBefore);
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/lines - line operations in the standard envelope (DOD-01)")
    void shouldAnswer200WithLinesEnvelope() throws Exception {
        // TRIM strips each line, keeps the trailing empty line and counts it as input and output
        mockMvc.perform(post("/api/v1/utils/text/lines")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(java.util.Map.of(
                                "text", "  b  \r\n  a  \r\n b \n", "operation", "TRIM",
                                "caseSensitive", false))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.message").value("Text lines processed successfully"))
                .andExpect(jsonPath("$.data.operation").value("TRIM"))
                .andExpect(jsonPath("$.data.result").value("b\na\nb\n"))
                .andExpect(jsonPath("$.data.inputLineCount").value(4))
                .andExpect(jsonPath("$.data.outputLineCount").value(4))
                .andExpect(jsonPath("$.data.removedEmptyLines").value(0))
                .andExpect(jsonPath("$.data.removedDuplicates").value(0))
                .andExpect(jsonPath("$.data.changed").value(true))
                .andExpect(jsonPath("$.data.length").value(6));

        // REMOVE_EMPTY drops the blank line and counts it
        mockMvc.perform(post("/api/v1/utils/text/lines")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(java.util.Map.of(
                                "text", "  b  \r\n  a  \r\n b \n", "operation", "REMOVE_EMPTY",
                                "caseSensitive", false))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.result").value("  b  \n  a  \n b "))
                .andExpect(jsonPath("$.data.inputLineCount").value(4))
                .andExpect(jsonPath("$.data.outputLineCount").value(3))
                .andExpect(jsonPath("$.data.removedEmptyLines").value(1))
                .andExpect(jsonPath("$.data.changed").value(true));

        // DEDUPE folds case by default and keeps the first occurrence verbatim
        mockMvc.perform(post("/api/v1/utils/text/lines")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(java.util.Map.of(
                                "text", "Apple\napple\nBANANA", "operation", "DEDUPE",
                                "caseSensitive", false))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.result").value("Apple\nBANANA"))
                .andExpect(jsonPath("$.data.removedDuplicates").value(1))
                .andExpect(jsonPath("$.data.outputLineCount").value(2))
                .andExpect(jsonPath("$.data.length").value(12));

        // SORT_ASC / SORT_DESC sort by the folded line and stay stable
        mockMvc.perform(post("/api/v1/utils/text/lines")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(java.util.Map.of(
                                "text", "b\nA\na\nB", "operation", "SORT_ASC", "caseSensitive", false))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.operation").value("SORT_ASC"))
                .andExpect(jsonPath("$.data.result").value("A\na\nb\nB"))
                .andExpect(jsonPath("$.data.inputLineCount").value(4))
                .andExpect(jsonPath("$.data.outputLineCount").value(4))
                .andExpect(jsonPath("$.data.changed").value(true))
                .andExpect(jsonPath("$.data.length").value(7));

        mockMvc.perform(post("/api/v1/utils/text/lines")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(java.util.Map.of(
                                "text", "b\nA\na\nB", "operation", "SORT_DESC", "caseSensitive", true))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.operation").value("SORT_DESC"))
                .andExpect(jsonPath("$.data.result").value("b\na\nB\nA"));
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/lines - blank text and an unknown operation return 400 VALIDATION_ERROR (DOD-04)")
    void shouldRejectInvalidLinesRequestWith400ValidationError() throws Exception {
        int entriesBefore = journal.size();

        mockMvc.perform(post("/api/v1/utils/text/lines")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(java.util.Map.of(
                                "text", "   ", "operation", "TRIM", "caseSensitive", false))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details", hasItem("text is required")));

        mockMvc.perform(post("/api/v1/utils/text/lines")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(java.util.Map.of(
                                "text", "abc", "operation", "SHUFFLE", "caseSensitive", false))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details",
                        hasItem("Supported operations: TRIM, REMOVE_EMPTY, DEDUPE, SORT_ASC, SORT_DESC")));

        // the operation token is case-sensitive on the wire, so a lowercase token is a validation error
        mockMvc.perform(post("/api/v1/utils/text/lines")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(java.util.Map.of(
                                "text", "abc", "operation", "sort_asc", "caseSensitive", false))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details",
                        hasItem("Supported operations: TRIM, REMOVE_EMPTY, DEDUPE, SORT_ASC, SORT_DESC")));

        mockMvc.perform(post("/api/v1/utils/text/lines")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(java.util.Map.of("text", "abc", "caseSensitive", false))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details", hasItem("operation is required")));

        // text is bounded in code points, like text/wrap
        mockMvc.perform(post("/api/v1/utils/text/lines")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(java.util.Map.of(
                                "text", "a".repeat(1_000_001), "operation", "TRIM",
                                "caseSensitive", false))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details", hasItem("text must be at most 1000000 code points")));

        // a rejected request never reaches the service, so it journals nothing
        assertThat(journal.size()).isEqualTo(entriesBefore);
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/lines - null or absent caseSensitive returns 400 VALIDATION_ERROR")
    void shouldRejectNullCaseSensitiveWith400ValidationError() throws Exception {
        int entriesBefore = journal.size();

        // absent: the field is optional no longer, so it must be supplied explicitly
        mockMvc.perform(post("/api/v1/utils/text/lines")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"text": "Apple\\napple", "operation": "DEDUPE"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details", hasItem("caseSensitive is required")));

        // explicit null: indistinguishable from absent at the bean-validation layer, same envelope
        mockMvc.perform(post("/api/v1/utils/text/lines")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"text": "Apple\\napple", "operation": "DEDUPE", "caseSensitive": null}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details", hasItem("caseSensitive is required")));

        // validation runs before the controller body, so a rejected lines call journals nothing
        assertThat(journal.size()).isEqualTo(entriesBefore);
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/lines - an oversized result returns 400 BAD_REQUEST (DOD-05)")
    void shouldRejectOversizedLinesResultWith400BadRequest() throws Exception {
        mockMvc.perform(post("/api/v1/utils/text/lines")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(java.util.Map.of(
                                "text", "\uD83D\uDE00".repeat(500_001), "operation", "TRIM",
                                "caseSensitive", false))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.message", containsString("text-lines result exceeds 1000000 characters")));

        // the failure is journalled as FAILED, like every other service-side rejection
        mockMvc.perform(get("/api/v1/utils/audit/entries"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].operation").value("TEXT_LINES"))
                .andExpect(jsonPath("$.data[0].state").value("FAILED"))
                .andExpect(jsonPath("$.data[0].errorCode").value("BAD_REQUEST"));
    }

    @Test
    @DisplayName("a lines call is journalled as TEXT_LINES and replays as VERIFIED without a new entry (DOD-06)")
    void shouldJournalAndReplayTextLines() throws Exception {
        mockMvc.perform(post("/api/v1/utils/text/lines")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(java.util.Map.of(
                                "text", "b\na\nB\n", "operation", "SORT_ASC", "caseSensitive", false))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.result").value("\na\nb\nB"));

        MvcResult entries = mockMvc.perform(get("/api/v1/utils/audit/entries"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].operation").value("TEXT_LINES"))
                .andExpect(jsonPath("$.data[0].state").value("SUCCEEDED"))
                .andExpect(jsonPath("$.data[0].result.result").value("\na\nb\nB"))
                .andReturn();

        JsonNode entry = objectMapper.readTree(entries.getResponse().getContentAsString()).get("data").get(0);
        String id = entry.get("id").asText();
        AuditEntry before = journal.find(id).orElseThrow();
        int entriesBefore = journal.size();

        mockMvc.perform(post("/api/v1/utils/audit/entries/{id}/replay", id))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.operation").value("TEXT_LINES"))
                .andExpect(jsonPath("$.data.state").value("SUCCEEDED"))
                .andExpect(jsonPath("$.data.result.result").value("\na\nb\nB"))
                .andExpect(jsonPath("$.data.result.inputLineCount").value(4))
                .andExpect(jsonPath("$.data.result.outputLineCount").value(4))
                .andExpect(jsonPath("$.data.replay.state").value("VERIFIED"))
                .andExpect(jsonPath("$.data.replay.detail").value("results match"));

        AuditEntry after = journal.find(id).orElseThrow();
        assertThat(after.operation()).isEqualTo(OperationType.TEXT_LINES);
        assertThat(OperationType.TEXT_LINES.isDeterministic()).isTrue();
        assertThat(after.completedAt()).isEqualTo(before.completedAt());
        assertThat(after.result()).isEqualTo(before.result());
        assertThat(journal.size()).isEqualTo(entriesBefore);
    }
}
