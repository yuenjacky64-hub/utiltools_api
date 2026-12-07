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

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * HTTP-level contract for {@code POST /api/v1/utils/text/pad}.
 *
 * <p>The suite deliberately sends a lower-case {@code alignment} in the success case: the endpoint accepts
 * any casing and echoes the canonical upper-case value, which is what the journal therefore stores.</p>
 */
@WebMvcTest({TextController.class, AuditController.class})
@Import({AuditTestSupport.class, AuditJournalService.class, AuditedOperations.class, AuditReplayService.class,
        CryptoService.class, DateTimeService.class, JsonService.class, TextService.class,
        GlobalExceptionHandler.class, ResilienceConfig.class})
@TestPropertySource(properties = {"utiltools.audit.max-entries=200", "utiltools.audit.max-replay-bytes=65536"})
class TextPadControllerTest {

    /** U+1F642 SLIGHTLY SMILING FACE: one code point, two UTF-16 units. */
    private static final String ASTRAL = "\uD83D\uDE42";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private AuditJournalService journal;

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    @DisplayName("POST /api/v1/utils/text/pad - right-aligns '7' to width 4 (DOD-01)")
    void shouldRightAlignToTargetWidth() throws Exception {
        mockMvc.perform(post("/api/v1/utils/text/pad")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"text": "7", "targetLength": 4, "alignment": "RIGHT"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.message").value("Text padded successfully"))
                .andExpect(jsonPath("$.data.result").value("   7"))
                .andExpect(jsonPath("$.data.alignment").value("RIGHT"))
                .andExpect(jsonPath("$.data.paddingAdded").value(3))
                .andExpect(jsonPath("$.data.changed").value(true))
                .andExpect(jsonPath("$.data.length").value(4));
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/pad - every alignment, a lower-case request and a custom pad character")
    void shouldServeEveryAlignment() throws Exception {
        mockMvc.perform(post("/api/v1/utils/text/pad")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"text": "ab", "targetLength": 5, "alignment": "left", "padCharacter": "-"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.result").value("ab---"))
                .andExpect(jsonPath("$.data.alignment").value("LEFT"));

        mockMvc.perform(post("/api/v1/utils/text/pad")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"text": "ab", "targetLength": 5, "alignment": "CENTER", "padCharacter": "-"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.result").value("-ab--"))
                .andExpect(jsonPath("$.data.alignment").value("CENTER"));

        // an explicit null padCharacter is the documented default, not a validation error
        mockMvc.perform(post("/api/v1/utils/text/pad")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"text": "ab", "targetLength": 3, "alignment": "right", "padCharacter": null}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.result").value(" ab"))
                .andExpect(jsonPath("$.data.alignment").value("RIGHT"));
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/pad - an astral pad character keeps code-point width and UTF-16 pairs (DOD-02)")
    void shouldPadWithAnAstralCharacterOverHttp() throws Exception {
        mockMvc.perform(post("/api/v1/utils/text/pad")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(java.util.Map.of(
                                "text", "ab", "targetLength", 3, "alignment", "RIGHT", "padCharacter", ASTRAL))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.result").value(ASTRAL + "ab"))
                .andExpect(jsonPath("$.data.paddingAdded").value(1))
                .andExpect(jsonPath("$.data.length").value(3))
                .andExpect(jsonPath("$.data.changed").value(true));
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/pad - an already wide text is unchanged and reports paddingAdded 0 (DOD-04)")
    void shouldReturnUnchangedTextWithoutCountingPadding() throws Exception {
        mockMvc.perform(post("/api/v1/utils/text/pad")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"text": "abcdef", "targetLength": 4, "alignment": "CENTER"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.result").value("abcdef"))
                .andExpect(jsonPath("$.data.alignment").value("CENTER"))
                .andExpect(jsonPath("$.data.paddingAdded").value(0))
                .andExpect(jsonPath("$.data.changed").value(false))
                .andExpect(jsonPath("$.data.length").value(6));
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/pad - invalid requests answer 400 VALIDATION_ERROR and journal nothing (DOD-03)")
    void shouldRejectInvalidRequestsWithoutJournalling() throws Exception {
        int entriesBefore = journal.size();

        // missing alignment
        mockMvc.perform(post("/api/v1/utils/text/pad")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"text": "7", "targetLength": 4}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details", hasItem("alignment is required")));

        // blank alignment
        mockMvc.perform(post("/api/v1/utils/text/pad")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"text": "7", "targetLength": 4, "alignment": "   "}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));

        // missing targetLength
        mockMvc.perform(post("/api/v1/utils/text/pad")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"text": "7", "alignment": "LEFT"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details", hasItem("targetLength is required")));

        // out-of-range targetLength
        mockMvc.perform(post("/api/v1/utils/text/pad")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"text": "7", "targetLength": 0, "alignment": "LEFT"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details", hasItem("targetLength must be between 1 and 1000000")));

        mockMvc.perform(post("/api/v1/utils/text/pad")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"text": "7", "targetLength": 1000001, "alignment": "LEFT"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));

        // blank text
        mockMvc.perform(post("/api/v1/utils/text/pad")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"text": "  ", "targetLength": 4, "alignment": "LEFT"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details", hasItem("text is required")));

        // empty and multi-code-point pad characters
        mockMvc.perform(post("/api/v1/utils/text/pad")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"text": "7", "targetLength": 4, "alignment": "LEFT", "padCharacter": ""}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details", hasItem("padCharacter must be exactly one code point")));

        mockMvc.perform(post("/api/v1/utils/text/pad")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"text": "7", "targetLength": 4, "alignment": "LEFT", "padCharacter": "ab"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details", hasItem("padCharacter must be exactly one code point")));

        // an over-bound text is a bean-validation rejection, so it is 400 VALIDATION_ERROR as well
        mockMvc.perform(post("/api/v1/utils/text/pad")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(java.util.Map.of(
                                "text", "a".repeat(1_000_001), "targetLength", 1_000_001, "alignment", "LEFT"))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details", hasItem("text must be at most 1000000 code points")));

        assertThat(journal.size())
                .as("validation runs before the controller body, so no pad rejection is journalled")
                .isEqualTo(entriesBefore);
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/pad - a padded result past the bound answers 400 BAD_REQUEST (DOD-03)")
    void shouldRejectAnOversizedPaddedResultWith400BadRequest() throws Exception {
        // 500001 astral code points (1000002 UTF-16 units of text) padded to 500002 code points would be a
        // 1000004-unit result, past the 1000000-character result bound.
        String astralText = ASTRAL.repeat(500_001);
        mockMvc.perform(post("/api/v1/utils/text/pad")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(java.util.Map.of(
                                "text", astralText, "targetLength", 500_002, "alignment", "LEFT"))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.message",
                        containsString("padded result exceeds 1000000 characters")));

        mockMvc.perform(get("/api/v1/utils/audit/entries"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].operation").value("TEXT_PAD"))
                .andExpect(jsonPath("$.data[0].state").value("FAILED"))
                .andExpect(jsonPath("$.data[0].errorCode").value("BAD_REQUEST"));
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/pad - journalled as TEXT_PAD and replayed as VERIFIED (DOD-03)")
    void shouldJournalAndReplayTextPad() throws Exception {
        mockMvc.perform(post("/api/v1/utils/text/pad")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"text": "ab", "targetLength": 5, "alignment": "center", "padCharacter": "-"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.result").value("-ab--"));

        MvcResult entries = mockMvc.perform(get("/api/v1/utils/audit/entries"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].operation").value("TEXT_PAD"))
                .andExpect(jsonPath("$.data[0].state").value("SUCCEEDED"))
                .andExpect(jsonPath("$.data[0].result.result").value("-ab--"))
                .andReturn();

        JsonNode entry = objectMapper.readTree(entries.getResponse().getContentAsString()).get("data").get(0);
        String id = entry.get("id").asText();
        AuditEntry before = journal.find(id).orElseThrow();
        int entriesBefore = journal.size();

        mockMvc.perform(post("/api/v1/utils/audit/entries/{id}/replay", id))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.operation").value("TEXT_PAD"))
                .andExpect(jsonPath("$.data.state").value("SUCCEEDED"))
                .andExpect(jsonPath("$.data.result.result").value("-ab--"))
                .andExpect(jsonPath("$.data.result.alignment").value("CENTER"))
                .andExpect(jsonPath("$.data.result.paddingAdded").value(3))
                .andExpect(jsonPath("$.data.replay.state").value("VERIFIED"))
                .andExpect(jsonPath("$.data.replay.detail").value("results match"));

        AuditEntry after = journal.find(id).orElseThrow();
        assertThat(after.operation()).isEqualTo(OperationType.TEXT_PAD);
        assertThat(OperationType.TEXT_PAD.isDeterministic()).isTrue();
        assertThat(after.completedAt()).isEqualTo(before.completedAt());
        assertThat(after.result()).isEqualTo(before.result());
        assertThat(journal.size()).isEqualTo(entriesBefore);
    }

    @Test
    @DisplayName("POST /api/v1/utils/text/pad - a defaulted padCharacter still replays VERIFIED")
    void shouldReplayADefaultedPadCharacter() throws Exception {
        mockMvc.perform(post("/api/v1/utils/text/pad")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"text": "7", "targetLength": 3, "alignment": "RIGHT"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.result").value("  7"));

        MvcResult entries = mockMvc.perform(get("/api/v1/utils/audit/entries"))
                .andExpect(jsonPath("$.data[0].operation").value("TEXT_PAD"))
                .andReturn();
        String id = objectMapper.readTree(entries.getResponse().getContentAsString())
                .get("data").get(0).get("id").asText();

        mockMvc.perform(post("/api/v1/utils/audit/entries/{id}/replay", id))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.result.result").value("  7"))
                .andExpect(jsonPath("$.data.replay.state").value("VERIFIED"));
    }
}
