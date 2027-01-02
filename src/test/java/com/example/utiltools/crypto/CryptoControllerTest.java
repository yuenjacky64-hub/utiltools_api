package com.example.utiltools.crypto;

import com.example.utiltools.audit.AuditTestSupport;
import com.example.utiltools.audit.controller.AuditController;
import com.example.utiltools.audit.model.AuditEntry;
import com.example.utiltools.audit.model.JournalState;
import com.example.utiltools.audit.model.OperationType;
import com.example.utiltools.audit.model.ReplayState;
import com.example.utiltools.audit.service.AuditJournalService;
import com.example.utiltools.audit.service.AuditReplayService;
import com.example.utiltools.audit.service.AuditedOperations;
import com.example.utiltools.common.GlobalExceptionHandler;
import com.example.utiltools.datetime.service.DateTimeService;
import com.example.utiltools.json.service.JsonService;
import com.example.utiltools.text.service.TextService;
import com.example.utiltools.resilience.ResilienceConfig;
import com.example.utiltools.crypto.controller.CryptoController;
import com.example.utiltools.crypto.dto.IdnResponse;
import com.example.utiltools.crypto.dto.UrlParseResponse;
import com.example.utiltools.crypto.dto.UuidResponse;
import com.example.utiltools.crypto.dto.UuidV5Response;
import com.example.utiltools.crypto.dto.UuidV3Response;
import com.example.utiltools.crypto.service.CryptoService;
import com.fasterxml.jackson.databind.JsonNode;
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
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest({CryptoController.class, AuditController.class})
@Import({AuditTestSupport.class, AuditJournalService.class, AuditedOperations.class, AuditReplayService.class, CryptoService.class,
        DateTimeService.class, JsonService.class, TextService.class, ResilienceConfig.class,
        GlobalExceptionHandler.class})
@TestPropertySource(properties = {"utiltools.audit.max-entries=200", "utiltools.audit.max-replay-bytes=65536"})
class CryptoControllerTest {

    private static final String UUID_V7_PATTERN =
            "^[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$";

    private static final String UUID_V8_PATTERN =
            "^[0-9a-f]{8}-[0-9a-f]{4}-8[0-9a-f]{3}-8[0-9a-f]{3}-[0-9a-f]{12}$";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private AuditJournalService journal;

    @Autowired
    private AuditedOperations auditedOperations;

    @Autowired
    private RequestMappingHandlerMapping handlerMapping;

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    @DisplayName("POST /api/v1/utils/crypto/hash - should return SHA-256 digest")
    void shouldReturnSha256() throws Exception {
        String body = """
                {
                    "algorithm": "SHA-256",
                    "content": "Hello World"
                }
                """;

        mockMvc.perform(post("/api/v1/utils/crypto/hash")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.algorithm").value("SHA-256"))
                .andExpect(jsonPath("$.data.digest").value("a591a6d40bf420404a011733cfb7b190d62c65bf0bcda32b57b277d9ad9f146e"))
                .andExpect(jsonPath("$.data.isHmac").value(false));
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/hash - should bound content at 8192 characters")
    void shouldBoundHashContent() throws Exception {
        String atCap = "a".repeat(8192);
        String overCap = "a".repeat(8193);

        mockMvc.perform(post("/api/v1/utils/crypto/hash")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                Map.of("algorithm", "SHA-256", "content", overCap))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details")
                        .value(org.hamcrest.Matchers.hasItem("content must be at most 8192 characters")));

        mockMvc.perform(post("/api/v1/utils/crypto/hash")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                Map.of("algorithm", "SHA-256", "content", atCap))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.algorithm").value("SHA-256"))
                .andExpect(jsonPath("$.data.isHmac").value(false))
                .andExpect(jsonPath("$.data.digest").value(sha256Hex(atCap)));
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/hash - should bound secretKey at 8192 characters")
    void shouldBoundHashSecretKey() throws Exception {
        String atCap = "k".repeat(8192);
        String overCap = "k".repeat(8193);

        mockMvc.perform(post("/api/v1/utils/crypto/hash")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                Map.of("algorithm", "SHA-256", "content", "abc", "secretKey", overCap))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details")
                        .value(org.hamcrest.Matchers.hasItem("secretKey must be at most 8192 characters")));

        mockMvc.perform(post("/api/v1/utils/crypto/hash")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                Map.of("algorithm", "SHA-256", "content", "abc", "secretKey", atCap))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.algorithm").value("HmacSHA256"))
                .andExpect(jsonPath("$.data.isHmac").value(true));

        // An omitted secretKey still selects the plain digest.
        mockMvc.perform(post("/api/v1/utils/crypto/hash")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                Map.of("algorithm", "SHA-256", "content", "abc"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.isHmac").value(false));

        // A blank secretKey still selects the plain digest.
        mockMvc.perform(post("/api/v1/utils/crypto/hash")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                Map.of("algorithm", "SHA-256", "content", "abc", "secretKey", "   "))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.isHmac").value(false));
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/hash - should not journal over-cap hash requests")
    void shouldNotJournalOverCapHashRequests() throws Exception {
        int before = (int) journal.list(200, null).stream()
                .filter(e -> e.operation() == OperationType.CRYPTO_HASH)
                .count();

        mockMvc.perform(post("/api/v1/utils/crypto/hash")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                Map.of("algorithm", "SHA-256", "content", "a".repeat(8193)))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));

        mockMvc.perform(post("/api/v1/utils/crypto/hash")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                Map.of("algorithm", "SHA-256", "content", "abc", "secretKey", "k".repeat(8193)))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));

        int after = (int) journal.list(200, null).stream()
                .filter(e -> e.operation() == OperationType.CRYPTO_HASH)
                .count();
        assertThat(after).isEqualTo(before);
    }

    private static String sha256Hex(String value) throws Exception {
        return HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/base64 - should encode string to Base64")
    void shouldEncodeBase64() throws Exception {
        String body = """
                {
                    "action": "ENCODE",
                    "content": "Hello World"
                }
                """;

        mockMvc.perform(post("/api/v1/utils/crypto/base64")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.action").value("ENCODE"))
                .andExpect(jsonPath("$.data.result").value("SGVsbG8gV29ybGQ="));
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/base64 - should reject a decode of invalid UTF-8 bytes with 400 BAD_REQUEST")
    void base64DecodeShouldRejectInvalidUtf8WithBadRequest() throws Exception {
        byte[][] invalidPayloads = {
                {(byte) 0xC3, (byte) 0x28},
                {(byte) 0xFF},
                {(byte) 0xE2, (byte) 0x82}
        };
        for (byte[] payload : invalidPayloads) {
            for (boolean urlSafe : new boolean[] {false, true}) {
                String encoded = urlSafe
                        ? Base64.getUrlEncoder().encodeToString(payload)
                        : Base64.getEncoder().encodeToString(payload);
                MvcResult result = mockMvc.perform(post("/api/v1/utils/crypto/base64")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(objectMapper.writeValueAsString(
                                        Map.of("action", "DECODE", "content", encoded, "urlSafe", urlSafe))))
                        .andExpect(status().isBadRequest())
                        .andExpect(jsonPath("$.success").value(false))
                        .andExpect(jsonPath("$.error").value("BAD_REQUEST"))
                        .andExpect(jsonPath("$.message").value(containsString(
                                "Invalid Base64 content: decoded bytes are not valid UTF-8")))
                        .andExpect(jsonPath("$.data").doesNotExist())
                        .andExpect(jsonPath("$.data.result").doesNotExist())
                        .andReturn();
                assertThat(result.getResponse().getContentAsString()).doesNotContain("\uFFFD");
            }
        }
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/base64 - rejected invalid UTF-8 decode is journalled FAILED with BAD_REQUEST")
    void base64DecodeShouldRecordFailedJournalEntry() throws Exception {
        Set<String> failedIdsBefore = journal.list(200, JournalState.FAILED).stream()
                .filter(e -> e.operation() == OperationType.CRYPTO_BASE64)
                .map(AuditEntry::id)
                .collect(Collectors.toSet());
        Set<String> succeededIdsBefore = journal.list(200, JournalState.SUCCEEDED).stream()
                .filter(e -> e.operation() == OperationType.CRYPTO_BASE64)
                .map(AuditEntry::id)
                .collect(Collectors.toSet());

        byte[] invalid = {(byte) 0xC3, (byte) 0x28};
        for (boolean urlSafe : new boolean[] {false, true}) {
            String encoded = urlSafe
                    ? Base64.getUrlEncoder().encodeToString(invalid)
                    : Base64.getEncoder().encodeToString(invalid);
            mockMvc.perform(post("/api/v1/utils/crypto/base64")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(
                                    Map.of("action", "DECODE", "content", encoded, "urlSafe", urlSafe))))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error").value("BAD_REQUEST"));
        }

        List<AuditEntry> newFailures = journal.list(200, JournalState.FAILED).stream()
                .filter(e -> e.operation() == OperationType.CRYPTO_BASE64)
                .filter(e -> !failedIdsBefore.contains(e.id()))
                .toList();
        assertThat(newFailures).hasSize(2);
        assertThat(newFailures).allSatisfy(entry -> {
            assertThat(entry.state()).isEqualTo(JournalState.FAILED);
            assertThat(entry.errorCode()).isEqualTo("BAD_REQUEST");
        });

        List<AuditEntry> newSuccesses = journal.list(200, JournalState.SUCCEEDED).stream()
                .filter(e -> e.operation() == OperationType.CRYPTO_BASE64)
                .filter(e -> !succeededIdsBefore.contains(e.id()))
                .toList();
        assertThat(newSuccesses).isEmpty();
    }

    @Test
    @DisplayName("GET /api/v1/utils/crypto/uuid - should generate UUID list")
    void shouldGenerateUuids() throws Exception {
        mockMvc.perform(get("/api/v1/utils/crypto/uuid")
                        .param("count", "3")
                        .param("compact", "false"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.count").value(3))
                .andExpect(jsonPath("$.data.uuids.length()").value(3));
    }

    @Test
    @DisplayName("GET /api/v1/utils/crypto/uuid?version=V7 - should return a sorted UUIDv7 list")
    void shouldReturnUuidV7List() throws Exception {
        String body = mockMvc.perform(get("/api/v1/utils/crypto/uuid")
                        .param("version", "V7")
                        .param("count", "5"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.version").value("V7"))
                .andExpect(jsonPath("$.data.count").value(5))
                .andExpect(jsonPath("$.data.uuids.length()").value(5))
                .andReturn()
                .getResponse()
                .getContentAsString();

        JsonNode uuids = objectMapper.readTree(body).path("data").path("uuids");
        List<String> values = new ArrayList<>();
        uuids.forEach(node -> values.add(node.asText()));

        assertThat(values).hasSize(5).isSorted();
        assertThat(values).allSatisfy(value -> assertThat(value).matches(UUID_V7_PATTERN));
    }

    @Test
    @DisplayName("GET /api/v1/utils/crypto/uuid?version=v7&compact=true - should return compact UUIDv7 values")
    void shouldReturnCompactUuidV7() throws Exception {
        String body = mockMvc.perform(get("/api/v1/utils/crypto/uuid")
                        .param("version", "v7")
                        .param("compact", "true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.version").value("V7"))
                .andExpect(jsonPath("$.data.count").value(1))
                .andExpect(jsonPath("$.data.uuids.length()").value(1))
                .andReturn()
                .getResponse()
                .getContentAsString();

        String uuid = objectMapper.readTree(body).path("data").path("uuids").get(0).asText();
        assertThat(uuid).matches("^[0-9a-f]{32}$");
        assertThat(uuid.charAt(12)).isEqualTo('7');
    }

    @Test
    @DisplayName("GET /api/v1/utils/crypto/uuid?version=V8 - should return two ascending UUIDv8 values")
    void shouldReturnUuidV8List() throws Exception {
        String body = mockMvc.perform(get("/api/v1/utils/crypto/uuid")
                        .param("version", "V8")
                        .param("count", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.version").value("V8"))
                .andExpect(jsonPath("$.data.count").value(2))
                .andExpect(jsonPath("$.data.uuids.length()").value(2))
                .andReturn()
                .getResponse()
                .getContentAsString();

        JsonNode uuids = objectMapper.readTree(body).path("data").path("uuids");
        List<String> values = new ArrayList<>();
        uuids.forEach(node -> values.add(node.asText()));

        assertThat(values).hasSize(2).isSorted();
        assertThat(values).allSatisfy(value -> {
            assertThat(value).matches(UUID_V8_PATTERN);
            assertThat(value.charAt(14)).isEqualTo('8');
        });
    }

    @Test
    @DisplayName("GET /api/v1/utils/crypto/uuid?version=v8&compact=true - should return compact UUIDv8 values")
    void shouldReturnCompactUuidV8() throws Exception {
        String body = mockMvc.perform(get("/api/v1/utils/crypto/uuid")
                        .param("version", "v8")
                        .param("compact", "true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.version").value("V8"))
                .andExpect(jsonPath("$.data.count").value(1))
                .andExpect(jsonPath("$.data.uuids.length()").value(1))
                .andReturn()
                .getResponse()
                .getContentAsString();

        String uuid = objectMapper.readTree(body).path("data").path("uuids").get(0).asText();
        assertThat(uuid).matches("^[0-9a-f]{32}$");
        assertThat(uuid.charAt(12)).isEqualTo('8');
    }

    @Test
    @DisplayName("GET /api/v1/utils/crypto/uuid?version=V8 - should reject invalid count and version with 400")
    void shouldRejectInvalidUuidV8Inputs() throws Exception {
        for (String count : List.of("0", "101")) {
            mockMvc.perform(get("/api/v1/utils/crypto/uuid")
                            .param("version", "V8")
                            .param("count", count))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.success").value(false))
                    .andExpect(jsonPath("$.error").value("BAD_REQUEST"))
                    .andExpect(jsonPath("$.message")
                            .value("UUID count must be between 1 and 100"));
        }

        mockMvc.perform(get("/api/v1/utils/crypto/uuid")
                        .param("version", "V8")
                        .param("count", "abc"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false));

        mockMvc.perform(get("/api/v1/utils/crypto/uuid")
                        .param("version", "V9"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.message")
                        .value(org.hamcrest.Matchers.containsString("Invalid version:")));

        List<AuditEntry> failed = journal.list(200, JournalState.FAILED).stream()
                .filter(e -> e.operation() == OperationType.CRYPTO_UUID)
                .toList();
        assertThat(failed).hasSizeGreaterThanOrEqualTo(3);
        assertThat(failed).allSatisfy(entry -> assertThat(entry.errorCode()).isEqualTo("BAD_REQUEST"));
    }

    @Test
    @DisplayName("GET /api/v1/utils/crypto/uuid?version=V8 - should journal and replay through CRYPTO_UUID")
    void shouldJournalAndReplayUuidV8() throws Exception {
        int before = (int) journal.list(200, null).stream()
                .filter(e -> e.operation() == OperationType.CRYPTO_UUID)
                .count();

        mockMvc.perform(get("/api/v1/utils/crypto/uuid")
                        .param("version", "V8")
                        .param("count", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.version").value("V8"));

        List<AuditEntry> entries = journal.list(200, null).stream()
                .filter(e -> e.operation() == OperationType.CRYPTO_UUID)
                .toList();
        assertThat(entries).hasSize(before + 1);

        AuditEntry entry = entries.get(0);
        assertThat(entry.state()).isEqualTo(JournalState.SUCCEEDED);
        assertThat(entry.replayable()).isTrue();
        assertThat(entry.request().path("version").asText()).isEqualTo("V8");
        assertThat(entry.request().path("count").asInt()).isEqualTo(2);
        assertThat(entry.request().path("compact").asBoolean()).isFalse();

        assertThat(OperationType.CRYPTO_UUID.isDeterministic()).isFalse();

        @SuppressWarnings("unchecked")
        Map<String, Object> storedRequest = objectMapper.convertValue(entry.request(), Map.class);
        UuidResponse replayed = (UuidResponse) auditedOperations.replayInvoke(
                OperationType.CRYPTO_UUID, storedRequest);

        assertThat(replayed.version()).isEqualTo("V8");
        assertThat(replayed.count()).isEqualTo(2);
        assertThat(replayed.uuids()).hasSize(2)
                .allSatisfy(uuid -> assertThat(uuid).matches(UUID_V8_PATTERN));
    }

    @Test
    @DisplayName("GET /api/v1/utils/crypto/uuid?version=V9 - should reject the unknown version with 400")
    void shouldRejectInvalidUuidVersion() throws Exception {
        mockMvc.perform(get("/api/v1/utils/crypto/uuid")
                        .param("version", "V9"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("Invalid version:")));
    }

    @Test
    @DisplayName("GET /api/v1/utils/crypto/uuid?version=V1&count=2 - should mint RFC 4122 UUIDv1 values")
    void shouldGenerateUuidV1() throws Exception {
        String body = mockMvc.perform(get("/api/v1/utils/crypto/uuid")
                        .param("version", "V1")
                        .param("count", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.version").value("V1"))
                .andExpect(jsonPath("$.data.count").value(2))
                .andReturn().getResponse().getContentAsString();

        JsonNode uuids = objectMapper.readTree(body).path("data").path("uuids");
        assertThat(uuids).hasSize(2);
        List<String> values = new ArrayList<>();
        uuids.forEach(node -> values.add(node.asText()));
        assertThat(values).doesNotHaveDuplicates();
        values.forEach(uuid -> {
            assertThat(uuid).matches("^[0-9a-f]{8}-[0-9a-f]{4}-1[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$");
            assertThat(uuid.charAt(14)).isEqualTo('1');
            assertThat("89ab").contains(String.valueOf(uuid.charAt(19)));
        });
    }

    @Test
    @DisplayName("GET /api/v1/utils/crypto/uuid?version=V6&compact=true - should mint compact RFC 9562 UUIDv6 values")
    void shouldGenerateUuidV6Compact() throws Exception {
        String body = mockMvc.perform(get("/api/v1/utils/crypto/uuid")
                        .param("version", "V6")
                        .param("compact", "true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.version").value("V6"))
                .andReturn().getResponse().getContentAsString();

        String uuid = objectMapper.readTree(body).path("data").path("uuids").get(0).asText();
        assertThat(uuid).matches("^[0-9a-f]{32}$");
        assertThat(uuid.charAt(12)).isEqualTo('6');
        assertThat("89ab").contains(String.valueOf(uuid.charAt(16)));
    }

    @Test
    @DisplayName("GET /api/v1/utils/crypto/uuid?version=V1 or V6 - should reject invalid count and unknown version with 400")
    void shouldRejectInvalidUuidV1AndV6Inputs() throws Exception {
        for (String version : List.of("V1", "V6")) {
            for (String count : List.of("0", "101")) {
                mockMvc.perform(get("/api/v1/utils/crypto/uuid")
                                .param("version", version)
                                .param("count", count))
                        .andExpect(status().isBadRequest())
                        .andExpect(jsonPath("$.success").value(false))
                        .andExpect(jsonPath("$.error").value("BAD_REQUEST"))
                        .andExpect(jsonPath("$.message")
                                .value("UUID count must be between 1 and 100"));
            }
        }

        mockMvc.perform(get("/api/v1/utils/crypto/uuid")
                        .param("version", "V9"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.message")
                        .value(org.hamcrest.Matchers.containsString("Invalid version:")))
                .andExpect(jsonPath("$.message")
                        .value(org.hamcrest.Matchers.containsString("Expected V1, V4, V6, V7 or V8.")));
    }

    @Test
    @DisplayName("GET /api/v1/utils/crypto/uuid/inspect - shouldInspectCanonicalV4")
    void shouldInspectCanonicalV4() throws Exception {
        String body = mockMvc.perform(get("/api/v1/utils/crypto/uuid/inspect")
                        .param("value", "550e8400-e29b-41d4-a716-446655440000"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.canonical").value("550e8400-e29b-41d4-a716-446655440000"))
                .andExpect(jsonPath("$.data.compact").value("550e8400e29b41d4a716446655440000"))
                .andExpect(jsonPath("$.data.version").value(4))
                .andExpect(jsonPath("$.data.variant").value("RFC_4122"))
                .andReturn()
                .getResponse()
                .getContentAsString();

        JsonNode data = objectMapper.readTree(body).path("data");
        assertThat(data.has("unixTimestampMillis")).isTrue();
        assertThat(data.path("unixTimestampMillis").isNull()).isTrue();
    }

    @Test
    @DisplayName("GET /api/v1/utils/crypto/uuid/inspect - shouldInspectV1VectorReturnsGregorianMillis")
    void shouldInspectV1VectorReturnsGregorianMillis() throws Exception {
        mockMvc.perform(get("/api/v1/utils/crypto/uuid/inspect")
                        .param("value", "f81d4fae-7dec-11d0-a765-00a0c91e6bf6"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.canonical").value("f81d4fae-7dec-11d0-a765-00a0c91e6bf6"))
                .andExpect(jsonPath("$.data.version").value(1))
                .andExpect(jsonPath("$.data.variant").value("RFC_4122"))
                .andExpect(jsonPath("$.data.unixTimestampMillis").value(854991792216L));
    }

    @Test
    @DisplayName("GET /api/v1/utils/crypto/uuid/inspect - shouldInspectV6VectorReturnsGregorianMillis")
    void shouldInspectV6VectorReturnsGregorianMillis() throws Exception {
        mockMvc.perform(get("/api/v1/utils/crypto/uuid/inspect")
                        .param("value", "1EC9414C-232A-6B00-B3C8-9F6BDECED846"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.canonical").value("1ec9414c-232a-6b00-b3c8-9f6bdeced846"))
                .andExpect(jsonPath("$.data.version").value(6))
                .andExpect(jsonPath("$.data.variant").value("RFC_4122"))
                .andExpect(jsonPath("$.data.unixTimestampMillis").value(1645557742000L));
    }

    @Test
    @DisplayName("GET /api/v1/utils/crypto/uuid/inspect - shouldInspectV8ReturnsNullTimestamp")
    void shouldInspectV8ReturnsNullTimestamp() throws Exception {
        String body = mockMvc.perform(get("/api/v1/utils/crypto/uuid/inspect")
                        .param("value", "017f22e2-79b0-8ccc-8ddd-0123456789ab"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.version").value(8))
                .andExpect(jsonPath("$.data.variant").value("RFC_4122"))
                .andReturn()
                .getResponse()
                .getContentAsString();

        JsonNode data = objectMapper.readTree(body).path("data");
        assertThat(data.has("unixTimestampMillis")).isTrue();
        assertThat(data.path("unixTimestampMillis").isNull()).isTrue();
    }

    @Test
    @DisplayName("GET /api/v1/utils/crypto/uuid/inspect - shouldRejectInvalidInspectInputAsBadRequest")
    void shouldRejectInvalidInspectInputAsBadRequest() throws Exception {
        for (String value : List.of(
                "   ",
                "550e8400e29b41d4a71644665544000",
                "550e8400e29b41d4a71644665544000g",
                "550e8-400e29b41d4a716446655440000",
                "550e8400-e29b-41d4-a716-44665544000")) {
            mockMvc.perform(get("/api/v1/utils/crypto/uuid/inspect").param("value", value))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.success").value(false))
                    .andExpect(jsonPath("$.error").value("BAD_REQUEST"));
        }

        mockMvc.perform(get("/api/v1/utils/crypto/uuid/inspect"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"));
    }

    @Test
    @DisplayName("GET /api/v1/utils/crypto/uuid/inspect - shouldNotJournalInspectCall")
    void shouldNotJournalInspectCall() throws Exception {
        int before = journal.list(200, null).size();

        mockMvc.perform(get("/api/v1/utils/crypto/uuid/inspect")
                        .param("value", "550e8400e29b41d4a716446655440000"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.version").value(4));

        mockMvc.perform(get("/api/v1/utils/crypto/uuid/inspect")
                        .param("value", "550e8400e29b41d4a71644665544000"))
                .andExpect(status().isBadRequest());

        assertThat(journal.list(200, null).size()).isEqualTo(before);
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/hash - should reject blank content")
    void shouldRejectBlankContent() throws Exception {
        String body = """
                {
                    "algorithm": "SHA-256",
                    "content": ""
                }
                """;

        mockMvc.perform(post("/api/v1/utils/crypto/hash")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));
    }
    @Test
    @DisplayName("POST /api/v1/utils/crypto/hash - should reject unsupported algorithm with validation error")
    void shouldRejectUnsupportedAlgorithmWithValidationError() throws Exception {
        mockMvc.perform(post("/api/v1/utils/crypto/hash")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"algorithm": "INVALID", "content": "test"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.message").value("Validation failed"))
                .andExpect(jsonPath("$.details[0]")
                        .value("Unsupported hash algorithm. Supported: SHA-224, SHA-256, SHA-384, SHA-512, SHA-512/224, SHA-512/256, SHA3-256, SHA3-384, SHA3-512, MD5, SHA-1"));
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/hash - should accept all supported algorithms case-insensitively")
    void shouldAcceptAllSupportedAlgorithmsCaseInsensitively() throws Exception {
        for (String algorithm : List.of("SHA-224", "SHA-256", "SHA-384", "SHA-512", "SHA-512/224", "SHA-512/256",
                "SHA-1", "MD5",
                "SHA3-256", "SHA3-384", "SHA3-512",
                "sha-224", "sha-256", "sha-384", "Sha-512", "sha-512/224", "Sha-512/256", "md5", "sha-1",
                "sha3-256", "sha3-384", "Sha3-512")) {
            mockMvc.perform(post("/api/v1/utils/crypto/hash")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"algorithm": "%s", "content": "test"}
                                    """.formatted(algorithm)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.success").value(true))
                    .andExpect(jsonPath("$.data.algorithm").value(algorithm.toUpperCase()));
        }
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/hash - should accept SHA384 alias and canonicalise to SHA-384")
    void shouldAcceptSha384Alias() throws Exception {
        mockMvc.perform(post("/api/v1/utils/crypto/hash")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"algorithm": "SHA384", "content": "abc"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.algorithm").value("SHA-384"))
                .andExpect(jsonPath("$.data.isHmac").value(false))
                .andExpect(jsonPath("$.data.digest").value(
                        "cb00753f45a35e8bb5a03d699ac65007272c32ab0eded1631a8b605a43ff5bed"
                                + "8086072ba1e7cc2358baeca134c825a7"));
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/hash - should accept SHA-224 and return the 56-char digest")
    void shouldAcceptSha224() throws Exception {
        mockMvc.perform(post("/api/v1/utils/crypto/hash")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"algorithm": "SHA-224", "content": "abc"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.algorithm").value("SHA-224"))
                .andExpect(jsonPath("$.data.isHmac").value(false))
                .andExpect(jsonPath("$.data.digest").value(
                        "23097d223405d8228642a477bda255b32aadbce4bda0b3f7e36c9da7"));
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/hash - should return the 64-hex SHA3-256 digest for abc")
    void shouldHashSha3Digests() throws Exception {
        mockMvc.perform(post("/api/v1/utils/crypto/hash")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"algorithm": "SHA3-256", "content": "abc"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.message").value("Hash generated successfully"))
                .andExpect(jsonPath("$.data.algorithm").value("SHA3-256"))
                .andExpect(jsonPath("$.data.isHmac").value(false))
                .andExpect(jsonPath("$.data.digest").value(
                        "3a985da74fe225b2045c172d6bd390bd855f086e3e9d525b46bfe24511431532"))
                .andExpect(jsonPath("$.data.digest").value(org.hamcrest.Matchers.hasLength(64)))
                .andExpect(jsonPath("$.timestamp").exists());
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/hash - should accept SHA-3 algorithms case-insensitively")
    void shouldAcceptSha3CaseInsensitively() throws Exception {
        for (String algorithm : List.of("sha3-256", "Sha3-384", "SHA3-512")) {
            mockMvc.perform(post("/api/v1/utils/crypto/hash")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"algorithm": "%s", "content": "abc"}
                                    """.formatted(algorithm)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.success").value(true))
                    .andExpect(jsonPath("$.data.algorithm").value(algorithm.toUpperCase()))
                    .andExpect(jsonPath("$.data.isHmac").value(false));
        }
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/hash - should hash the truncated SHA-512 digests and their aliases")
    void shouldHashSha512TruncatedAliasesThroughController() throws Exception {
        // Alias spelling, mixed case: canonical SHA-512/224 with the 56-hex NIST digest.
        mockMvc.perform(post("/api/v1/utils/crypto/hash")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"algorithm": "sha512/224", "content": "abc"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.algorithm").value("SHA-512/224"))
                .andExpect(jsonPath("$.data.isHmac").value(false))
                .andExpect(jsonPath("$.data.digest").value(
                        "4634270f707b6a54daae7530460842e20e37ed265ceee9a43e8924aa"))
                .andExpect(jsonPath("$.data.digest").value(org.hamcrest.Matchers.hasLength(56)));

        mockMvc.perform(post("/api/v1/utils/crypto/hash")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"algorithm": "Sha-512/256", "content": "abc"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.algorithm").value("SHA-512/256"))
                .andExpect(jsonPath("$.data.isHmac").value(false))
                .andExpect(jsonPath("$.data.digest").value(
                        "53048e2681941ef99b2e29b76b4c7dabe4c2d0c634fc6d46e0e2f13107e7af23"))
                .andExpect(jsonPath("$.data.digest").value(org.hamcrest.Matchers.hasLength(64)));

        // An unsupported truncated variant is rejected at the DTO gate before any digest work.
        mockMvc.perform(post("/api/v1/utils/crypto/hash")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"algorithm": "SHA-512/128", "content": "abc"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details[0]")
                        .value("Unsupported hash algorithm. Supported: SHA-224, SHA-256, SHA-384, SHA-512, SHA-512/224, SHA-512/256, SHA3-256, SHA3-384, SHA3-512, MD5, SHA-1"));
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/hash - should reject algorithm with surrounding whitespace or trailing characters")
    void shouldRejectAlgorithmWithSurroundingWhitespace() throws Exception {
        for (String algorithm : List.of(" SHA-256 ", " SHA-224 ", "SHA-224X")) {
            mockMvc.perform(post("/api/v1/utils/crypto/hash")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"algorithm": "%s", "content": "test"}
                                    """.formatted(algorithm)))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.success").value(false))
                    .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                    .andExpect(jsonPath("$.details[0]")
                            .value("Unsupported hash algorithm. Supported: SHA-224, SHA-256, SHA-384, SHA-512, SHA-512/224, SHA-512/256, SHA3-256, SHA3-384, SHA3-512, MD5, SHA-1"));
        }
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/hash - echoes X-Request-Id on success and error envelopes")
    void shouldCarryRequestIdInEnvelope() throws Exception {
        mockMvc.perform(post("/api/v1/utils/crypto/hash")
                        .header("X-Request-Id", "corr-crypto1234")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"algorithm": "SHA-256", "content": "Hello World"}
                                """))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Request-Id", "corr-crypto1234"))
                .andExpect(jsonPath("$.requestId").value("corr-crypto1234"));

        mockMvc.perform(post("/api/v1/utils/crypto/hash")
                        .header("X-Request-Id", "corr-crypto5678")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"algorithm": "NOPE-1", "content": "Hello World"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(header().string("X-Request-Id", "corr-crypto5678"))
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.requestId").value("corr-crypto5678"));
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/url - should encode for each mode")
    void shouldPercentEncodeViaController() throws Exception {
        mockMvc.perform(post("/api/v1/utils/crypto/url")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action": "ENCODE", "content": "a b/c?d=\\u00e9", "mode": "COMPONENT"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.message").value("URL operation completed successfully"))
                .andExpect(jsonPath("$.data.action").value("ENCODE"))
                .andExpect(jsonPath("$.data.mode").value("COMPONENT"))
                .andExpect(jsonPath("$.data.result").value("a%20b%2Fc%3Fd%3D%C3%A9"));

        mockMvc.perform(post("/api/v1/utils/crypto/url")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action": "encode", "content": "a b/c?d=\\u00e9", "mode": "path"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.mode").value("PATH"))
                .andExpect(jsonPath("$.data.result").value("a%20b/c%3Fd%3D%C3%A9"));

        mockMvc.perform(post("/api/v1/utils/crypto/url")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action": "ENCODE", "content": "a b/c?d=\\u00e9", "mode": "FORM"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.result").value("a+b%2Fc%3Fd%3D%C3%A9"));
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/url - should reject 8193-character content for ENCODE and DECODE")
    void shouldRejectOverCapUrlContentForEncodeAndDecode() throws Exception {
        for (String action : new String[] {"ENCODE", "DECODE"}) {
            String body = objectMapper.writeValueAsString(
                    Map.of("action", action, "content", "a".repeat(8193)));
            mockMvc.perform(post("/api/v1/utils/crypto/url")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(body))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));
        }
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/url over-cap - should record no audit-journal entry")
    void shouldNotJournalOverCapUrlRequests() throws Exception {
        int before = journal.list(200, null).size();

        for (String action : new String[] {"ENCODE", "DECODE"}) {
            String body = objectMapper.writeValueAsString(
                    Map.of("action", action, "content", "a".repeat(8193)));
            mockMvc.perform(post("/api/v1/utils/crypto/url")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(body))
                    .andExpect(status().isBadRequest());
        }

        // Bean validation short-circuits before AuditedOperations, so rejected oversized input
        // records no PENDING entry.
        assertThat(journal.list(200, null).size()).isEqualTo(before);
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/url - should accept exactly 8192 characters")
    void shouldAcceptAtCapUrlContent() throws Exception {
        // Every 'a' is an RFC 3986 unreserved byte, so COMPONENT encoding is the identity.
        String atCap = "a".repeat(8192);
        mockMvc.perform(post("/api/v1/utils/crypto/url")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                Map.of("action", "ENCODE", "content", atCap, "mode", "COMPONENT"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.action").value("ENCODE"))
                .andExpect(jsonPath("$.data.result").value(atCap));

        String atCapForm = "a%20".repeat(2048);
        assertThat(atCapForm).hasSize(8192);
        mockMvc.perform(post("/api/v1/utils/crypto/url")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                Map.of("action", "DECODE", "content", atCapForm, "mode", "FORM"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.action").value("DECODE"))
                .andExpect(jsonPath("$.data.result").value("a ".repeat(2048)));
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/url - should default mode to COMPONENT and decode round trips")
    void shouldDecodeUrlWithModeSemantics() throws Exception {
        mockMvc.perform(post("/api/v1/utils/crypto/url")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action": "DECODE", "content": "a%20b%2Fc"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.mode").value("COMPONENT"))
                .andExpect(jsonPath("$.data.result").value("a b/c"));

        mockMvc.perform(post("/api/v1/utils/crypto/url")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action": "DECODE", "content": "a+b", "mode": "FORM"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.result").value("a b"));

        mockMvc.perform(post("/api/v1/utils/crypto/url")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action": "DECODE", "content": "a+b", "mode": "COMPONENT"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.result").value("a+b"));

        mockMvc.perform(post("/api/v1/utils/crypto/url")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action": "DECODE", "content": "%2B", "mode": "FORM"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.result").value("+"));
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/url - should answer 400 for malformed escapes and invalid input")
    void shouldReturnValidationAndBadRequestErrors() throws Exception {
        for (String malformed : List.of("%2", "%ZZ", "%E9")) {
            mockMvc.perform(post("/api/v1/utils/crypto/url")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"action": "DECODE", "content": "%s", "mode": "COMPONENT"}
                                    """.formatted(malformed)))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.success").value(false))
                    .andExpect(jsonPath("$.error").value("BAD_REQUEST"));
        }

        mockMvc.perform(post("/api/v1/utils/crypto/url")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action": "SCRAMBLE", "content": "abc"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));

        mockMvc.perform(post("/api/v1/utils/crypto/url")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action": "ENCODE", "content": "abc", "mode": "SEGMENT"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));

        mockMvc.perform(post("/api/v1/utils/crypto/url")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action": "ENCODE", "content": "   "}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/url/parse - should return URL components and decoded parameters")
    void shouldParseUrlViaController() throws Exception {
        mockMvc.perform(post("/api/v1/utils/crypto/url/parse")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                    "url": "https://alice:s3cr3t@example.com:8443/a/b?tag=one&tag=two&empty=&q=a+b#frag"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.message").value("URL parse completed successfully"))
                .andExpect(jsonPath("$.data.scheme").value("https"))
                .andExpect(jsonPath("$.data.userInfo").value("alice:s3cr3t"))
                .andExpect(jsonPath("$.data.host").value("example.com"))
                .andExpect(jsonPath("$.data.port").value(8443))
                .andExpect(jsonPath("$.data.path").value("/a/b"))
                .andExpect(jsonPath("$.data.query").value("tag=one&tag=two&empty=&q=a+b"))
                .andExpect(jsonPath("$.data.fragment").value("frag"))
                .andExpect(jsonPath("$.data.parameters.length()").value(4))
                .andExpect(jsonPath("$.data.parameters[0].name").value("tag"))
                .andExpect(jsonPath("$.data.parameters[0].value").value("one"))
                .andExpect(jsonPath("$.data.parameters[1].name").value("tag"))
                .andExpect(jsonPath("$.data.parameters[1].value").value("two"))
                .andExpect(jsonPath("$.data.parameters[2].name").value("empty"))
                .andExpect(jsonPath("$.data.parameters[2].value").value(""))
                .andExpect(jsonPath("$.data.parameters[3].value").value("a b"));

        mockMvc.perform(post("/api/v1/utils/crypto/url/parse")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"url": "/api/v1/items"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.scheme").doesNotExist())
                .andExpect(jsonPath("$.data.host").doesNotExist())
                .andExpect(jsonPath("$.data.port").doesNotExist())
                .andExpect(jsonPath("$.data.path").value("/api/v1/items"))
                .andExpect(jsonPath("$.data.parameters.length()").value(0));
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/url/parse - malformed input returns 400 BAD_REQUEST, never 500")
    void shouldReturnBadRequestForUrlParse() throws Exception {
        for (String url : List.of(
                "https://example.com/a b",
                "https://example.com:99999999/path",
                "mailto:alice@example.com",
                "/path?a=%2",
                "/path/caf%C3%",
                "/path?a=%FF")) {
            String body = objectMapper.writeValueAsString(Map.of("url", url));
            mockMvc.perform(post("/api/v1/utils/crypto/url/parse")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(body))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error").value("BAD_REQUEST"));
        }

        mockMvc.perform(post("/api/v1/utils/crypto/url/parse")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"url": "   "}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));

        mockMvc.perform(post("/api/v1/utils/crypto/url/parse")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"url": "%s"}
                                """.formatted("x".repeat(8193))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));

        // An over-cap query list is rejected, never truncated.
        mockMvc.perform(post("/api/v1/utils/crypto/url/parse")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("url", urlWithParameters(129)))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"));
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/url/parse - journal and replay are SUCCEEDED and VERIFIED")
    void shouldJournalAndReplayUrlParseOperation() throws Exception {
        int before = (int) journal.list(200, null).stream()
                .filter(e -> e.operation() == OperationType.CRYPTO_URL_PARSE)
                .count();

        mockMvc.perform(post("/api/v1/utils/crypto/url/parse")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"url": "https://example.com/a?b=1&b=2#frag"}
                                """))
                .andExpect(status().isOk());

        AuditEntry entry = journal.list(200, null).stream()
                .filter(e -> e.operation() == OperationType.CRYPTO_URL_PARSE)
                .findFirst()
                .orElseThrow();
        assertThat(entry.state()).isEqualTo(JournalState.SUCCEEDED);
        assertThat(entry.replayable()).isTrue();
        assertThat(entry.result().path("host").asText()).isEqualTo("example.com");
        assertThat(entry.result().path("parameters")).hasSize(2);

        String replayBody = mockMvc.perform(post("/api/v1/utils/audit/entries/" + entry.id() + "/replay"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.replay.state").value(ReplayState.VERIFIED.name()))
                .andReturn()
                .getResponse()
                .getContentAsString();

        JsonNode replayed = objectMapper.readTree(replayBody).path("data");
        assertThat(replayed.path("state").asText()).isEqualTo(JournalState.SUCCEEDED.name());
        assertThat(replayed.path("completedAt").asText()).isEqualTo(entry.completedAt().toString());
        UrlParseResponse original = objectMapper.treeToValue(entry.result(), UrlParseResponse.class);
        UrlParseResponse replayedResult = objectMapper.treeToValue(replayed.path("result"), UrlParseResponse.class);
        assertThat(replayedResult).isEqualTo(original);
        assertThat(replayedResult.parameters()).hasSize(2);

        List<AuditEntry> after = journal.list(200, null).stream()
                .filter(e -> e.operation() == OperationType.CRYPTO_URL_PARSE)
                .toList();
        // The journal is bounded at 200 entries, so this window may evict an older
        // CRYPTO_URL_PARSE row while the call is journalled; assert growth of at most one
        // and that the new entry is visible rather than an exact window diff.
        assertThat(after).hasSizeLessThanOrEqualTo(before + 1);
        AuditEntry stored = after.stream().filter(e -> e.id().equals(entry.id())).findFirst().orElseThrow();
        assertThat(stored.state()).isEqualTo(JournalState.SUCCEEDED);
        assertThat(stored.result()).isEqualTo(entry.result());
        assertThat(stored.completedAt()).isEqualTo(entry.completedAt());
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/url/parse - a maximal 8192-char, 128-parameter URL stays replayable")
    void shouldKeepMaximalUrlParseReplayable() throws Exception {
        String url = maximalUrlParseUrl();
        assertThat(url).hasSize(8192);

        mockMvc.perform(post("/api/v1/utils/crypto/url/parse")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("url", url))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.parameters.length()").value(128));

        AuditEntry entry = journal.list(200, null).stream()
                .filter(e -> e.operation() == OperationType.CRYPTO_URL_PARSE)
                .findFirst()
                .orElseThrow();
        assertThat(entry.state()).isEqualTo(JournalState.SUCCEEDED);
        assertThat(entry.replayable()).isTrue();
        assertThat(entry.result().path("parameters")).hasSize(128);

        mockMvc.perform(post("/api/v1/utils/audit/entries/" + entry.id() + "/replay"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.replay.state").value(ReplayState.VERIFIED.name()))
                .andExpect(jsonPath("$.data.result.parameters.length()").value(128));
    }

    private static String maximalUrlParseUrl() {
        String prefix = "/deep/path?";
        List<String> pairs = new ArrayList<>();
        for (int i = 0; i < 128; i++) {
            pairs.add("k" + i + "=" + "v".repeat(56));
        }
        String url = prefix + String.join("&", pairs);
        int pad = 8192 - url.length();
        assertThat(pad).isGreaterThanOrEqualTo(0);
        pairs.set(pairs.size() - 1, pairs.get(pairs.size() - 1) + "v".repeat(pad));
        return prefix + String.join("&", pairs);
    }

    private static String urlWithParameters(int count) {
        StringBuilder url = new StringBuilder("/path?");
        for (int i = 0; i < count; i++) {
            if (i > 0) {
                url.append('&');
            }
            url.append('p').append(i).append('=').append(i);
        }
        return url.toString();
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/url/parse - is its own route, distinct from /url")
    void shouldExposeUrlParseAsItsOwnRoute() {
        Set<String> parsePatterns = handlerMapping.getHandlerMethods().entrySet().stream()
                .filter(e -> e.getValue().getMethod().getName().equals("parseUrl"))
                .map(e -> e.getKey().getPatternValues().toString())
                .collect(Collectors.toSet());
        Set<String> urlPatterns = handlerMapping.getHandlerMethods().entrySet().stream()
                .filter(e -> e.getValue().getMethod().getName().equals("url"))
                .map(e -> e.getKey().getPatternValues().toString())
                .collect(Collectors.toSet());

        assertThat(parsePatterns).containsExactly("[/api/v1/utils/crypto/url/parse]");
        assertThat(urlPatterns).containsExactly("[/api/v1/utils/crypto/url]");
        assertThat(handlerMapping.getHandlerMethods().entrySet().stream()
                .filter(e -> e.getValue().getMethod().getName().equals("parseUrl"))
                .count()).isEqualTo(1);
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/url - should journal a SUCCEEDED CRYPTO_URL entry")
    void shouldJournalUrlOperation() throws Exception {
        int before = (int) journal.list(200, null).stream()
                .filter(e -> e.operation() == OperationType.CRYPTO_URL)
                .count();

        mockMvc.perform(post("/api/v1/utils/crypto/url")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action": "ENCODE", "content": "a b", "mode": "PATH"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.result").value("a%20b"));

        List<AuditEntry> urls = journal.list(200, null).stream()
                .filter(e -> e.operation() == OperationType.CRYPTO_URL)
                .toList();
        assertThat(urls).hasSize(before + 1);
        AuditEntry entry = urls.get(0);
        assertThat(entry.state()).isEqualTo(JournalState.SUCCEEDED);
        assertThat(entry.replayable()).isTrue();
        assertThat(entry.result().path("result").asText()).isEqualTo("a%20b");

        mockMvc.perform(post("/api/v1/utils/crypto/url")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action": "DECODE", "content": "%2", "mode": "COMPONENT"}
                                """))
                .andExpect(status().isBadRequest());

        urls = journal.list(200, null).stream()
                .filter(e -> e.operation() == OperationType.CRYPTO_URL)
                .toList();
        assertThat(urls).hasSize(before + 2);
        assertThat(urls.get(0).state()).isEqualTo(JournalState.FAILED);
        assertThat(urls.get(0).errorCode()).isEqualTo("BAD_REQUEST");
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/url - replay of a CRYPTO_URL entry is VERIFIED and leaves it untouched")
    void shouldReplayUrlOperationAsVerified() throws Exception {
        mockMvc.perform(post("/api/v1/utils/crypto/url")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action": "ENCODE", "content": "a b", "mode": "PATH"}
                                """))
                .andExpect(status().isOk());

        int before = (int) journal.list(200, null).stream()
                .filter(e -> e.operation() == OperationType.CRYPTO_URL)
                .count();
        AuditEntry entry = journal.list(200, null).stream()
                .filter(e -> e.operation() == OperationType.CRYPTO_URL)
                .findFirst()
                .orElseThrow();

        String replayBody = mockMvc.perform(post("/api/v1/utils/audit/entries/" + entry.id() + "/replay"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.replay.state").value(ReplayState.VERIFIED.name()))
                .andReturn()
                .getResponse()
                .getContentAsString();

        JsonNode replayed = objectMapper.readTree(replayBody).path("data");
        assertThat(replayed.path("state").asText()).isEqualTo(JournalState.SUCCEEDED.name());
        assertThat(replayed.path("result").path("result").asText()).isEqualTo("a%20b");
        assertThat(replayed.path("completedAt").asText()).isEqualTo(entry.completedAt().toString());

        List<AuditEntry> after = journal.list(200, null).stream()
                .filter(e -> e.operation() == OperationType.CRYPTO_URL)
                .toList();
        assertThat(after).hasSize(before);
        AuditEntry stored = after.stream().filter(e -> e.id().equals(entry.id())).findFirst().orElseThrow();
        assertThat(stored.state()).isEqualTo(JournalState.SUCCEEDED);
        assertThat(stored.result()).isEqualTo(entry.result());
        assertThat(stored.completedAt()).isEqualTo(entry.completedAt());
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/base32 - should encode and decode RFC 4648 Base32")
    void shouldEncodeAndDecodeBase32() throws Exception {
        mockMvc.perform(post("/api/v1/utils/crypto/base32")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action": "ENCODE", "content": "foobar"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.action").value("ENCODE"))
                .andExpect(jsonPath("$.data.result").value("MZXW6YTBOI======"));

        mockMvc.perform(post("/api/v1/utils/crypto/base32")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action": "DECODE", "content": "MZXW6YTBOI======"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.action").value("DECODE"))
                .andExpect(jsonPath("$.data.result").value("foobar"));
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/base32 - should accept lowercase and unpadded decode input")
    void shouldDecodeBase32Tolerantly() throws Exception {
        mockMvc.perform(post("/api/v1/utils/crypto/base32")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action": "decode", "content": "mzxw6ytboi"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.action").value("DECODE"))
                .andExpect(jsonPath("$.data.result").value("foobar"));
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/base32 - should reject invalid input with the unified error envelope")
    void shouldRejectInvalidBase32() throws Exception {
        mockMvc.perform(post("/api/v1/utils/crypto/base32")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action": "DECODE", "content": "MZXW6YTBOI=====!"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"));

        mockMvc.perform(post("/api/v1/utils/crypto/base32")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action": "DECODE", "content": "MZXW6YTBO"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"));

        mockMvc.perform(post("/api/v1/utils/crypto/base32")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action": "ROT13", "content": "foobar"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));

        mockMvc.perform(post("/api/v1/utils/crypto/base32")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action": "ENCODE", "content": "   "}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/base32 - should journal and replay a CRYPTO_BASE32 entry")
    void shouldJournalAndReplayBase32Operation() throws Exception {
        mockMvc.perform(post("/api/v1/utils/crypto/base32")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action": "ENCODE", "content": "foobar"}
                                """))
                .andExpect(status().isOk());

        List<AuditEntry> entries = journal.list(200, null).stream()
                .filter(e -> e.operation() == OperationType.CRYPTO_BASE32)
                .toList();
        assertThat(entries).isNotEmpty();
        AuditEntry entry = entries.get(0);
        assertThat(entry.state()).isEqualTo(JournalState.SUCCEEDED);
        assertThat(entry.replayable()).isTrue();
        assertThat(entry.result().path("result").asText()).isEqualTo("MZXW6YTBOI======");

        String replayBody = mockMvc.perform(post("/api/v1/utils/audit/entries/" + entry.id() + "/replay"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.replay.state").value(ReplayState.VERIFIED.name()))
                .andReturn()
                .getResponse()
                .getContentAsString();

        JsonNode replayed = objectMapper.readTree(replayBody).path("data");
        assertThat(replayed.path("result").path("result").asText()).isEqualTo("MZXW6YTBOI======");
    }
    @Test
    @DisplayName("POST /api/v1/utils/crypto/base58 - should encode and decode the known vector")
    void base58ShouldEncodeAndDecodeKnownVector() throws Exception {
        mockMvc.perform(post("/api/v1/utils/crypto/base58")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action": "ENCODE", "content": "Hello World!"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.action").value("ENCODE"))
                .andExpect(jsonPath("$.data.result").value("2NEpo7TZRRrLZSi2U"));

        mockMvc.perform(post("/api/v1/utils/crypto/base58")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action": "decode", "content": "2NEpo7TZRRrLZSi2U"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.action").value("DECODE"))
                .andExpect(jsonPath("$.data.result").value("Hello World!"));
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/base58 - should reject invalid alphabet with 400")
    void base58ShouldRejectInvalidAlphabetWith400() throws Exception {
        mockMvc.perform(post("/api/v1/utils/crypto/base58")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action": "DECODE", "content": "0OIl"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"));

        mockMvc.perform(post("/api/v1/utils/crypto/base58")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action": "DECODE", "content": "5Q"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"));
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/base58 - should reject blank, oversized and bad action")
    void base58ShouldRejectBlankOversizedAndBadAction() throws Exception {
        mockMvc.perform(post("/api/v1/utils/crypto/base58")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action": "ENCODE", "content": "   "}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));

        String oversized = "a".repeat(8193);
        mockMvc.perform(post("/api/v1/utils/crypto/base58")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"action\": \"ENCODE\", \"content\": \"" + oversized + "\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));

        mockMvc.perform(post("/api/v1/utils/crypto/base58")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action": "ROT13", "content": "foobar"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));
    }

    // --- POST /api/v1/utils/crypto/base85 (UTILTOOLS-203) -------------------------------------

    @Test
    @DisplayName("POST /api/v1/utils/crypto/base85 - should encode and decode the known RFC 1924 vectors")
    void base85ShouldEncodeAndDecodeKnownVector() throws Exception {
        mockMvc.perform(post("/api/v1/utils/crypto/base85")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action": "ENCODE", "content": "Hello"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.action").value("ENCODE"))
                .andExpect(jsonPath("$.data.result").value("NM&qnZv"));

        mockMvc.perform(post("/api/v1/utils/crypto/base85")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action": "ENCODE", "content": "Hello World!"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.result").value("NM&qnZy;B1a%^NF"));

        mockMvc.perform(post("/api/v1/utils/crypto/base85")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action": "decode", "content": "NM&qnZy;B1a%^NF"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.action").value("DECODE"))
                .andExpect(jsonPath("$.data.result").value("Hello World!"));
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/base85 - should round-trip partial groups and Unicode over HTTP")
    void base85ShouldRoundTripPartialGroupsAndUnicode() throws Exception {
        for (String sample : new String[] {"a", "ab", "abc", "abcd", "Gr\u00fc\u00dfe \u65e5\u672c\u8a9e \ud83d\ude80"}) {
            String encodeBody = mockMvc.perform(post("/api/v1/utils/crypto/base85")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of("action", "ENCODE", "content", sample))))
                    .andExpect(status().isOk())
                    .andReturn()
                    .getResponse()
                    .getContentAsString();
            String encoded = objectMapper.readTree(encodeBody).path("data").path("result").asText();
            assertThat(encoded).hasSize((5 * sample.getBytes(StandardCharsets.UTF_8).length + 3) / 4);

            mockMvc.perform(post("/api/v1/utils/crypto/base85")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of("action", "DECODE", "content", encoded))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.result").value(sample));
        }
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/base85 - should reject invalid alphabet and non-UTF-8 with 400")
    void base85ShouldRejectInvalidAlphabetWith400() throws Exception {
        mockMvc.perform(post("/api/v1/utils/crypto/base85")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action": "DECODE", "content": "NM&q "}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"));

        // "~~~~~" folds to 0x0878_0EC4, which is not well-formed UTF-8: 400, never a 500.
        mockMvc.perform(post("/api/v1/utils/crypto/base85")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action": "DECODE", "content": "~~~~~"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"));
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/base85 - should reject blank, oversized and bad action")
    void base85ShouldRejectBlankOversizedAndBadAction() throws Exception {
        mockMvc.perform(post("/api/v1/utils/crypto/base85")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action": "ENCODE", "content": "   "}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));

        String oversized = "a".repeat(8193);
        int before = journal.list(200, null).size();
        mockMvc.perform(post("/api/v1/utils/crypto/base85")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"action\": \"ENCODE\", \"content\": \"" + oversized + "\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));
        assertThat(journal.list(200, null).size()).isEqualTo(before);

        mockMvc.perform(post("/api/v1/utils/crypto/base85")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action": "ROT13", "content": "foobar"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));

        mockMvc.perform(post("/api/v1/utils/crypto/base85")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                Map.of("action", "ENCODE", "content", "a".repeat(8192)))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.result").isNotEmpty());
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/base85 - should journal and replay a CRYPTO_BASE85 entry")
    void base85ShouldJournalAndReplayVerified() throws Exception {
        mockMvc.perform(post("/api/v1/utils/crypto/base85")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action": "ENCODE", "content": "Hello World!"}
                                """))
                .andExpect(status().isOk());

        List<AuditEntry> entries = journal.list(200, null).stream()
                .filter(e -> e.operation() == OperationType.CRYPTO_BASE85)
                .toList();
        assertThat(entries).isNotEmpty();
        AuditEntry entry = entries.get(0);
        assertThat(entry.state()).isEqualTo(JournalState.SUCCEEDED);
        assertThat(entry.replayable()).isTrue();
        assertThat(entry.result().path("result").asText()).isEqualTo("NM&qnZy;B1a%^NF");

        String replayBody = mockMvc.perform(post("/api/v1/utils/audit/entries/" + entry.id() + "/replay"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.replay.state").value(ReplayState.VERIFIED.name()))
                .andReturn()
                .getResponse()
                .getContentAsString();

        JsonNode replayed = objectMapper.readTree(replayBody).path("data");
        assertThat(replayed.path("result").path("result").asText()).isEqualTo("NM&qnZy;B1a%^NF");
    }

    // --- POST /api/v1/utils/crypto/base45 (UTILTOOLS-220) -------------------------------------

    @Test
    @DisplayName("POST /api/v1/utils/crypto/base45 - should encode and decode the known RFC 9285 vectors")
    void base45ShouldEncodeAndDecodeKnownVectors() throws Exception {
        mockMvc.perform(post("/api/v1/utils/crypto/base45")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action": "ENCODE", "content": "Hello!!"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.action").value("ENCODE"))
                .andExpect(jsonPath("$.data.result").value("%69 VD92EX0"));

        mockMvc.perform(post("/api/v1/utils/crypto/base45")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action": "encode", "content": "base-45"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.action").value("ENCODE"))
                .andExpect(jsonPath("$.data.result").value("UJCLQE7W581"));

        mockMvc.perform(post("/api/v1/utils/crypto/base45")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action": "DECODE", "content": "QED8WEX0"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.action").value("DECODE"))
                .andExpect(jsonPath("$.data.result").value("ietf!"));

        mockMvc.perform(post("/api/v1/utils/crypto/base45")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action": "decode", "content": "%69 VD92EX0"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.action").value("DECODE"))
                .andExpect(jsonPath("$.data.result").value("Hello!!"));
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/base45 - should reject blank, oversized and bad action")
    void base45ShouldRejectBlankOversizedAndBadAction() throws Exception {
        mockMvc.perform(post("/api/v1/utils/crypto/base45")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action": "ENCODE", "content": "   "}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(content().string(containsString("content is required")));

        String oversized = "a".repeat(8193);
        int before = journal.list(200, null).size();
        mockMvc.perform(post("/api/v1/utils/crypto/base45")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"action\": \"ENCODE\", \"content\": \"" + oversized + "\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(content().string(containsString("content must be at most 8192 characters")));
        assertThat(journal.list(200, null).size()).isEqualTo(before);

        mockMvc.perform(post("/api/v1/utils/crypto/base45")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action": "ROT13", "content": "Hello!!"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(content().string(containsString("action must be either ENCODE or DECODE")));

        mockMvc.perform(post("/api/v1/utils/crypto/base45")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"content": "Hello!!"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(content().string(containsString("action is required: ENCODE or DECODE")));

        mockMvc.perform(post("/api/v1/utils/crypto/base45")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                Map.of("action", "ENCODE", "content", "a".repeat(8192)))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.result").isNotEmpty());
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/base45 - should reject malformed Base45 and non-UTF-8 with 400")
    void base45ShouldRejectMalformedBase45AndNonUtf8() throws Exception {
        // Lowercase letters are outside the case-sensitive RFC 9285 alphabet.
        mockMvc.perform(post("/api/v1/utils/crypto/base45")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action": "DECODE", "content": "abc"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"))
                .andExpect(content().string(containsString(
                        "content contains a character outside the RFC 9285 Base45 alphabet: ")));

        // 4 characters is 3k+1: no encoder emits it.
        mockMvc.perform(post("/api/v1/utils/crypto/base45")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action": "DECODE", "content": "0000"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"))
                .andExpect(content().string(containsString("content is not a valid RFC 9285 Base45 length: ")));

        // "F5" is the encoding of the single byte 0xF0, which is not well-formed UTF-8: 400, never a 500.
        mockMvc.perform(post("/api/v1/utils/crypto/base45")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action": "DECODE", "content": "F5"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"))
                .andExpect(content().string(containsString(
                        "content decodes to bytes that are not valid UTF-8: ")));
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/base45 - should journal and replay a CRYPTO_BASE45 entry")
    void base45ShouldJournalAndReplayVerified() throws Exception {
        mockMvc.perform(post("/api/v1/utils/crypto/base45")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action": "ENCODE", "content": "Hello!!"}
                                """))
                .andExpect(status().isOk());

        List<AuditEntry> entries = journal.list(200, null).stream()
                .filter(e -> e.operation() == OperationType.CRYPTO_BASE45)
                .toList();
        assertThat(entries).isNotEmpty();
        AuditEntry entry = entries.get(0);
        assertThat(entry.state()).isEqualTo(JournalState.SUCCEEDED);
        assertThat(entry.replayable()).isTrue();
        assertThat(entry.result().path("result").asText()).isEqualTo("%69 VD92EX0");

        String replayBody = mockMvc.perform(post("/api/v1/utils/audit/entries/" + entry.id() + "/replay"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.replay.state").value(ReplayState.VERIFIED.name()))
                .andReturn()
                .getResponse()
                .getContentAsString();

        JsonNode replayed = objectMapper.readTree(replayBody).path("data");
        assertThat(replayed.path("result").path("result").asText()).isEqualTo("%69 VD92EX0");
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/base64 and base32 - should reject 8193-character content and accept 8192")
    void shouldRejectOverCapContentOnBase64AndBase32() throws Exception {
        String overCap = objectMapper.writeValueAsString(
                Map.of("action", "ENCODE", "content", "a".repeat(8193)));
        String atCap = objectMapper.writeValueAsString(
                Map.of("action", "ENCODE", "content", "a".repeat(8192)));

        for (String route : new String[] {"/api/v1/utils/crypto/base64", "/api/v1/utils/crypto/base32"}) {
            mockMvc.perform(post(route)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(overCap))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));

            mockMvc.perform(post(route)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(atCap))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.success").value(true))
                    .andExpect(jsonPath("$.data.action").value("ENCODE"))
                    .andExpect(jsonPath("$.data.result").isNotEmpty());
        }
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/base64 and base32 over-cap - should record no audit-journal entry")
    void shouldNotJournalOverCapCryptoRequests() throws Exception {
        int before = journal.list(200, null).size();
        String overCap = objectMapper.writeValueAsString(
                Map.of("action", "ENCODE", "content", "a".repeat(8193)));

        for (String route : new String[] {"/api/v1/utils/crypto/base64", "/api/v1/utils/crypto/base32"}) {
            mockMvc.perform(post(route)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(overCap))
                    .andExpect(status().isBadRequest());
        }

        // Bean validation short-circuits before AuditedOperations, so rejected oversized input
        // records no PENDING entry.
        assertThat(journal.list(200, null).size()).isEqualTo(before);
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/base58 - should journal and replay a CRYPTO_BASE58 entry")
    void base58ShouldJournalAndReplayVerified() throws Exception {
        mockMvc.perform(post("/api/v1/utils/crypto/base58")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action": "ENCODE", "content": "Hello World!"}
                                """))
                .andExpect(status().isOk());

        List<AuditEntry> entries = journal.list(200, null).stream()
                .filter(e -> e.operation() == OperationType.CRYPTO_BASE58)
                .toList();
        assertThat(entries).isNotEmpty();
        AuditEntry entry = entries.get(0);
        assertThat(entry.state()).isEqualTo(JournalState.SUCCEEDED);
        assertThat(entry.replayable()).isTrue();
        assertThat(entry.result().path("result").asText()).isEqualTo("2NEpo7TZRRrLZSi2U");

        String replayBody = mockMvc.perform(post("/api/v1/utils/audit/entries/" + entry.id() + "/replay"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.replay.state").value(ReplayState.VERIFIED.name()))
                .andReturn()
                .getResponse()
                .getContentAsString();

        JsonNode replayed = objectMapper.readTree(replayBody).path("data");
        assertThat(replayed.path("result").path("result").asText()).isEqualTo("2NEpo7TZRRrLZSi2U");
    }

    // --- POST /api/v1/utils/crypto/hex (UTILTOOLS-152) ----------------------------------------

    @Test
    @DisplayName("POST /api/v1/utils/crypto/hex - ENCODE Hello World")
    void hexShouldEncodeHelloWorld() throws Exception {
        mockMvc.perform(post("/api/v1/utils/crypto/hex")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action": "ENCODE", "content": "Hello World"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.action").value("ENCODE"))
                .andExpect(jsonPath("$.data.result").value("48656C6C6F20576F726C64"));
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/hex - DECODE both hex casings and round-trip Unicode")
    void hexShouldDecodeBothCasesAsHelloWorld() throws Exception {
        for (String encoded : new String[] {"48656c6c6f20576f726c64", "48656C6C6F20576F726C64"}) {
            mockMvc.perform(post("/api/v1/utils/crypto/hex")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"action\": \"decode\", \"content\": \"" + encoded + "\"}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.action").value("DECODE"))
                    .andExpect(jsonPath("$.data.result").value("Hello World"));
        }

        // Unicode round-trip through the HTTP layer.
        String unicode = "Gr\u00fc\u00dfe \u65e5\u672c\u8a9e \ud83d\ude80";
        String encodedBody = mockMvc.perform(post("/api/v1/utils/crypto/hex")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                Map.of("action", "ENCODE", "content", unicode))))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();
        String encodedHex = objectMapper.readTree(encodedBody).path("data").path("result").asText();
        assertThat(encodedHex).isEqualTo(encodedHex.toUpperCase(java.util.Locale.ROOT));

        mockMvc.perform(post("/api/v1/utils/crypto/hex")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                Map.of("action", "DECODE", "content", encodedHex))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.result").value(unicode));
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/hex - should return 400 for bad content, bad action and over-cap content")
    void hexShouldReturnBadRequestForInvalidContent() throws Exception {
        // Odd length, non-hex characters and byte sequences that are not valid UTF-8 -> 400 BAD_REQUEST.
        for (String bad : new String[] {"ABC", "4865G6", "48 65", "0x48", "FF", "C3"}) {
            mockMvc.perform(post("/api/v1/utils/crypto/hex")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of("action", "DECODE", "content", bad))))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.success").value(false))
                    .andExpect(jsonPath("$.error").value("BAD_REQUEST"));
        }

        // Blank content and unknown action are rejected by Bean Validation -> 400 VALIDATION_ERROR.
        mockMvc.perform(post("/api/v1/utils/crypto/hex")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action": "ENCODE", "content": "   "}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));

        mockMvc.perform(post("/api/v1/utils/crypto/hex")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action": "PATCH", "content": "foobar"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));

        // Over-cap (8193) content is rejected before AuditedOperations, so nothing is journalled.
        String oversized = "a".repeat(8193);
        int before = journal.list(200, null).size();
        mockMvc.perform(post("/api/v1/utils/crypto/hex")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"action\": \"ENCODE\", \"content\": \"" + oversized + "\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));
        assertThat(journal.list(200, null).size()).isEqualTo(before);

        // At-cap (8192) content is accepted.
        mockMvc.perform(post("/api/v1/utils/crypto/hex")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                Map.of("action", "ENCODE", "content", "a".repeat(8192)))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.result").isNotEmpty());
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/hex - is its own route and leaves sibling crypto routes intact")
    void hexShouldBeItsOwnRoute() throws Exception {
        mockMvc.perform(post("/api/v1/utils/crypto/base58")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action": "ENCODE", "content": "Hello World!"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.result").value("2NEpo7TZRRrLZSi2U"));

        mockMvc.perform(post("/api/v1/utils/crypto/base64")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action": "ENCODE", "content": "Hello World"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.result").value("SGVsbG8gV29ybGQ="));

        Set<String> hexRoutes = handlerMapping.getHandlerMethods().keySet().stream()
                .map(Object::toString)
                .filter(pattern -> pattern.contains("/api/v1/utils/crypto/hex"))
                .collect(Collectors.toSet());
        assertThat(hexRoutes).containsExactly("{POST [/api/v1/utils/crypto/hex]}");

        List<String> siblings = List.of(
                "{POST [/api/v1/utils/crypto/hash]}",
                "{POST [/api/v1/utils/crypto/base64]}",
                "{POST [/api/v1/utils/crypto/base32]}",
                "{POST [/api/v1/utils/crypto/base58]}",
                "{POST [/api/v1/utils/crypto/url]}",
                "{POST [/api/v1/utils/crypto/url/parse]}",
                "{POST [/api/v1/utils/crypto/jwt/decode]}",
                "{POST [/api/v1/utils/crypto/totp]}",
                "{GET [/api/v1/utils/crypto/uuid]}",
                "{GET [/api/v1/utils/crypto/uuid/inspect]}");
        Set<String> shipped = handlerMapping.getHandlerMethods().keySet().stream()
                .map(Object::toString)
                .collect(Collectors.toSet());
        for (String sibling : siblings) {
            assertThat(shipped).as("route present: " + sibling).contains(sibling);
        }
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/hex - should journal and replay a CRYPTO_HEX entry")
    void hexShouldJournalAndReplayVerified() throws Exception {
        mockMvc.perform(post("/api/v1/utils/crypto/hex")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action": "ENCODE", "content": "Hello World"}
                                """))
                .andExpect(status().isOk());

        List<AuditEntry> entries = journal.list(200, null).stream()
                .filter(e -> e.operation() == OperationType.CRYPTO_HEX)
                .toList();
        assertThat(entries).hasSize(1);
        AuditEntry entry = entries.get(0);
        assertThat(entry.state()).isEqualTo(JournalState.SUCCEEDED);
        assertThat(entry.replayable()).isTrue();
        assertThat(entry.result().path("result").asText()).isEqualTo("48656C6C6F20576F726C64");

        String replayBody = mockMvc.perform(post("/api/v1/utils/audit/entries/" + entry.id() + "/replay"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.replay.state").value(ReplayState.VERIFIED.name()))
                .andReturn()
                .getResponse()
                .getContentAsString();

        JsonNode replayed = objectMapper.readTree(replayBody).path("data");
        assertThat(replayed.path("result").path("result").asText()).isEqualTo("48656C6C6F20576F726C64");
        // Replay must not append a second journal entry.
        assertThat(journal.list(200, null).stream()
                .filter(e -> e.operation() == OperationType.CRYPTO_HEX)
                .count()).isEqualTo(1);
    }

    // --- POST /api/v1/utils/crypto/jwt/decode -------------------------------------------------

    private static final String JWT_KNOWN_TOKEN = "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9"
            + ".eyJzdWIiOiIxMjM0NTY3ODkwIiwibmFtZSI6IkpvaG4gRG9lIiwiaWF0IjoxNTE2MjM5MDIyfQ"
            + ".SflKxwRJSMeKKF2QT4fwpMeJf36POk6yJV_adQssw5c";
    private static final String JWT_KNOWN_SIGNATURE = "SflKxwRJSMeKKF2QT4fwpMeJf36POk6yJV_adQssw5c";

    @Test
    @DisplayName("POST /api/v1/utils/crypto/jwt/decode - should decode the HS256 example as unverified claims")
    void shouldDecodeHs256Example() throws Exception {
        mockMvc.perform(post("/api/v1/utils/crypto/jwt/decode")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"token\":\"" + JWT_KNOWN_TOKEN + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.algorithm").value("HS256"))
                .andExpect(jsonPath("$.data.type").value("JWT"))
                .andExpect(jsonPath("$.data.header.alg").value("HS256"))
                .andExpect(jsonPath("$.data.header.typ").value("JWT"))
                .andExpect(jsonPath("$.data.payload.sub").value("1234567890"))
                .andExpect(jsonPath("$.data.payload.name").value("John Doe"))
                .andExpect(jsonPath("$.data.payload.iat").value(1516239022))
                .andExpect(jsonPath("$.data.signaturePresent").value(true))
                .andExpect(jsonPath("$.data.signatureBytes").value(32))
                .andExpect(jsonPath("$.data.verified").value(false));
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/jwt/decode - should answer BAD_REQUEST for malformed and VALIDATION_ERROR for blank tokens")
    void shouldRejectMalformedAndBlankTokens() throws Exception {
        mockMvc.perform(post("/api/v1/utils/crypto/jwt/decode")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"token\":\"only-two.segments\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"));

        mockMvc.perform(post("/api/v1/utils/crypto/jwt/decode")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"token\":\"   \"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));

        mockMvc.perform(post("/api/v1/utils/crypto/jwt/decode")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/jwt/decode - should journal a replayable CRYPTO_JWT_DECODE entry")
    void shouldJournalJwtDecodeOperation() throws Exception {
        Set<String> before = journal.list(200, null).stream()
                .filter(e -> e.operation() == OperationType.CRYPTO_JWT_DECODE)
                .map(AuditEntry::id)
                .collect(Collectors.toSet());

        mockMvc.perform(post("/api/v1/utils/crypto/jwt/decode")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"token\":\"" + JWT_KNOWN_TOKEN + "\"}"))
                .andExpect(status().isOk());

        List<AuditEntry> entries = journal.list(200, null).stream()
                .filter(e -> e.operation() == OperationType.CRYPTO_JWT_DECODE)
                .filter(e -> !before.contains(e.id()))
                .toList();
        assertThat(entries).hasSize(1);
        AuditEntry entry = entries.get(0);
        assertThat(entry.state()).isEqualTo(JournalState.SUCCEEDED);
        assertThat(entry.replayable()).isTrue();
        assertThat(entry.result().path("algorithm").asText()).isEqualTo("HS256");
        assertThat(entry.result().path("payload").path("sub").asText()).isEqualTo("1234567890");
        assertThat(entry.result().path("verified").asBoolean()).isFalse();

        String listing = mockMvc.perform(get("/api/v1/utils/audit/entries"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();
        assertThat(listing).contains("CRYPTO_JWT_DECODE");

        String replayBody = mockMvc.perform(post("/api/v1/utils/audit/entries/" + entry.id() + "/replay"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.replay.state").value(ReplayState.VERIFIED.name()))
                .andReturn()
                .getResponse()
                .getContentAsString();

        JsonNode replayed = objectMapper.readTree(replayBody).path("data");
        assertThat(replayed.path("replay").path("state").asText()).isEqualTo(ReplayState.VERIFIED.name());
        assertThat(replayed.path("result").path("algorithm").asText()).isEqualTo("HS256");
        assertThat(replayed.path("result").path("payload").path("sub").asText()).isEqualTo("1234567890");
        assertThat(replayed.path("result").path("verified").asBoolean()).isFalse();
        assertThat(Instant.parse(replayed.path("completedAt").asText())).isEqualTo(entry.completedAt());

        List<AuditEntry> after = journal.list(200, null).stream()
                .filter(e -> e.operation() == OperationType.CRYPTO_JWT_DECODE)
                .toList();
        assertThat(after).hasSize(before.size() + 1);
        assertThat(after).extracting(AuditEntry::id).contains(entry.id());
        AuditEntry stored = after.get(0);
        assertThat(stored.state()).isEqualTo(JournalState.SUCCEEDED);
        assertThat(stored.result()).isEqualTo(entry.result());
        assertThat(stored.completedAt()).isEqualTo(entry.completedAt());
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/jwt/decode - should never echo the raw token or signature value")
    void shouldNeverEchoTokenOrSignature() throws Exception {
        String successBody = mockMvc.perform(post("/api/v1/utils/crypto/jwt/decode")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"token\":\"" + JWT_KNOWN_TOKEN + "\"}"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();
        assertThat(successBody).doesNotContain(JWT_KNOWN_TOKEN);
        assertThat(successBody).doesNotContain(JWT_KNOWN_SIGNATURE);

        String malformedBody = mockMvc.perform(post("/api/v1/utils/crypto/jwt/decode")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"token\":\"abc.SflKxwRJSMeKKF2QT4fwpMeJf36POk6yJV_adQssw5c\"}"))
                .andExpect(status().isBadRequest())
                .andReturn()
                .getResponse()
                .getContentAsString();
        assertThat(malformedBody).doesNotContain(JWT_KNOWN_SIGNATURE);

        String listing = mockMvc.perform(get("/api/v1/utils/audit/entries"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();
        assertThat(listing).contains("\"token\":\"***\"");
        assertThat(listing).doesNotContain(JWT_KNOWN_TOKEN);
        assertThat(listing).doesNotContain(JWT_KNOWN_SIGNATURE);
    }

    // --- POST /api/v1/utils/crypto/jwt/verify (UTILTOOLS-224) ---------------------------------

    private static final String JWT_VERIFY_SECRET = "your-256-bit-secret";
    private static final String JWT_VERIFY_ALT_SECRET = "verify-secret-key";
    private static final String JWT_VERIFY_HS384_TOKEN =
            "eyJhbGciOiJIUzM4NCIsInR5cCI6IkpXVCJ9.eyJzdWIiOiI0MiIsInNjb3BlIjoidmVyaWZ5In0"
                    + ".BkttpyeQp_r1rTK7JnhIV4ngMrLzQXQjAzlefTR226MC1Kwi3NLlKzv9n_8b243t";
    private static final String JWT_VERIFY_HS512_TOKEN =
            "eyJhbGciOiJIUzUxMiIsInR5cCI6IkpXVCJ9.eyJzdWIiOiI0MiIsInNjb3BlIjoidmVyaWZ5In0"
                    + ".yrd-UFExtP2eJ9KTMv7cd5xd7Uozvs7hUh_KoYTexNY9TLt2Wt5o86nFSUn32X-pEeDVsOMEv-dJvJ1cH-OdQA";

    private static String jwtVerifyBody(String token, String secretKey) {
        return "{\"token\":\"" + token + "\",\"secretKey\":\"" + secretKey + "\"}";
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/jwt/verify - should verify HS256, HS384 and HS512 tokens")
    void shouldVerifyHs256Hs384Hs512Tokens() throws Exception {
        mockMvc.perform(post("/api/v1/utils/crypto/jwt/verify")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jwtVerifyBody(JWT_KNOWN_TOKEN, JWT_VERIFY_SECRET)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.algorithm").value("HS256"))
                .andExpect(jsonPath("$.data.type").value("JWT"))
                .andExpect(jsonPath("$.data.header.alg").value("HS256"))
                .andExpect(jsonPath("$.data.payload.sub").value("1234567890"))
                .andExpect(jsonPath("$.data.payload.name").value("John Doe"))
                .andExpect(jsonPath("$.data.valid").value(true))
                .andExpect(jsonPath("$.data.signatureBytes").value(32));

        mockMvc.perform(post("/api/v1/utils/crypto/jwt/verify")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jwtVerifyBody(JWT_VERIFY_HS384_TOKEN, JWT_VERIFY_ALT_SECRET)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.algorithm").value("HS384"))
                .andExpect(jsonPath("$.data.type").value("JWT"))
                .andExpect(jsonPath("$.data.payload.scope").value("verify"))
                .andExpect(jsonPath("$.data.valid").value(true))
                .andExpect(jsonPath("$.data.signatureBytes").value(48));

        mockMvc.perform(post("/api/v1/utils/crypto/jwt/verify")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jwtVerifyBody(JWT_VERIFY_HS512_TOKEN, JWT_VERIFY_ALT_SECRET)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.algorithm").value("HS512"))
                .andExpect(jsonPath("$.data.payload.sub").value("42"))
                .andExpect(jsonPath("$.data.valid").value(true))
                .andExpect(jsonPath("$.data.signatureBytes").value(64));
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/jwt/verify - should answer 200 valid=false for a wrong or empty signature")
    void shouldAnswer200ValidFalseForTamperedOrWrongSignature() throws Exception {
        String tamperedSignature = JWT_KNOWN_TOKEN.substring(0, JWT_KNOWN_TOKEN.length() - 2)
                + (JWT_KNOWN_SIGNATURE.charAt(JWT_KNOWN_SIGNATURE.length() - 2) == 'A' ? 'B' : 'A')
                + JWT_KNOWN_SIGNATURE.substring(JWT_KNOWN_SIGNATURE.length() - 1);
        String emptySignature = JWT_KNOWN_TOKEN.substring(0, JWT_KNOWN_TOKEN.lastIndexOf('.') + 1);
        String tamperedPayload = "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9"
                + ".eyJzdWIiOiIxMjM0NTY3ODkwIiwibmFtZSI6IkpvaG4gRG9lIiwiaWF0IjoxNTE2MjM5MDIyLCJhZG1pbiI6dHJ1ZX0"
                + "." + JWT_KNOWN_SIGNATURE;

        for (String[] body : List.of(
                new String[] {tamperedSignature, JWT_VERIFY_SECRET},
                new String[] {tamperedPayload, JWT_VERIFY_SECRET},
                new String[] {JWT_KNOWN_TOKEN, "your-256-bit-secreT"},
                new String[] {emptySignature, JWT_VERIFY_SECRET})) {
            mockMvc.perform(post("/api/v1/utils/crypto/jwt/verify")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(jwtVerifyBody(body[0], body[1])))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.success").value(true))
                    .andExpect(jsonPath("$.data.algorithm").value("HS256"))
                    .andExpect(jsonPath("$.data.valid").value(false));
        }

        mockMvc.perform(post("/api/v1/utils/crypto/jwt/verify")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jwtVerifyBody(emptySignature, JWT_VERIFY_SECRET)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.signatureBytes").value(0))
                .andExpect(jsonPath("$.data.valid").value(false));
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/jwt/verify - should answer BAD_REQUEST for malformed tokens and disallowed algorithms")
    void shouldRejectMalformedTokensAndAlgorithmsWithBadRequest() throws Exception {
        String noneHeader = Base64.getUrlEncoder().withoutPadding()
                .encodeToString("{\"alg\":\"none\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
        String rs256Header = Base64.getUrlEncoder().withoutPadding()
                .encodeToString("{\"alg\":\"RS256\"}".getBytes(StandardCharsets.UTF_8));
        String nonObjectHeader = Base64.getUrlEncoder().withoutPadding()
                .encodeToString("[1,2]".getBytes(StandardCharsets.UTF_8));
        String paddedPayload = Base64.getUrlEncoder()
                .encodeToString("{\"sub\":\"1\"}".getBytes(StandardCharsets.UTF_8));
        String payload = "eyJzdWIiOiI0MiIsInNjb3BlIjoidmVyaWZ5In0";

        for (String token : List.of(
                "only-two.segments",
                JWT_VERIFY_HS384_TOKEN + ".extra",
                noneHeader + "." + payload + ".",
                rs256Header + "." + payload + ".AAAA",
                nonObjectHeader + "." + payload + ".AAAA",
                JWT_KNOWN_TOKEN.substring(0, JWT_KNOWN_TOKEN.lastIndexOf('.') + 1) + paddedPayload)) {
            mockMvc.perform(post("/api/v1/utils/crypto/jwt/verify")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(jwtVerifyBody(token, JWT_VERIFY_SECRET)))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.success").value(false))
                    .andExpect(jsonPath("$.error").value("BAD_REQUEST"));
        }
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/jwt/verify - should answer VALIDATION_ERROR without journaling")
    void shouldRejectBlankAndOversizedFieldsWithValidationErrorWithoutJournaling() throws Exception {
        int before = (int) journal.list(200, null).stream()
                .filter(e -> e.operation() == OperationType.CRYPTO_JWT_VERIFY)
                .count();

        for (String body : List.of(
                jwtVerifyBody("   ", JWT_VERIFY_SECRET),
                "{\"token\":\"" + JWT_KNOWN_TOKEN + "\"}",
                "{\"secretKey\":\"" + JWT_VERIFY_SECRET + "\"}",
                jwtVerifyBody("a".repeat(16385), JWT_VERIFY_SECRET),
                jwtVerifyBody(JWT_KNOWN_TOKEN, "k".repeat(8193)))) {
            mockMvc.perform(post("/api/v1/utils/crypto/jwt/verify")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(body))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.success").value(false))
                    .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));
        }

        assertThat(journal.list(200, null).stream()
                .filter(e -> e.operation() == OperationType.CRYPTO_JWT_VERIFY)
                .count()).isEqualTo(before);
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/jwt/verify - should journal CRYPTO_JWT_VERIFY with redacted secrets and replay as VERIFIED")
    void shouldJournalJwtVerifyOperationWithRedactedRequestAndVerifiedReplay() throws Exception {
        Set<String> before = journal.list(200, null).stream()
                .filter(e -> e.operation() == OperationType.CRYPTO_JWT_VERIFY)
                .map(AuditEntry::id)
                .collect(Collectors.toSet());

        mockMvc.perform(post("/api/v1/utils/crypto/jwt/verify")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jwtVerifyBody(JWT_KNOWN_TOKEN, JWT_VERIFY_SECRET)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.valid").value(true));

        List<AuditEntry> entries = journal.list(200, null).stream()
                .filter(e -> e.operation() == OperationType.CRYPTO_JWT_VERIFY)
                .filter(e -> !before.contains(e.id()))
                .toList();
        assertThat(entries).hasSize(1);
        AuditEntry entry = entries.get(0);
        assertThat(entry.state()).isEqualTo(JournalState.SUCCEEDED);
        assertThat(entry.replayable()).isTrue();
        assertThat(entry.request().path("token").asText()).isEqualTo("***");
        assertThat(entry.request().path("secretKey").asText()).isEqualTo("***");
        assertThat(entry.result().path("valid").asBoolean()).isTrue();
        assertThat(entry.result().path("algorithm").asText()).isEqualTo("HS256");
        assertThat(entry.result().has("token")).isFalse();
        assertThat(entry.result().has("secretKey")).isFalse();
        assertThat(entry.result().has("signature")).isFalse();

        String replayBody = mockMvc.perform(post("/api/v1/utils/audit/entries/" + entry.id() + "/replay"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.replay.state").value(ReplayState.VERIFIED.name()))
                .andReturn()
                .getResponse()
                .getContentAsString();

        JsonNode replayed = objectMapper.readTree(replayBody).path("data");
        assertThat(replayed.path("replay").path("state").asText()).isEqualTo(ReplayState.VERIFIED.name());
        assertThat(replayed.path("result").path("valid").asBoolean()).isTrue();
        assertThat(replayed.path("result").path("algorithm").asText()).isEqualTo("HS256");

        String listing = mockMvc.perform(get("/api/v1/utils/audit/entries"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();
        assertThat(listing).contains("CRYPTO_JWT_VERIFY");
        assertThat(listing).contains("\"token\":\"***\"");
        assertThat(listing).contains("\"secretKey\":\"***\"");
        assertThat(listing).doesNotContain(JWT_VERIFY_SECRET);
        assertThat(listing).doesNotContain(JWT_KNOWN_SIGNATURE);
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/jwt/verify - should never echo the token, signature or secret")
    void shouldNeverEchoTokenSignatureOrSecret() throws Exception {
        String validBody = mockMvc.perform(post("/api/v1/utils/crypto/jwt/verify")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jwtVerifyBody(JWT_KNOWN_TOKEN, JWT_VERIFY_SECRET)))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();
        assertThat(validBody).doesNotContain(JWT_KNOWN_TOKEN);
        assertThat(validBody).doesNotContain(JWT_KNOWN_SIGNATURE);
        assertThat(validBody).doesNotContain(JWT_VERIFY_SECRET);

        String invalidBody = mockMvc.perform(post("/api/v1/utils/crypto/jwt/verify")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jwtVerifyBody(JWT_KNOWN_TOKEN, "wrong-secret-value")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.valid").value(false))
                .andReturn()
                .getResponse()
                .getContentAsString();
        assertThat(invalidBody).doesNotContain(JWT_KNOWN_TOKEN);
        assertThat(invalidBody).doesNotContain(JWT_KNOWN_SIGNATURE);
        assertThat(invalidBody).doesNotContain("wrong-secret-value");

        String listing = mockMvc.perform(get("/api/v1/utils/audit/entries"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();
        assertThat(listing).doesNotContain(JWT_KNOWN_TOKEN);
        assertThat(listing).doesNotContain(JWT_KNOWN_SIGNATURE);
        assertThat(listing).doesNotContain(JWT_VERIFY_SECRET);
    }

    // --- POST /api/v1/utils/crypto/jwt/sign (UTILTOOLS-235) -----------------------------------

    private static final String JWT_SIGN_SECRET = "sign-secret-key-value";
    private static final String JWT_SIGN_PAYLOAD =
            "{\"sub\":\"1234567890\",\"name\":\"John Doe\",\"iat\":1516239022}";

    private String jwtSignRequestJson(String payload, String secretKey, String algorithm, String type)
            throws Exception {
        ObjectNode body = objectMapper.createObjectNode();
        if (payload != null) {
            body.put("payload", payload);
        }
        if (secretKey != null) {
            body.put("secretKey", secretKey);
        }
        if (algorithm != null) {
            body.put("algorithm", algorithm);
        }
        if (type != null) {
            body.put("type", type);
        }
        return objectMapper.writeValueAsString(body);
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/jwt/sign - returns a compact token that verifies and decodes")
    void shouldSignJwtAndReturnCompactTokenWithNoSecret() throws Exception {
        String body = mockMvc.perform(post("/api/v1/utils/crypto/jwt/sign")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jwtSignRequestJson(JWT_SIGN_PAYLOAD, JWT_VERIFY_SECRET, null, null)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.message").value("JWT signed successfully"))
                .andExpect(jsonPath("$.data.algorithm").value("HS256"))
                .andExpect(jsonPath("$.data.type").value("JWT"))
                .andExpect(jsonPath("$.data.header.alg").value("HS256"))
                .andExpect(jsonPath("$.data.header.typ").value("JWT"))
                .andExpect(jsonPath("$.data.payload.sub").value("1234567890"))
                .andExpect(jsonPath("$.data.payload.name").value("John Doe"))
                .andExpect(jsonPath("$.data.payload.iat").value(1516239022))
                .andExpect(jsonPath("$.data.signatureBytes").value(32))
                .andReturn()
                .getResponse()
                .getContentAsString();

        String token = objectMapper.readTree(body).path("data").path("token").asText();
        // The known HS256 vector, so the minted token is compact, unpadded base64url in three segments.
        assertThat(token).isEqualTo(JWT_KNOWN_TOKEN);
        assertThat(token.split("\\.", -1)).hasSize(3);
        assertThat(token).doesNotContain("=");
        // The response never echoes the secret: the field is absent and the value unknown to it.
        assertThat(body).doesNotContain("secretKey");
        assertThat(body).doesNotContain(JWT_VERIFY_SECRET);

        // The token round-trips through the two existing HTTP routes.
        mockMvc.perform(post("/api/v1/utils/crypto/jwt/verify")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jwtVerifyBody(token, JWT_VERIFY_SECRET)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.valid").value(true))
                .andExpect(jsonPath("$.data.algorithm").value("HS256"))
                .andExpect(jsonPath("$.data.type").value("JWT"))
                .andExpect(jsonPath("$.data.signatureBytes").value(32));
        mockMvc.perform(post("/api/v1/utils/crypto/jwt/decode")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"token\":\"" + token + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.algorithm").value("HS256"))
                .andExpect(jsonPath("$.data.type").value("JWT"))
                .andExpect(jsonPath("$.data.payload.name").value("John Doe"))
                .andExpect(jsonPath("$.data.signaturePresent").value(true));
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/jwt/sign - malformed payloads and algorithms are 400 BAD_REQUEST")
    void shouldRejectMalformedJwtSignPayloadsWithBadRequest() throws Exception {
        // Malformed JSON, non-object JSON, unsupported algorithm and non-printable type are all
        // request-shape errors (BAD_REQUEST), never Bean Validation failures.
        List<String> bodies = List.of(
                jwtSignRequestJson("{", "s", null, null),
                jwtSignRequestJson("[1,2]", "s", null, null),
                jwtSignRequestJson("\"text\"", "s", null, null),
                jwtSignRequestJson("{\"a\":1}", "s", "RS256", null),
                jwtSignRequestJson("{\"a\":1}", "s", "none", null),
                jwtSignRequestJson("{\"a\":1}", "s", null, "J\nT"));
        for (String body : bodies) {
            mockMvc.perform(post("/api/v1/utils/crypto/jwt/sign")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(body))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.success").value(false))
                    .andExpect(jsonPath("$.error").value("BAD_REQUEST"));
        }

        // The distinction is observable: the same route answers VALIDATION_ERROR when a field is blank.
        mockMvc.perform(post("/api/v1/utils/crypto/jwt/sign")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jwtSignRequestJson("{\"a\":1}", "   ", null, null)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/jwt/sign - blank or oversized fields are VALIDATION_ERROR with no journal entry")
    void shouldRejectBlankAndOversizedJwtSignFieldsWithoutJournalEntry() throws Exception {
        long before = journal.list(200, null).stream()
                .filter(e -> e.operation() == OperationType.CRYPTO_JWT_SIGN)
                .count();

        List<String> bodies = List.of(
                jwtSignRequestJson(null, JWT_SIGN_SECRET, null, null),
                jwtSignRequestJson(JWT_SIGN_PAYLOAD, null, null, null),
                jwtSignRequestJson("   ", JWT_SIGN_SECRET, null, null),
                jwtSignRequestJson(JWT_SIGN_PAYLOAD, "   ", null, null),
                jwtSignRequestJson("{\"a\":\"" + "a".repeat(9996) + "\"}", JWT_SIGN_SECRET, null, null),
                jwtSignRequestJson(JWT_SIGN_PAYLOAD, "k".repeat(8193), null, null),
                jwtSignRequestJson(JWT_SIGN_PAYLOAD, JWT_SIGN_SECRET, null, "t".repeat(257)),
                jwtSignRequestJson(JWT_SIGN_PAYLOAD, JWT_SIGN_SECRET, "H".repeat(17), null));
        for (String body : bodies) {
            mockMvc.perform(post("/api/v1/utils/crypto/jwt/sign")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(body))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.success").value(false))
                    .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));
        }

        // Bean Validation rejects before the operation runs, so nothing is journalled.
        assertThat(journal.list(200, null).stream()
                .filter(e -> e.operation() == OperationType.CRYPTO_JWT_SIGN)
                .count()).isEqualTo(before);
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/jwt/sign - journals CRYPTO_JWT_SIGN with a redacted secret and replays as VERIFIED")
    void shouldJournalJwtSignOperationWithRedactedSecretAndVerifiedReplay() throws Exception {
        Set<String> before = journal.list(200, null).stream()
                .filter(e -> e.operation() == OperationType.CRYPTO_JWT_SIGN)
                .map(AuditEntry::id)
                .collect(Collectors.toSet());

        String signBody = mockMvc.perform(post("/api/v1/utils/crypto/jwt/sign")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jwtSignRequestJson(JWT_SIGN_PAYLOAD, JWT_VERIFY_SECRET, null, null)))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();
        String token = objectMapper.readTree(signBody).path("data").path("token").asText();
        assertThat(token).isEqualTo(JWT_KNOWN_TOKEN);

        List<AuditEntry> entries = journal.list(200, null).stream()
                .filter(e -> e.operation() == OperationType.CRYPTO_JWT_SIGN)
                .filter(e -> !before.contains(e.id()))
                .toList();
        assertThat(entries).hasSize(1);
        AuditEntry entry = entries.get(0);
        assertThat(entry.state()).isEqualTo(JournalState.SUCCEEDED);
        assertThat(entry.replayable()).isTrue();
        // secretKey is masked while the payload stays available for the replay to re-sign.
        assertThat(entry.request().path("secretKey").asText()).isEqualTo("***");
        assertThat(entry.request().path("payload").asText()).isEqualTo(JWT_SIGN_PAYLOAD);
        assertThat(entry.request().has("secretKey")).isTrue();
        assertThat(entry.request().toString()).doesNotContain(JWT_VERIFY_SECRET);
        assertThat(entry.result().path("token").asText()).isEqualTo(token);
        assertThat(entry.result().has("secretKey")).isFalse();
        long signEntriesAfterSign = journal.list(200, null).stream()
                .filter(e -> e.operation() == OperationType.CRYPTO_JWT_SIGN)
                .count();

        String replayBody = mockMvc.perform(post("/api/v1/utils/audit/entries/" + entry.id() + "/replay"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.replay.state").value(ReplayState.VERIFIED.name()))
                .andReturn()
                .getResponse()
                .getContentAsString();
        JsonNode replayed = objectMapper.readTree(replayBody).path("data");
        assertThat(replayed.path("replay").path("state").asText()).isEqualTo(ReplayState.VERIFIED.name());
        assertThat(replayed.path("result").path("token").asText()).isEqualTo(token);
        // Replay re-signs the retained request, so no second entry is appended.
        assertThat(journal.list(200, null).stream()
                .filter(e -> e.operation() == OperationType.CRYPTO_JWT_SIGN)
                .count()).isEqualTo(signEntriesAfterSign);

        String listing = mockMvc.perform(get("/api/v1/utils/audit/entries"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();
        assertThat(listing).contains("CRYPTO_JWT_SIGN");
        assertThat(listing).contains("\"secretKey\":\"***\"");
        assertThat(listing).doesNotContain(JWT_VERIFY_SECRET);
    }

    // --- POST /api/v1/utils/crypto/checksum (UTILTOOLS-157) -----------------------------------

    @Test
    @DisplayName("POST /api/v1/utils/crypto/checksum - returns hex plus decimal for all three algorithms")
    void shouldReturnChecksumForEachAlgorithm() throws Exception {
        record Vector(String sent, String algorithm, String checksum, long value) {}
        List<Vector> vectors = List.of(
                new Vector("CRC32", "CRC32", "CBF43926", 3421780262L),
                new Vector("crc32", "CRC32", "CBF43926", 3421780262L),
                new Vector("Crc32c", "CRC32C", "E3069283", 3808858755L),
                new Vector("adler32", "ADLER32", "091E01DE", 152961502L));

        for (Vector vector : vectors) {
            String body = mockMvc.perform(post("/api/v1/utils/crypto/checksum")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(
                                    Map.of("algorithm", vector.sent(), "content", "123456789"))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.success").value(true))
                    .andExpect(jsonPath("$.data.algorithm").value(vector.algorithm()))
                    .andExpect(jsonPath("$.data.checksum").value(vector.checksum()))
                    .andReturn()
                    .getResponse()
                    .getContentAsString();
            JsonNode data = objectMapper.readTree(body).path("data");
            assertThat(data.path("checksum").asText()).hasSize(8);
            assertThat(data.path("value").asLong()).isEqualTo(vector.value());
            assertThat(Long.parseLong(data.path("checksum").asText(), 16)).isEqualTo(data.path("value").asLong());
        }
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/checksum - rejects blank, oversized and malformed requests")
    void shouldRejectInvalidChecksumRequests() throws Exception {
        // Blank content, malformed algorithm and a missing algorithm all fail Bean Validation, so no
        // CRYPTO_CHECKSUM entry is journalled for the rejected calls.
        long before = journal.list(200, null).stream()
                .filter(e -> e.operation() == OperationType.CRYPTO_CHECKSUM)
                .count();

        for (String payload : List.of(
                "{\"algorithm\": \"CRC32\", \"content\": \"   \"}",
                "{\"algorithm\": \"CRC32\", \"content\": \"\"}",
                "{\"algorithm\": \"SHA256\", \"content\": \"123456789\"}",
                "{\"algorithm\": \" crc32 \", \"content\": \"123456789\"}",
                "{\"content\": \"123456789\"}")) {
            mockMvc.perform(post("/api/v1/utils/crypto/checksum")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(payload))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.success").value(false))
                    .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));
        }

        // Over-cap (8193) content is rejected before AuditedOperations runs.
        mockMvc.perform(post("/api/v1/utils/crypto/checksum")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                Map.of("algorithm", "CRC32", "content", "a".repeat(8193)))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));

        assertThat(journal.list(200, null).stream()
                .filter(e -> e.operation() == OperationType.CRYPTO_CHECKSUM)
                .count()).isEqualTo(before);

        // At-cap (8192) content is accepted and checksums over the full payload.
        mockMvc.perform(post("/api/v1/utils/crypto/checksum")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                Map.of("algorithm", "CRC32C", "content", "a".repeat(8192)))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.algorithm").value("CRC32C"))
                .andExpect(jsonPath("$.data.checksum").isNotEmpty());
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/checksum - journals a CRYPTO_CHECKSUM entry that replays VERIFIED")
    void shouldJournalAndReplayChecksum() throws Exception {
        Set<String> before = journal.list(200, null).stream()
                .filter(e -> e.operation() == OperationType.CRYPTO_CHECKSUM)
                .map(AuditEntry::id)
                .collect(Collectors.toSet());

        mockMvc.perform(post("/api/v1/utils/crypto/checksum")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"algorithm": "Adler32", "content": "123456789"}
                                """))
                .andExpect(status().isOk());

        List<AuditEntry> entries = journal.list(200, null).stream()
                .filter(e -> e.operation() == OperationType.CRYPTO_CHECKSUM)
                .filter(e -> !before.contains(e.id()))
                .toList();
        assertThat(entries).hasSize(1);
        AuditEntry entry = entries.get(0);
        assertThat(entry.state()).isEqualTo(JournalState.SUCCEEDED);
        assertThat(entry.replayable()).isTrue();
        assertThat(entry.result().path("algorithm").asText()).isEqualTo("ADLER32");
        assertThat(entry.result().path("checksum").asText()).isEqualTo("091E01DE");
        assertThat(entry.result().path("value").asLong()).isEqualTo(152961502L);

        String replayBody = mockMvc.perform(post("/api/v1/utils/audit/entries/" + entry.id() + "/replay"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.replay.state").value(ReplayState.VERIFIED.name()))
                .andReturn()
                .getResponse()
                .getContentAsString();

        JsonNode replayed = objectMapper.readTree(replayBody).path("data");
        assertThat(replayed.path("replay").path("state").asText()).isEqualTo(ReplayState.VERIFIED.name());
        assertThat(replayed.path("result").path("algorithm").asText()).isEqualTo("ADLER32");
        assertThat(replayed.path("result").path("checksum").asText()).isEqualTo("091E01DE");
        assertThat(replayed.path("result").path("value").asLong()).isEqualTo(152961502L);
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/idn - ENCODE returns the Punycode form plus both representations")
    void shouldEncodeIdnDomainToPunycode() throws Exception {
        mockMvc.perform(post("/api/v1/utils/crypto/idn")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action": "ENCODE", "domain": "münchen.de"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.action").value("ENCODE"))
                .andExpect(jsonPath("$.data.input").value("münchen.de"))
                .andExpect(jsonPath("$.data.result").value("xn--mnchen-3ya.de"))
                .andExpect(jsonPath("$.data.ascii").value("xn--mnchen-3ya.de"))
                .andExpect(jsonPath("$.data.unicode").value("münchen.de"))
                .andExpect(jsonPath("$.data.changed").value(true));
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/idn - DECODE returns the Unicode form while ascii stays Punycode")
    void shouldDecodePunycodeDomainToUnicode() throws Exception {
        mockMvc.perform(post("/api/v1/utils/crypto/idn")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action": "decode", "domain": "xn--mnchen-3ya.de"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.action").value("DECODE"))
                .andExpect(jsonPath("$.data.input").value("xn--mnchen-3ya.de"))
                .andExpect(jsonPath("$.data.result").value("münchen.de"))
                .andExpect(jsonPath("$.data.ascii").value("xn--mnchen-3ya.de"))
                .andExpect(jsonPath("$.data.unicode").value("münchen.de"))
                .andExpect(jsonPath("$.data.changed").value(true));

        // An already-ASCII name is unchanged by ENCODE, so both representations equal the input.
        mockMvc.perform(post("/api/v1/utils/crypto/idn")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action": "ENCODE", "domain": "example.com"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.result").value("example.com"))
                .andExpect(jsonPath("$.data.ascii").value("example.com"))
                .andExpect(jsonPath("$.data.unicode").value("example.com"))
                .andExpect(jsonPath("$.data.changed").value(false));
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/idn - invalid names are BAD_REQUEST and unknown actions VALIDATION_ERROR")
    void shouldRejectInvalidIdnDomainAndUnknownAction() throws Exception {
        // Empty label.
        mockMvc.perform(post("/api/v1/utils/crypto/idn")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action": "ENCODE", "domain": "a..b"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"));

        // A label over 63 octets.
        mockMvc.perform(post("/api/v1/utils/crypto/idn")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("action", "ENCODE", "domain", "a".repeat(64) + ".example"))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"));

        // Non-LDH ASCII is not a convertible name.
        mockMvc.perform(post("/api/v1/utils/crypto/idn")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action": "ENCODE", "domain": "a_b.example"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"));

        // Labels reaching 1001..1024 UTF-16 code units pass @Size(max = 1024) but cannot be converted;
        // they must still answer 400 BAD_REQUEST rather than 500 INTERNAL_SERVER_ERROR.
        mockMvc.perform(post("/api/v1/utils/crypto/idn")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                Map.of("action", "ENCODE", "domain", "ü".repeat(1001)))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"));

        mockMvc.perform(post("/api/v1/utils/crypto/idn")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                Map.of("action", "ENCODE", "domain", "ü".repeat(1024)))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"));

        // Unknown action and blank domain are request-shape faults.
        mockMvc.perform(post("/api/v1/utils/crypto/idn")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action": "PUNYCODE", "domain": "münchen.de"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));

        mockMvc.perform(post("/api/v1/utils/crypto/idn")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action": "ENCODE", "domain": "   "}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/idn - journal and replay are SUCCEEDED and VERIFIED")
    void shouldJournalAndReplayIdnOperation() throws Exception {
        int before = (int) journal.list(200, null).stream()
                .filter(e -> e.operation() == OperationType.CRYPTO_IDN)
                .count();

        mockMvc.perform(post("/api/v1/utils/crypto/idn")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action": "ENCODE", "domain": "bücher.example"}
                                """))
                .andExpect(status().isOk());

        assertThat(OperationType.CRYPTO_IDN.isDeterministic()).isTrue();

        AuditEntry entry = journal.list(200, null).stream()
                .filter(e -> e.operation() == OperationType.CRYPTO_IDN)
                .findFirst()
                .orElseThrow();
        assertThat(entry.state()).isEqualTo(JournalState.SUCCEEDED);
        assertThat(entry.replayable()).isTrue();
        assertThat(entry.result().path("result").asText()).isEqualTo("xn--bcher-kva.example");
        assertThat(entry.result().path("ascii").asText()).isEqualTo("xn--bcher-kva.example");
        assertThat(entry.result().path("unicode").asText()).isEqualTo("bücher.example");

        String replayBody = mockMvc.perform(post("/api/v1/utils/audit/entries/" + entry.id() + "/replay"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.replay.state").value(ReplayState.VERIFIED.name()))
                .andReturn()
                .getResponse()
                .getContentAsString();

        JsonNode replayed = objectMapper.readTree(replayBody).path("data");
        assertThat(replayed.path("state").asText()).isEqualTo(JournalState.SUCCEEDED.name());
        IdnResponse original = objectMapper.treeToValue(entry.result(), IdnResponse.class);
        IdnResponse replayedResult = objectMapper.treeToValue(replayed.path("result"), IdnResponse.class);
        assertThat(replayedResult).isEqualTo(original);
        assertThat(replayedResult.changed()).isTrue();

        List<AuditEntry> after = journal.list(200, null).stream()
                .filter(e -> e.operation() == OperationType.CRYPTO_IDN)
                .toList();
        assertThat(after).hasSize(before + 1);
        AuditEntry stored = after.stream().filter(e -> e.id().equals(entry.id())).findFirst().orElseThrow();
        assertThat(stored.state()).isEqualTo(JournalState.SUCCEEDED);
        assertThat(stored.result()).isEqualTo(entry.result());
    }

    // RFC 4231 test case 2: key "Jefe", data "what do ya want for nothing?".
    private static final String HMAC_SECRET = "Jefe";
    private static final String HMAC_CONTENT = "what do ya want for nothing?";
    private static final String HMAC_SHA256_SIGNATURE =
            "5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843";

    private static String hmacVerifyBody(String algorithm, String content, String secretKey, String signature) {
        return "{\"algorithm\":\"" + algorithm + "\",\"content\":\"" + content
                + "\",\"secretKey\":\"" + secretKey + "\",\"signature\":\"" + signature + "\"}";
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/hmac/verify - should return data.valid true and false for matching and non-matching signatures")
    void shouldVerifyHmacSignature() throws Exception {
        mockMvc.perform(post("/api/v1/utils/crypto/hmac/verify")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(hmacVerifyBody("SHA-256", HMAC_CONTENT, HMAC_SECRET, HMAC_SHA256_SIGNATURE)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.algorithm").value("HmacSHA256"))
                .andExpect(jsonPath("$.data.valid").value(true));

        // Lower-case algorithm plus upper-case hex must verify identically.
        mockMvc.perform(post("/api/v1/utils/crypto/hmac/verify")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(hmacVerifyBody("sha-256", HMAC_CONTENT, HMAC_SECRET,
                                HMAC_SHA256_SIGNATURE.toUpperCase())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.valid").value(true));

        // Well-formed signature over different content: a false verdict, not an error.
        mockMvc.perform(post("/api/v1/utils/crypto/hmac/verify")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(hmacVerifyBody("SHA-256", "what do ya want for nothing!", HMAC_SECRET,
                                HMAC_SHA256_SIGNATURE)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.valid").value(false));

        mockMvc.perform(post("/api/v1/utils/crypto/hmac/verify")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(hmacVerifyBody("SHA-256", HMAC_CONTENT, "not-the-key", HMAC_SHA256_SIGNATURE)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.valid").value(false));
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/hmac/verify - should verify a SHA3-512 HMAC and report HmacSHA3-512")
    void shouldVerifyHmacSha3ThroughController() throws Exception {
        String sha3Signature = "2a9900dc9f1cba750b986ec942278bc478c0642afc686546c0ffccb96ed2f5fa"
                + "a6bf2ade8f668055dbc041ad243284882d4163d417e7e591f635e6e776b4938d";

        mockMvc.perform(post("/api/v1/utils/crypto/hmac/verify")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(hmacVerifyBody("SHA3-512", "abc", "secret-key", sha3Signature)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.algorithm").value("HmacSHA3-512"))
                .andExpect(jsonPath("$.data.valid").value(true));

        // One-character-changed, still well-formed hex: valid=false inside a 200, never an error.
        mockMvc.perform(post("/api/v1/utils/crypto/hmac/verify")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(hmacVerifyBody("sha3-512", "abc", "secret-key",
                                "3" + sha3Signature.substring(1))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.algorithm").value("HmacSHA3-512"))
                .andExpect(jsonPath("$.data.valid").value(false));
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/hmac/verify - should verify truncated SHA-512 HMACs and report the JCE names")
    void shouldVerifyHmacSha512TruncatedThroughController() throws Exception {
        String sha512_224Signature = "f5f48b642f50a49ac54b963fc6ed8e5c9163a2e5e1124a95675c6ee3";
        String sha512_256Signature = "f5ed9d4a4ddbfa7e4068e252a4fb4cca842b3a269a495118c841a1b430451dac";

        mockMvc.perform(post("/api/v1/utils/crypto/hmac/verify")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(hmacVerifyBody("SHA512/224", "abc", "secret-key", sha512_224Signature)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.algorithm").value("HmacSHA512/224"))
                .andExpect(jsonPath("$.data.valid").value(true));

        mockMvc.perform(post("/api/v1/utils/crypto/hmac/verify")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(hmacVerifyBody("sha-512/256", "abc", "secret-key", sha512_256Signature)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.algorithm").value("HmacSHA512/256"))
                .andExpect(jsonPath("$.data.valid").value(true));

        // One-character-changed, still well-formed hex: valid=false inside a 200, never an error.
        mockMvc.perform(post("/api/v1/utils/crypto/hmac/verify")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(hmacVerifyBody("SHA-512/256", "abc", "secret-key",
                                "0" + sha512_256Signature.substring(1))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.algorithm").value("HmacSHA512/256"))
                .andExpect(jsonPath("$.data.valid").value(false));
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/hmac/verify - should answer 400 VALIDATION_ERROR for blank or oversized fields")
    void shouldRejectInvalidHmacVerifyRequest() throws Exception {
        // Blank signature.
        mockMvc.perform(post("/api/v1/utils/crypto/hmac/verify")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(hmacVerifyBody("SHA-256", HMAC_CONTENT, HMAC_SECRET, "   ")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));

        // Blank secret key.
        mockMvc.perform(post("/api/v1/utils/crypto/hmac/verify")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(hmacVerifyBody("SHA-256", HMAC_CONTENT, " ", HMAC_SHA256_SIGNATURE)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));

        // Missing fields entirely.
        mockMvc.perform(post("/api/v1/utils/crypto/hmac/verify")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));

        // Oversized content (8193) and oversized signature (129) are rejected before the call is journalled.
        mockMvc.perform(post("/api/v1/utils/crypto/hmac/verify")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(hmacVerifyBody("SHA-256", "a".repeat(8193), HMAC_SECRET, HMAC_SHA256_SIGNATURE)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));

        mockMvc.perform(post("/api/v1/utils/crypto/hmac/verify")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(hmacVerifyBody("SHA-256", HMAC_CONTENT, HMAC_SECRET, "a".repeat(129))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/hmac/verify - should answer 400 BAD_REQUEST for malformed hex signatures")
    void shouldRejectMalformedHmacSignature() throws Exception {
        mockMvc.perform(post("/api/v1/utils/crypto/hmac/verify")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(hmacVerifyBody("SHA-256", HMAC_CONTENT, HMAC_SECRET, "not-hex-at-all")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"));

        mockMvc.perform(post("/api/v1/utils/crypto/hmac/verify")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(hmacVerifyBody("SHA-256", HMAC_CONTENT, HMAC_SECRET, HMAC_SHA256_SIGNATURE + "a")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"));
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/hmac/verify - should journal a replayable CRYPTO_HMAC_VERIFY entry without secrets")
    void shouldJournalHmacVerifyOperation() throws Exception {
        Set<String> before = journal.list(200, null).stream()
                .filter(e -> e.operation() == OperationType.CRYPTO_HMAC_VERIFY)
                .map(AuditEntry::id)
                .collect(Collectors.toSet());

        String successBody = mockMvc.perform(post("/api/v1/utils/crypto/hmac/verify")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(hmacVerifyBody("SHA-256", HMAC_CONTENT, HMAC_SECRET, HMAC_SHA256_SIGNATURE)))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();
        // The response carries only the normalised algorithm and the verdict.
        assertThat(successBody).doesNotContain(HMAC_SECRET);
        assertThat(successBody).doesNotContain(HMAC_SHA256_SIGNATURE);

        List<AuditEntry> entries = journal.list(200, null).stream()
                .filter(e -> e.operation() == OperationType.CRYPTO_HMAC_VERIFY)
                .filter(e -> !before.contains(e.id()))
                .toList();
        assertThat(entries).hasSize(1);
        AuditEntry entry = entries.get(0);
        assertThat(entry.state()).isEqualTo(JournalState.SUCCEEDED);
        assertThat(entry.replayable()).isTrue();
        assertThat(entry.result().path("algorithm").asText()).isEqualTo("HmacSHA256");
        assertThat(entry.result().path("valid").asBoolean()).isTrue();
        assertThat(entry.result().has("secretKey")).isFalse();
        assertThat(entry.result().has("signature")).isFalse();

        String listing = mockMvc.perform(get("/api/v1/utils/audit/entries"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();
        assertThat(listing).contains("CRYPTO_HMAC_VERIFY");
        assertThat(listing).contains("\"secretKey\":\"***\"");
        assertThat(listing).doesNotContain(HMAC_SECRET);

        String replayBody = mockMvc.perform(post("/api/v1/utils/audit/entries/" + entry.id() + "/replay"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.replay.state").value(ReplayState.VERIFIED.name()))
                .andReturn()
                .getResponse()
                .getContentAsString();

        JsonNode replayed = objectMapper.readTree(replayBody).path("data");
        assertThat(replayed.path("replay").path("state").asText()).isEqualTo(ReplayState.VERIFIED.name());
        assertThat(replayed.path("result").path("algorithm").asText()).isEqualTo("HmacSHA256");
        assertThat(replayed.path("result").path("valid").asBoolean()).isTrue();
        assertThat(replayed.path("result").has("secretKey")).isFalse();
        assertThat(replayed.path("result").has("signature")).isFalse();
        assertThat(Instant.parse(replayed.path("completedAt").asText())).isEqualTo(entry.completedAt());

        List<AuditEntry> after = journal.list(200, null).stream()
                .filter(e -> e.operation() == OperationType.CRYPTO_HMAC_VERIFY)
                .toList();
        assertThat(after).hasSize(before.size() + 1);
        assertThat(after).extracting(AuditEntry::id).contains(entry.id());
    }

    // ---------------------------------------------------------------- RFC 6238 TOTP

    /** RFC 6238 Appendix B: the SHA-1 vectors use the ASCII key "12345678901234567890". */
    private static final String TOTP_SECRET = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ";

    @Test
    @DisplayName("POST /api/v1/utils/crypto/totp - GENERATE returns the RFC 6238 code for the resolved step")
    void shouldGenerateTotpCode() throws Exception {
        String body = objectMapper.writeValueAsString(Map.of(
                "action", "GENERATE",
                "secret", TOTP_SECRET,
                "algorithm", "SHA1",
                "digits", 8,
                "periodSeconds", 30,
                "timestampEpochSeconds", 59));

        String response = mockMvc.perform(post("/api/v1/utils/crypto/totp")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.action").value("GENERATE"))
                .andExpect(jsonPath("$.data.algorithm").value("HmacSHA1"))
                .andExpect(jsonPath("$.data.digits").value(8))
                .andExpect(jsonPath("$.data.periodSeconds").value(30))
                .andExpect(jsonPath("$.data.timestampEpochSeconds").value(59))
                .andExpect(jsonPath("$.data.code").value("94287082"))
                .andExpect(jsonPath("$.data.counter").value(1))
                .andExpect(jsonPath("$.data.valid").value(true))
                .andReturn()
                .getResponse()
                .getContentAsString();

        // The shared key is never echoed, in the code, the message or the raw body.
        assertThat(response).doesNotContain(TOTP_SECRET);

        // Defaults: SHA1, 6 digits, 30-second step, clock-resolved timestamp.
        String defaults = mockMvc.perform(post("/api/v1/utils/crypto/totp")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action": "generate", "secret": "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ", "timestampEpochSeconds": 1234567890}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.code").value("005924"))
                .andExpect(jsonPath("$.data.digits").value(6))
                .andExpect(jsonPath("$.data.periodSeconds").value(30))
                .andExpect(jsonPath("$.data.counter").value(41152263))
                .andReturn()
                .getResponse()
                .getContentAsString();
        assertThat(defaults).doesNotContain(TOTP_SECRET);
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/totp - VERIFY reports the match and a well-formed mismatch")
    void shouldVerifyTotpCodeAndReportMismatch() throws Exception {
        String verified = mockMvc.perform(post("/api/v1/utils/crypto/totp")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action": "VERIFY", "secret": "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ",
                                 "digits": 8, "timestampEpochSeconds": 59, "code": "94287082"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.action").value("VERIFY"))
                .andExpect(jsonPath("$.data.valid").value(true))
                .andExpect(jsonPath("$.data.matchedOffsetStep").value(0))
                .andExpect(jsonPath("$.data.matchedCounter").value(1))
                .andExpect(jsonPath("$.data.counter").value(1))
                .andReturn()
                .getResponse()
                .getContentAsString();

        JsonNode verifiedData = objectMapper.readTree(verified).path("data");
        // GENERATE-only fields stay empty on a VERIFY, and the key never comes back.
        assertThat(verifiedData.path("code").isNull()).isTrue();

        String mismatch = mockMvc.perform(post("/api/v1/utils/crypto/totp")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action": "VERIFY", "secret": "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ",
                                 "digits": 8, "timestampEpochSeconds": 59, "code": "00000000"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.valid").value(false))
                .andReturn()
                .getResponse()
                .getContentAsString();

        JsonNode mismatchData = objectMapper.readTree(mismatch).path("data");
        assertThat(mismatchData.path("matchedOffsetStep").isNull()).isTrue();
        assertThat(mismatchData.path("matchedCounter").isNull()).isTrue();
        assertThat(mismatchData.path("code").isNull()).isTrue();
        assertThat(mismatchData.path("counter").asLong()).isEqualTo(1L);

        // A neighbouring step verifies at offset +1 inside the default window.
        mockMvc.perform(post("/api/v1/utils/crypto/totp")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action": "VERIFY", "secret": "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ",
                                 "digits": 8, "timestampEpochSeconds": 89, "code": "94287082"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.valid").value(true))
                .andExpect(jsonPath("$.data.matchedOffsetStep").value(-1))
                .andExpect(jsonPath("$.data.matchedCounter").value(1))
                .andExpect(jsonPath("$.data.counter").value(2));
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/totp - rejects malformed and out-of-range input")
    void shouldRejectMalformedTotpRequests() throws Exception {
        // Bean-validation failures: 400 VALIDATION_ERROR.
        List<String> validationFailures = List.of(
                """
                {"action": "GENERATE", "secret": "   "}""",
                """
                {"action": "GENERATE", "secret": "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ", "algorithm": "MD5"}""",
                """
                {"action": "GENERATE", "secret": "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ", "digits": 5}""",
                """
                {"action": "GENERATE", "secret": "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ", "digits": 9}""",
                """
                {"action": "GENERATE", "secret": "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ", "periodSeconds": 0}""",
                """
                {"action": "GENERATE", "secret": "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ", "periodSeconds": 301}""",
                """
                {"action": "GENERATE", "secret": "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ", "windowSteps": 11}""",
                """
                {"action": "GENERATE", "secret": "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ", "timestampEpochSeconds": -1}""",
                """
                {"action": "SIGN", "secret": "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ"}""");
        for (String payload : validationFailures) {
            String body = mockMvc.perform(post("/api/v1/utils/crypto/totp")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(payload))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                    .andReturn()
                    .getResponse()
                    .getContentAsString();
            assertThat(body).doesNotContain("GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ");
        }

        // Method-level faults: 400 BAD_REQUEST.
        List<String> badRequests = List.of(
                """
                {"action": "GENERATE", "secret": "not-base32!!"}""",
                """
                {"action": "VERIFY", "secret": "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ", "digits": 8}""",
                """
                {"action": "VERIFY", "secret": "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ", "digits": 8, "code": "1234"}""",
                """
                {"action": "VERIFY", "secret": "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ", "code": "1234567a"}""");
        for (String payload : badRequests) {
            String body = mockMvc.perform(post("/api/v1/utils/crypto/totp")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(payload))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error").value("BAD_REQUEST"))
                    .andReturn()
                    .getResponse()
                    .getContentAsString();
            assertThat(body).doesNotContain("not-base32!!");
            assertThat(body).doesNotContain("GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ");
        }
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/totp - journals CRYPTO_TOTP with a redacted, non-replayable secret")
    void shouldJournalTotpAsNonReplayable() throws Exception {
        assertThat(OperationType.CRYPTO_TOTP.isDeterministic()).isFalse();
        Set<String> before = journal.list(200, null).stream().map(AuditEntry::id).collect(Collectors.toSet());

        mockMvc.perform(post("/api/v1/utils/crypto/totp")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action": "GENERATE", "secret": "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ",
                                 "digits": 8, "timestampEpochSeconds": 59}
                                """))
                .andExpect(status().isOk());

        List<AuditEntry> entries = journal.list(200, null).stream()
                .filter(e -> e.operation() == OperationType.CRYPTO_TOTP)
                .filter(e -> !before.contains(e.id()))
                .toList();
        assertThat(entries).hasSize(1);
        AuditEntry entry = entries.get(0);
        assertThat(entry.state()).isEqualTo(JournalState.SUCCEEDED);
        assertThat(entry.request().path("secret").asText()).isEqualTo("***");
        // Replay is refused on determinism, not on the size-driven replayable flag.
        assertThat(entry.operation().isDeterministic()).isFalse();
        assertThat(entry.result().path("code").asText()).isEqualTo("94287082");
        assertThat(entry.result().has("secret")).isFalse();

        String listing = mockMvc.perform(get("/api/v1/utils/audit/entries"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();
        assertThat(listing).contains("CRYPTO_TOTP");
        assertThat(listing).contains("\"secret\":\"***\"");
        assertThat(listing).doesNotContain(TOTP_SECRET);

        mockMvc.perform(post("/api/v1/utils/audit/entries/" + entry.id() + "/replay"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("REPLAY_CONFLICT"))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("non-deterministic")));
    }
    @Test
    @DisplayName("POST /api/v1/utils/crypto/uuid/v5 - should answer 200 with the RFC 9562 vector")
    void uuidV5ShouldReturnRfc9562Vector() throws Exception {
        mockMvc.perform(post("/api/v1/utils/crypto/uuid/v5")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"namespace":"6ba7b810-9dad-11d1-80b4-00c04fd430c8","name":"www.example.com"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.canonical").value("2ed6657d-e927-568b-95e1-2665a8aea6a2"))
                .andExpect(jsonPath("$.data.compact").value("2ed6657de927568b95e12665a8aea6a2"))
                .andExpect(jsonPath("$.data.version").value("V5"));
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/uuid/v5 - should derive the RFC 9562 vector, journal and replay VERIFIED")
    void uuidV5ShouldJournalAndReplayVerified() throws Exception {
        int before = (int) journal.list(200, null).stream()
                .filter(e -> e.operation() == OperationType.CRYPTO_UUID_V5)
                .count();

        mockMvc.perform(post("/api/v1/utils/crypto/uuid/v5")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"namespace":"6ba7b810-9dad-11d1-80b4-00c04fd430c8","name":"www.example.com"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.canonical").value("2ed6657d-e927-568b-95e1-2665a8aea6a2"))
                .andExpect(jsonPath("$.data.compact").value("2ed6657de927568b95e12665a8aea6a2"))
                .andExpect(jsonPath("$.data.version").value("V5"));

        List<AuditEntry> entries = journal.list(200, null).stream()
                .filter(e -> e.operation() == OperationType.CRYPTO_UUID_V5)
                .toList();
        assertThat(entries).hasSize(before + 1);

        AuditEntry entry = entries.get(0);
        assertThat(entry.state()).isEqualTo(JournalState.SUCCEEDED);
        assertThat(entry.replayable()).isTrue();
        assertThat(entry.request().path("namespace").asText())
                .isEqualTo("6ba7b810-9dad-11d1-80b4-00c04fd430c8");
        assertThat(entry.request().path("name").asText()).isEqualTo("www.example.com");

        assertThat(OperationType.CRYPTO_UUID_V5.isDeterministic()).isTrue();

        @SuppressWarnings("unchecked")
        Map<String, Object> storedRequest = objectMapper.convertValue(entry.request(), Map.class);
        UuidV5Response replayed = (UuidV5Response) auditedOperations.replayInvoke(
                OperationType.CRYPTO_UUID_V5, storedRequest);

        // replay re-derives from the journalled request, so the pair is byte-identical to the live answer
        assertThat(replayed.canonical()).isEqualTo("2ed6657d-e927-568b-95e1-2665a8aea6a2");
        assertThat(replayed.compact()).isEqualTo("2ed6657de927568b95e12665a8aea6a2");
        assertThat(replayed.version()).isEqualTo("V5");

        // the audit endpoint replay must answer VERIFIED with the identical pair
        String replayBody = mockMvc.perform(post("/api/v1/utils/audit/entries/" + entry.id() + "/replay"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.replay.state").value(ReplayState.VERIFIED.name()))
                .andReturn()
                .getResponse()
                .getContentAsString();
        JsonNode replayedResult = objectMapper.readTree(replayBody).path("data").path("result");
        assertThat(replayedResult.path("canonical").asText())
                .isEqualTo("2ed6657d-e927-568b-95e1-2665a8aea6a2");
        assertThat(replayedResult.path("compact").asText())
                .isEqualTo("2ed6657de927568b95e12665a8aea6a2");
        assertThat(replayedResult.path("version").asText()).isEqualTo("V5");
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/uuid/v5 - should answer 400 for malformed namespace and blank or oversized name")
    void uuidV5ShouldRejectInvalidInputWith400() throws Exception {
        int beforeSucceeded = (int) journal.list(200, JournalState.SUCCEEDED).stream()
                .filter(e -> e.operation() == OperationType.CRYPTO_UUID_V5)
                .count();

        // malformed namespace -> service guard, BAD_REQUEST
        mockMvc.perform(post("/api/v1/utils/crypto/uuid/v5")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"namespace":"not-a-uuid","name":"www.example.com"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"));

        // blank namespace and blank name -> Bean Validation, VALIDATION_ERROR
        mockMvc.perform(post("/api/v1/utils/crypto/uuid/v5")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"namespace":"   ","name":"www.example.com"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));

        mockMvc.perform(post("/api/v1/utils/crypto/uuid/v5")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"namespace":"6ba7b810-9dad-11d1-80b4-00c04fd430c8","name":"  "}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));

        // name over the 8192-character bound -> VALIDATION_ERROR
        String oversized = "{\"namespace\":\"6ba7b810-9dad-11d1-80b4-00c04fd430c8\",\"name\":\""
                + "a".repeat(8193) + "\"}";
        mockMvc.perform(post("/api/v1/utils/crypto/uuid/v5")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(oversized))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));

        // none of the rejected calls may leave a SUCCEEDED CRYPTO_UUID_V5 entry behind
        int afterSucceeded = (int) journal.list(200, JournalState.SUCCEEDED).stream()
                .filter(e -> e.operation() == OperationType.CRYPTO_UUID_V5)
                .count();
        assertThat(afterSucceeded).isEqualTo(beforeSucceeded);
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/uuid/v5 - should reject an overlong namespace before journalling")
    void uuidV5ShouldRejectOverlongNamespaceBeforeJournalling() throws Exception {
        String canonicalNamespace = "6ba7b810-9dad-11d1-80b4-00c04fd430c8";
        // 65 characters as received: one over the bound
        String overlong = canonicalNamespace + " ".repeat(29);
        assertThat(overlong).hasSize(65);
        // 64 characters as received: still accepted, and still trims to the same UUID
        String paddedAtBound = " ".repeat(14) + canonicalNamespace + " ".repeat(14);
        assertThat(paddedAtBound).hasSize(64);

        int beforeAllStates = (int) journal.list(200, null).stream()
                .filter(e -> e.operation() == OperationType.CRYPTO_UUID_V5)
                .count();

        String overlongBody = "{\"namespace\":\"" + overlong + "\",\"name\":\"www.example.com\"}";
        mockMvc.perform(post("/api/v1/utils/crypto/uuid/v5")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(overlongBody))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details").value(org.hamcrest.Matchers.hasItem(
                        "namespace must be at most 64 characters")));

        // Bean Validation ran before AuditedOperations: no CRYPTO_UUID_V5 entry in ANY state
        int afterAllStates = (int) journal.list(200, null).stream()
                .filter(e -> e.operation() == OperationType.CRYPTO_UUID_V5)
                .count();
        assertThat(afterAllStates).isEqualTo(beforeAllStates);

        // 64 characters as received still derives the RFC 9562 vector
        String paddedBody = "{\"namespace\":\"" + paddedAtBound + "\",\"name\":\"www.example.com\"}";
        mockMvc.perform(post("/api/v1/utils/crypto/uuid/v5")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(paddedBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.canonical").value("2ed6657d-e927-568b-95e1-2665a8aea6a2"))
                .andExpect(jsonPath("$.data.compact").value("2ed6657de927568b95e12665a8aea6a2"))
                .andExpect(jsonPath("$.data.version").value("V5"));

        // a malformed short namespace keeps the service BAD_REQUEST path
        mockMvc.perform(post("/api/v1/utils/crypto/uuid/v5")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"namespace":"not-a-uuid","name":"www.example.com"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString(
                        "namespace must be a valid UUID in canonical (8-4-4-4-12) or compact (32-hex) form")));
    }

    private static final String UUID_V3_NAMESPACE_DNS = "6ba7b810-9dad-11d1-80b4-00c04fd430c8";
    private static final String UUID_V3_DNS_CANONICAL = "5df41881-3aed-3515-88a7-2f4a814cf09e";
    private static final String UUID_V3_DNS_COMPACT = "5df418813aed351588a72f4a814cf09e";

    @Test
    @DisplayName("POST /api/v1/utils/crypto/uuid/v3 - should answer 200 with the RFC 9562 v3 vector")
    void uuidV3ShouldReturnRfc9562Vector() throws Exception {
        mockMvc.perform(post("/api/v1/utils/crypto/uuid/v3")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"namespace":"6ba7b810-9dad-11d1-80b4-00c04fd430c8","name":"www.example.com"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.canonical").value(UUID_V3_DNS_CANONICAL))
                .andExpect(jsonPath("$.data.compact").value(UUID_V3_DNS_COMPACT))
                .andExpect(jsonPath("$.data.version").value("V3"));

        assertThat(OperationType.CRYPTO_UUID_V3.isDeterministic()).isTrue();
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/uuid/v3 - should journal one entry and replay VERIFIED")
    void uuidV3ShouldJournalAndReplayVerified() throws Exception {
        int before = (int) journal.list(200, null).stream()
                .filter(e -> e.operation() == OperationType.CRYPTO_UUID_V3)
                .count();

        mockMvc.perform(post("/api/v1/utils/crypto/uuid/v3")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"namespace":"6ba7b810-9dad-11d1-80b4-00c04fd430c8","name":"www.example.com"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.canonical").value(UUID_V3_DNS_CANONICAL))
                .andExpect(jsonPath("$.data.compact").value(UUID_V3_DNS_COMPACT))
                .andExpect(jsonPath("$.data.version").value("V3"));

        List<AuditEntry> entries = journal.list(200, null).stream()
                .filter(e -> e.operation() == OperationType.CRYPTO_UUID_V3)
                .toList();
        assertThat(entries).hasSize(before + 1);

        AuditEntry entry = entries.get(0);
        assertThat(entry.state()).isEqualTo(JournalState.SUCCEEDED);
        assertThat(entry.replayable()).isTrue();
        // the journalled request carries only the caller-supplied namespace and name
        Set<String> journalledFields = new java.util.HashSet<>();
        entry.request().fieldNames().forEachRemaining(journalledFields::add);
        assertThat(journalledFields).containsExactlyInAnyOrder("namespace", "name");
        assertThat(entry.request().path("namespace").asText()).isEqualTo(UUID_V3_NAMESPACE_DNS);
        assertThat(entry.request().path("name").asText()).isEqualTo("www.example.com");

        // direct replay re-derives from the journalled request, so the pair is byte-identical
        @SuppressWarnings("unchecked")
        Map<String, Object> storedRequest = objectMapper.convertValue(entry.request(), Map.class);
        UuidV3Response replayed = (UuidV3Response) auditedOperations.replayInvoke(
                OperationType.CRYPTO_UUID_V3, storedRequest);
        assertThat(replayed.canonical()).isEqualTo(UUID_V3_DNS_CANONICAL);
        assertThat(replayed.compact()).isEqualTo(UUID_V3_DNS_COMPACT);
        assertThat(replayed.version()).isEqualTo("V3");

        // the audit replay endpoint reports VERIFIED with byte-identical canonical and compact values
        String replayBody = mockMvc.perform(post("/api/v1/utils/audit/entries/" + entry.id() + "/replay"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.replay.state").value(ReplayState.VERIFIED.name()))
                .andReturn()
                .getResponse()
                .getContentAsString();
        JsonNode replayedResult = objectMapper.readTree(replayBody).path("data").path("result");
        assertThat(replayedResult.path("canonical").asText()).isEqualTo(UUID_V3_DNS_CANONICAL);
        assertThat(replayedResult.path("compact").asText()).isEqualTo(UUID_V3_DNS_COMPACT);
        assertThat(replayedResult.path("version").asText()).isEqualTo("V3");

        // a tampered stored result does not verify: replay re-derives instead of trusting the journal
        String tamperedId = journal.begin(OperationType.CRYPTO_UUID_V3,
                Map.of("namespace", UUID_V3_NAMESPACE_DNS, "name", "www.example.com"),
                "req-uuidv3-tampered").id();
        journal.succeed(tamperedId, Map.of("canonical", "5df41881-3aed-3515-88a7-2f4a814cf000",
                "compact", "5df418813aed351588a72f4a814cf000", "version", "V3"));
        mockMvc.perform(post("/api/v1/utils/audit/entries/" + tamperedId + "/replay"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.replay.state").value(ReplayState.MISMATCH.name()));
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/uuid/v3 - should answer 400 like v5 and journal nothing")
    void uuidV3ShouldRejectInvalidInputWith400AndNoSucceededEntry() throws Exception {
        int beforeSucceeded = (int) journal.list(200, JournalState.SUCCEEDED).stream()
                .filter(e -> e.operation() == OperationType.CRYPTO_UUID_V3)
                .count();

        // malformed namespace -> service guard, BAD_REQUEST
        mockMvc.perform(post("/api/v1/utils/crypto/uuid/v3")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"namespace":"not-a-uuid","name":"www.example.com"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString(
                        "namespace must be a valid UUID in canonical (8-4-4-4-12) or compact (32-hex) form")));

        // the same namespace rejection as the shipped v5 route
        mockMvc.perform(post("/api/v1/utils/crypto/uuid/v5")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"namespace":"not-a-uuid","name":"www.example.com"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString(
                        "namespace must be a valid UUID in canonical (8-4-4-4-12) or compact (32-hex) form")));

        // blank namespace and blank name -> Bean Validation, VALIDATION_ERROR
        mockMvc.perform(post("/api/v1/utils/crypto/uuid/v3")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"namespace":"   ","name":"www.example.com"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));

        mockMvc.perform(post("/api/v1/utils/crypto/uuid/v3")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"namespace":"6ba7b810-9dad-11d1-80b4-00c04fd430c8","name":"  "}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));

        // name over the 8192-character bound -> VALIDATION_ERROR
        String oversized = "{\"namespace\":\"" + UUID_V3_NAMESPACE_DNS + "\",\"name\":\""
                + "a".repeat(8193) + "\"}";
        mockMvc.perform(post("/api/v1/utils/crypto/uuid/v3")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(oversized))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));

        // none of the rejected calls may leave a SUCCEEDED CRYPTO_UUID_V3 entry behind
        int afterSucceeded = (int) journal.list(200, JournalState.SUCCEEDED).stream()
                .filter(e -> e.operation() == OperationType.CRYPTO_UUID_V3)
                .count();
        assertThat(afterSucceeded).isEqualTo(beforeSucceeded);
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/uuid/v3 - should reject an overlong namespace before journalling")
    void uuidV3ShouldRejectOverlongNamespaceBeforeJournalling() throws Exception {
        // 65 characters as received: one over the bound
        String overlong = UUID_V3_NAMESPACE_DNS + " ".repeat(29);
        assertThat(overlong).hasSize(65);
        // 64 characters as received: still accepted, and still trims to the same UUID
        String paddedAtBound = " ".repeat(14) + UUID_V3_NAMESPACE_DNS + " ".repeat(14);
        assertThat(paddedAtBound).hasSize(64);

        int beforeAllStates = (int) journal.list(200, null).stream()
                .filter(e -> e.operation() == OperationType.CRYPTO_UUID_V3)
                .count();

        String overlongBody = "{\"namespace\":\"" + overlong + "\",\"name\":\"www.example.com\"}";
        mockMvc.perform(post("/api/v1/utils/crypto/uuid/v3")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(overlongBody))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details").value(org.hamcrest.Matchers.hasItem(
                        "namespace must be at most 64 characters")));

        // Bean Validation ran before AuditedOperations: no CRYPTO_UUID_V3 entry in ANY state
        int afterAllStates = (int) journal.list(200, null).stream()
                .filter(e -> e.operation() == OperationType.CRYPTO_UUID_V3)
                .count();
        assertThat(afterAllStates).isEqualTo(beforeAllStates);

        // 64 characters as received still derives the RFC 9562 v3 vector
        String paddedBody = "{\"namespace\":\"" + paddedAtBound + "\",\"name\":\"www.example.com\"}";
        mockMvc.perform(post("/api/v1/utils/crypto/uuid/v3")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(paddedBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.canonical").value(UUID_V3_DNS_CANONICAL))
                .andExpect(jsonPath("$.data.compact").value(UUID_V3_DNS_COMPACT))
                .andExpect(jsonPath("$.data.version").value("V3"));

        // a malformed short namespace keeps the service BAD_REQUEST path
        mockMvc.perform(post("/api/v1/utils/crypto/uuid/v3")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"namespace":"not-a-uuid","name":"www.example.com"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString(
                        "namespace must be a valid UUID in canonical (8-4-4-4-12) or compact (32-hex) form")));
    }

    // --- POST /api/v1/utils/crypto/pbkdf2 ------------------------------------------------------

    private static final String PBKDF2_SHA256_VECTOR =
            "120fb6cffcf8b32c43e7225256c4f837a86548c92ccc35480805987cb70be17b";

    private static String pbkdf2Body(String password, String salt, Object iterations, Object keyLengthBytes,
                                     String algorithm) {
        StringBuilder body = new StringBuilder("{\"password\":").append(quote(password))
                .append(",\"salt\":").append(quote(salt))
                .append(",\"iterations\":").append(iterations == null ? "null" : iterations)
                .append(",\"keyLengthBytes\":").append(keyLengthBytes == null ? "null" : keyLengthBytes);
        if (algorithm != null) {
            body.append(",\"algorithm\":").append(quote(algorithm));
        }
        return body.append('}').toString();
    }

    private static String quote(String value) {
        return value == null ? "null" : "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/pbkdf2 - should return the documented vector in the envelope and repeat it")
    void pbkdf2ShouldReturnEnvelopeAndBeDeterministic() throws Exception {
        String body = pbkdf2Body("password", "salt", 1, 32, "SHA-256");

        mockMvc.perform(post("/api/v1/utils/crypto/pbkdf2")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.algorithm").value("PBKDF2WithHmacSHA256"))
                .andExpect(jsonPath("$.data.iterations").value(1))
                .andExpect(jsonPath("$.data.keyLengthBytes").value(32))
                .andExpect(jsonPath("$.data.derivedKeyHex").value(PBKDF2_SHA256_VECTOR));

        String first = mockMvc.perform(post("/api/v1/utils/crypto/pbkdf2")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(pbkdf2Body("password", "salt", 2, 16, null)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.iterations").value(2))
                .andExpect(jsonPath("$.data.keyLengthBytes").value(16))
                .andReturn()
                .getResponse()
                .getContentAsString();
        String second = mockMvc.perform(post("/api/v1/utils/crypto/pbkdf2")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(pbkdf2Body("password", "salt", 2, 16, null)))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();

        JsonNode data = objectMapper.readTree(first).path("data");
        assertThat(data.path("derivedKeyHex").asText()).hasSize(32);
        // identical requests reproduce identical output
        assertThat(objectMapper.readTree(second).path("data")).isEqualTo(data);
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/pbkdf2 - should select the JCE algorithm per request")
    void pbkdf2ShouldSelectJceAlgorithmPerRequest() throws Exception {
        mockMvc.perform(post("/api/v1/utils/crypto/pbkdf2")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(pbkdf2Body("password", "salt", 1, 64, "SHA-512")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.algorithm").value("PBKDF2WithHmacSHA512"))
                .andExpect(jsonPath("$.data.iterations").value(1))
                .andExpect(jsonPath("$.data.keyLengthBytes").value(64))
                .andExpect(jsonPath("$.data.derivedKeyHex").value("867f70cf1ade02cff3752599a3a53dc4af34c7a669815ae5d513"
                        + "554e1c8cf252c02d470a285a0501bad999bfe943c08f050235d7d68b1da55e63f73b60a57fce"));

        // lowercase alias resolves to the same transform
        mockMvc.perform(post("/api/v1/utils/crypto/pbkdf2")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(pbkdf2Body("password", "salt", 1, 32, "sha-512")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.algorithm").value("PBKDF2WithHmacSHA512"));

        // omitted algorithm defaults to SHA-256
        mockMvc.perform(post("/api/v1/utils/crypto/pbkdf2")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(pbkdf2Body("password", "salt", 1, 32, null)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.algorithm").value("PBKDF2WithHmacSHA256"))
                .andExpect(jsonPath("$.data.derivedKeyHex").value(PBKDF2_SHA256_VECTOR));
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/pbkdf2 - should answer 400 VALIDATION_ERROR for every invalid row")
    void pbkdf2ShouldReturnValidationErrorForInvalidInput() throws Exception {
        List<String> invalidBodies = new ArrayList<>();
        // 1-2: blank / null password and salt
        invalidBodies.add(pbkdf2Body("   ", "salt", 1, 32, null));
        invalidBodies.add(pbkdf2Body(null, "salt", 1, 32, null));
        invalidBodies.add(pbkdf2Body("password", " ", 1, 32, null));
        invalidBodies.add(pbkdf2Body("password", null, 1, 32, null));
        // 3-4: overlong password / salt
        invalidBodies.add(pbkdf2Body("a".repeat(8193), "salt", 1, 32, null));
        invalidBodies.add(pbkdf2Body("password", "a".repeat(8193), 1, 32, null));
        // 5: missing / out-of-range iterations
        invalidBodies.add("{\"password\":\"password\",\"salt\":\"salt\",\"keyLengthBytes\":32}");
        invalidBodies.add(pbkdf2Body("password", "salt", 0, 32, null));
        invalidBodies.add(pbkdf2Body("password", "salt", 1000001, 32, null));
        // 6: missing / out-of-range keyLengthBytes
        invalidBodies.add("{\"password\":\"password\",\"salt\":\"salt\",\"iterations\":1}");
        invalidBodies.add(pbkdf2Body("password", "salt", 1, 15, null));
        invalidBodies.add(pbkdf2Body("password", "salt", 1, 129, null));
        // 7: unsupported algorithm (and the present-but-empty value)
        invalidBodies.add(pbkdf2Body("password", "salt", 1, 32, "MD5"));
        invalidBodies.add(pbkdf2Body("password", "salt", 1, 32, ""));
        // nothing at all
        invalidBodies.add("{}");

        int before = journal.list(200, null).size();
        for (String body : invalidBodies) {
            mockMvc.perform(post("/api/v1/utils/crypto/pbkdf2")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(body))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.success").value(false))
                    .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                    .andExpect(jsonPath("$.message").value("Validation failed"));
        }
        // rejected at the HTTP boundary: no derivation ran, so nothing was journalled
        assertThat(journal.list(200, null).size()).isEqualTo(before);
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/pbkdf2 - should journal CRYPTO_PBKDF2 redacted and replay VERIFIED")
    void pbkdf2ShouldJournalRedactAndReplay() throws Exception {
        Set<String> before = journal.list(200, null).stream()
                .filter(e -> e.operation() == OperationType.CRYPTO_PBKDF2)
                .map(AuditEntry::id)
                .collect(Collectors.toSet());

        mockMvc.perform(post("/api/v1/utils/crypto/pbkdf2")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(pbkdf2Body("password", "salt", 1, 32, "SHA-256")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.derivedKeyHex").value(PBKDF2_SHA256_VECTOR));

        List<AuditEntry> entries = journal.list(200, null).stream()
                .filter(e -> e.operation() == OperationType.CRYPTO_PBKDF2)
                .filter(e -> !before.contains(e.id()))
                .toList();
        assertThat(entries).hasSize(1);
        AuditEntry entry = entries.get(0);
        assertThat(entry.state()).isEqualTo(JournalState.SUCCEEDED);
        assertThat(entry.replayable()).isTrue();
        // The journalled result keeps the shape but masks the key: the derived key is a password verifier, so
        // it must never be readable from the audit API (REQ-04 / DOD-14). The HTTP response above is the only
        // place the real key appears.
        assertThat(entry.result().path("derivedKeyHex").asText()).isEqualTo("***");
        assertThat(entry.result().path("algorithm").asText()).isEqualTo("PBKDF2WithHmacSHA256");
        assertThat(entry.result().path("iterations").asInt()).isEqualTo(1);
        assertThat(entry.result().path("keyLengthBytes").asInt()).isEqualTo(32);
        // the password is redacted in the retained request, the salt is not sensitive
        assertThat(entry.request().path("password").asText()).isEqualTo("***");
        assertThat(entry.request().path("salt").asText()).isEqualTo("salt");
        assertThat(entry.request().path("iterations").asInt()).isEqualTo(1);

        String listing = mockMvc.perform(get("/api/v1/utils/audit/entries"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();
        assertThat(listing).contains("CRYPTO_PBKDF2");
        assertThat(listing).contains("\"password\":\"***\"");
        assertThat(listing).doesNotContain("\"password\":\"password\"");
        // The derived key never reaches the audit read API either — neither in the listing nor in the entry.
        assertThat(listing).doesNotContain(PBKDF2_SHA256_VECTOR);
        assertThat(objectMapper.writeValueAsString(journal.find(entry.id()).orElseThrow().result()))
                .doesNotContain(PBKDF2_SHA256_VECTOR);

        String replayBody = mockMvc.perform(post("/api/v1/utils/audit/entries/" + entry.id() + "/replay"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.replay.state").value(ReplayState.VERIFIED.name()))
                .andReturn()
                .getResponse()
                .getContentAsString();

        JsonNode replayed = objectMapper.readTree(replayBody).path("data");
        // Replay reports the same masked projection the entry stored — it re-derives the key (that is why the
        // outcome is VERIFIED) but publishes no more than the write path did.
        assertThat(replayed.path("result").path("derivedKeyHex").asText()).isEqualTo("***");
        assertThat(replayed.path("result").path("algorithm").asText()).isEqualTo("PBKDF2WithHmacSHA256");
        assertThat(replayBody).doesNotContain(PBKDF2_SHA256_VECTOR);
        // Replay re-derives from the retained original request and must not append a second entry.
        assertThat(journal.list(200, null).stream()
                .filter(e -> e.operation() == OperationType.CRYPTO_PBKDF2)
                .count()).isEqualTo(before.size() + 1L);
    }

    @Test
    @DisplayName("GET /api/v1/utils/crypto/random - shouldDefaultToSixteenHexBytes")
    void shouldRandomDefaultToSixteenHexBytes() throws Exception {
        mockMvc.perform(get("/api/v1/utils/crypto/random"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.message").value("Random bytes generated successfully"))
                .andExpect(jsonPath("$.data.encoding").value("HEX"))
                .andExpect(jsonPath("$.data.length").value(16))
                .andExpect(jsonPath("$.data.value").value(org.hamcrest.Matchers.matchesPattern("[0-9A-F]{32}")));
    }

    @Test
    @DisplayName("GET /api/v1/utils/crypto/random - shouldHonourExplicitLengthAndEachEncoding")
    void shouldRandomHonourExplicitLengthAndEachEncoding() throws Exception {
        String base64 = mockMvc.perform(get("/api/v1/utils/crypto/random")
                        .param("length", "32")
                        .param("encoding", "BASE64"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.encoding").value("BASE64"))
                .andExpect(jsonPath("$.data.length").value(32))
                .andReturn().getResponse().getContentAsString();
        String base64Value = objectMapper.readTree(base64).path("data").path("value").asText();
        assertThat(java.util.Base64.getDecoder().decode(base64Value)).hasSize(32);

        String base64Url = mockMvc.perform(get("/api/v1/utils/crypto/random")
                        .param("length", "32")
                        .param("encoding", "BASE64URL"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.encoding").value("BASE64URL"))
                .andExpect(jsonPath("$.data.length").value(32))
                .andReturn().getResponse().getContentAsString();
        String base64UrlValue = objectMapper.readTree(base64Url).path("data").path("value").asText();
        assertThat(base64UrlValue).hasSize(43).doesNotContain("=").matches("[A-Za-z0-9_-]+");
        assertThat(java.util.Base64.getUrlDecoder().decode(base64UrlValue)).hasSize(32);

        String hex = mockMvc.perform(get("/api/v1/utils/crypto/random")
                        .param("length", "8")
                        .param("encoding", "hex"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.encoding").value("HEX"))
                .andExpect(jsonPath("$.data.value").value(org.hamcrest.Matchers.matchesPattern("[0-9A-F]{16}")))
                .andReturn().getResponse().getContentAsString();
        assertThat(objectMapper.readTree(hex).path("data").path("length").asInt()).isEqualTo(8);

        // two consecutive calls never return the same value
        String first = mockMvc.perform(get("/api/v1/utils/crypto/random").param("length", "32"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        String second = mockMvc.perform(get("/api/v1/utils/crypto/random").param("length", "32"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(objectMapper.readTree(first).path("data").path("value").asText())
                .isNotEqualTo(objectMapper.readTree(second).path("data").path("value").asText());

        // the documented boundaries are inside the contract
        mockMvc.perform(get("/api/v1/utils/crypto/random").param("length", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.value").value(org.hamcrest.Matchers.matchesPattern("[0-9A-F]{2}")));
        mockMvc.perform(get("/api/v1/utils/crypto/random").param("length", "1024"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length").value(1024));
    }

    @Test
    @DisplayName("GET /api/v1/utils/crypto/random - shouldRejectInvalidLengthAndEncoding")
    void shouldRandomRejectInvalidLengthAndEncoding() throws Exception {
        for (String length : List.of("0", "1025", "-1")) {
            mockMvc.perform(get("/api/v1/utils/crypto/random").param("length", length))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.success").value(false))
                    .andExpect(jsonPath("$.error").value("BAD_REQUEST"))
                    .andExpect(jsonPath("$.message")
                            .value(org.hamcrest.Matchers.containsString("length must be between 1 and 1024")));
        }
        // a non-numeric length is rejected by the type conversion before the service is reached
        mockMvc.perform(get("/api/v1/utils/crypto/random").param("length", "abc"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.message")
                        .value(org.hamcrest.Matchers.containsString("Invalid value 'abc' for parameter 'length'")));
        // an unpublished encoding is rejected rather than silently downgraded
        mockMvc.perform(get("/api/v1/utils/crypto/random").param("encoding", "BASE32"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.message")
                        .value(org.hamcrest.Matchers.containsString("Unsupported random encoding: expected HEX, BASE64 or BASE64URL")));
    }

    @Test
    @DisplayName("GET /api/v1/utils/crypto/random - shouldNotTouchTheAuditJournal")
    void shouldRandomNotTouchTheAuditJournal() throws Exception {
        int before = journal.list(200, null).size();

        mockMvc.perform(get("/api/v1/utils/crypto/random"))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/utils/crypto/random").param("length", "32").param("encoding", "BASE64"))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/utils/crypto/random").param("encoding", "BASE32"))
                .andExpect(status().isBadRequest());

        assertThat(journal.list(200, null).size()).isEqualTo(before);
        assertThat(journal.list(200, null).stream()
                .noneMatch(e -> e.operation().name().contains("RANDOM"))).isTrue();
        // no journalled operation was minted for the route: every OperationType is unrelated to random bytes
        assertThat(java.util.Arrays.stream(OperationType.values())
                .noneMatch(type -> type.name().contains("RANDOM"))).isTrue();
    }

    // --- POST /api/v1/utils/crypto/aes/encrypt + /aes/decrypt (UTILTOOLS-239) -------------------

    private static final String AES_KEY_BASE64 =
            Base64.getEncoder().encodeToString("0123456789abcdef".getBytes(StandardCharsets.UTF_8));

    private static final String AES_WRONG_KEY_BASE64 =
            Base64.getEncoder().encodeToString("fedcba9876543210".getBytes(StandardCharsets.UTF_8));

    private static final String AES_AUTH_FAILURE =
            "AES-GCM authentication failed: ciphertext, tag, IV, AAD or key is incorrect";

    private JsonNode aesEncryptOk(JsonNode request) throws Exception {
        String body = mockMvc.perform(post("/api/v1/utils/crypto/aes/encrypt")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();
        return objectMapper.readTree(body).path("data");
    }

    private static String aesBase64(byte[] bytes) {
        return Base64.getEncoder().encodeToString(bytes);
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/aes/encrypt - should return the 200 envelope and round-trip through aes/decrypt")
    void aesEncryptShouldReturn200EnvelopeAndDecryptRoundTrip() throws Exception {
        String plaintext = "attack at dawn \u2603";
        String aad = "header:v1";

        String encryptBody = mockMvc.perform(post("/api/v1/utils/crypto/aes/encrypt")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"plaintext": "attack at dawn \\u2603", "aad": "header:v1",
                                 "keyBase64": "%s"}
                                """.formatted(AES_KEY_BASE64)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.message").value("AES-GCM encryption completed successfully"))
                .andExpect(jsonPath("$.data.algorithm").value("AES-128-GCM"))
                .andExpect(jsonPath("$.data.keyBits").value(128))
                .andExpect(jsonPath("$.data.tagBits").value(128))
                .andExpect(jsonPath("$.data.aadBytes").value(9))
                .andReturn()
                .getResponse()
                .getContentAsString();

        assertThat(encryptBody).doesNotContain(AES_KEY_BASE64);
        JsonNode encrypted = objectMapper.readTree(encryptBody).path("data");
        String ivBase64 = encrypted.path("ivBase64").asText();
        String ciphertextBase64 = encrypted.path("ciphertextBase64").asText();
        assertThat(Base64.getDecoder().decode(ivBase64)).hasSize(12);
        assertThat(Base64.getDecoder().decode(ciphertextBase64))
                .hasSize(plaintext.getBytes(StandardCharsets.UTF_8).length + 16);

        String decryptBody = mockMvc.perform(post("/api/v1/utils/crypto/aes/decrypt")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"ciphertextBase64": "%s", "keyBase64": "%s", "ivBase64": "%s",
                                 "aad": "header:v1"}
                                """.formatted(ciphertextBase64, AES_KEY_BASE64, ivBase64)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.message").value("AES-GCM decryption completed successfully"))
                .andExpect(jsonPath("$.data.plaintext").value(plaintext))
                .andExpect(jsonPath("$.data.algorithm").value("AES-128-GCM"))
                .andExpect(jsonPath("$.data.keyBits").value(128))
                .andExpect(jsonPath("$.data.ivBase64").value(ivBase64))
                .andExpect(jsonPath("$.data.aadBytes").value(9))
                .andReturn()
                .getResponse()
                .getContentAsString();

        assertThat(decryptBody).doesNotContain(AES_KEY_BASE64);

        // A second encryption of the identical request must not reuse the IV or the ciphertext.
        ObjectNode repeat = objectMapper.createObjectNode();
        repeat.put("plaintext", plaintext);
        repeat.put("aad", aad);
        repeat.put("keyBase64", AES_KEY_BASE64);
        JsonNode second = aesEncryptOk(repeat);
        assertThat(second.path("ivBase64").asText()).isNotEqualTo(ivBase64);
        assertThat(second.path("ciphertextBase64").asText()).isNotEqualTo(ciphertextBase64);

        // The empty plaintext is a valid input and round-trips as an empty string.
        ObjectNode empty = objectMapper.createObjectNode();
        empty.put("plaintext", "");
        empty.put("keyBase64", AES_KEY_BASE64);
        JsonNode emptyEncrypted = aesEncryptOk(empty);
        mockMvc.perform(post("/api/v1/utils/crypto/aes/decrypt")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"ciphertextBase64": "%s", "keyBase64": "%s", "ivBase64": "%s"}
                                """.formatted(emptyEncrypted.path("ciphertextBase64").asText(), AES_KEY_BASE64,
                                emptyEncrypted.path("ivBase64").asText())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.plaintext").value(""))
                .andExpect(jsonPath("$.data.aadBytes").value(0));
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/aes - should answer 400 VALIDATION_ERROR and open no journal entry")
    void aesShouldRejectValidationErrorsWith400() throws Exception {
        Set<String> before = journal.list(200, null).stream().map(AuditEntry::id).collect(Collectors.toSet());
        String overCapPlaintext = "a".repeat(8193);
        String overCapAad = "b".repeat(4097);
        String overCapCiphertext = "A".repeat(16385);

        record BadCall(String path, String json, String expectedDetail) {
        }
        List<BadCall> calls = List.of(
                new BadCall("/api/v1/utils/crypto/aes/encrypt",
                        objectMapper.writeValueAsString(Map.of("keyBase64", AES_KEY_BASE64)),
                        "plaintext is required"),
                new BadCall("/api/v1/utils/crypto/aes/encrypt",
                        objectMapper.writeValueAsString(Map.of("plaintext", "p", "keyBase64", "   ")),
                        "keyBase64 is required"),
                new BadCall("/api/v1/utils/crypto/aes/encrypt",
                        objectMapper.writeValueAsString(
                                Map.of("plaintext", overCapPlaintext, "keyBase64", AES_KEY_BASE64)),
                        "plaintext must be at most 8192 characters"),
                new BadCall("/api/v1/utils/crypto/aes/encrypt",
                        objectMapper.writeValueAsString(
                                Map.of("plaintext", "p", "aad", overCapAad, "keyBase64", AES_KEY_BASE64)),
                        "aad must be at most 4096 characters"),
                new BadCall("/api/v1/utils/crypto/aes/encrypt",
                        objectMapper.writeValueAsString(Map.of("plaintext", "p", "keyBase64", AES_KEY_BASE64,
                                "ivBase64", aesBase64(new byte[12]))),
                        "ivBase64 must not be supplied on encrypt: the server generates a fresh 12-byte IV for every call"),
                new BadCall("/api/v1/utils/crypto/aes/decrypt",
                        objectMapper.writeValueAsString(Map.of("keyBase64", AES_KEY_BASE64,
                                "ivBase64", aesBase64(new byte[12]))),
                        "ciphertextBase64 is required"),
                new BadCall("/api/v1/utils/crypto/aes/decrypt",
                        objectMapper.writeValueAsString(Map.of("ciphertextBase64", aesBase64(new byte[32]),
                                "keyBase64", "  ", "ivBase64", aesBase64(new byte[12]))),
                        "keyBase64 is required"),
                new BadCall("/api/v1/utils/crypto/aes/decrypt",
                        objectMapper.writeValueAsString(Map.of("ciphertextBase64", aesBase64(new byte[32]),
                                "keyBase64", AES_KEY_BASE64, "ivBase64", " ")),
                        "ivBase64 is required"),
                new BadCall("/api/v1/utils/crypto/aes/decrypt",
                        objectMapper.writeValueAsString(Map.of("ciphertextBase64", overCapCiphertext,
                                "keyBase64", AES_KEY_BASE64, "ivBase64", aesBase64(new byte[12]))),
                        "ciphertextBase64 must be at most 16384 characters"),
                new BadCall("/api/v1/utils/crypto/aes/decrypt",
                        objectMapper.writeValueAsString(Map.of("ciphertextBase64", aesBase64(new byte[32]),
                                "keyBase64", AES_KEY_BASE64, "ivBase64", aesBase64(new byte[12]),
                                "aad", overCapAad)),
                        "aad must be at most 4096 characters"));

        for (BadCall call : calls) {
            String body = mockMvc.perform(post(call.path())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(call.json()))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.success").value(false))
                    .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                    .andExpect(jsonPath("$.details").value(org.hamcrest.Matchers.hasItem(call.expectedDetail())))
                    .andReturn()
                    .getResponse()
                    .getContentAsString();
            assertThat(body).doesNotContain(AES_KEY_BASE64);
        }

        // Bean validation rejects before the controller, so the journal never opened an entry.
        assertThat(journal.list(200, null).stream().map(AuditEntry::id).collect(Collectors.toSet()))
                .isEqualTo(before);
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/aes - should answer 400 BAD_REQUEST for authentication and format failures")
    void aesShouldRejectAuthenticationAndFormatFailuresWith400() throws Exception {
        ObjectNode request = objectMapper.createObjectNode();
        request.put("plaintext", "attack at dawn");
        request.put("aad", "header:v1");
        request.put("keyBase64", AES_KEY_BASE64);
        JsonNode encrypted = aesEncryptOk(request);
        String ciphertextBase64 = encrypted.path("ciphertextBase64").asText();
        String ivBase64 = encrypted.path("ivBase64").asText();

        byte[] sealed = Base64.getDecoder().decode(ciphertextBase64);
        byte[] tamperedCiphertext = sealed.clone();
        tamperedCiphertext[0] ^= 0x01;
        byte[] tamperedTag = sealed.clone();
        tamperedTag[tamperedTag.length - 1] ^= 0x01;
        byte[] tamperedIv = Base64.getDecoder().decode(ivBase64);
        tamperedIv[0] ^= 0x01;

        record BadCall(String json, String expectedSubstring) {
        }
        List<BadCall> decryptCalls = List.of(
                new BadCall(aesDecryptJson("not base64!!", AES_KEY_BASE64, ivBase64, "header:v1"),
                        "ciphertextBase64 is not valid standard Base64"),
                new BadCall(aesDecryptJson(ciphertextBase64, "not base64!!", ivBase64, "header:v1"),
                        "keyBase64 is not valid standard Base64"),
                new BadCall(aesDecryptJson(ciphertextBase64, AES_KEY_BASE64, "not base64!!", "header:v1"),
                        "ivBase64 is not valid standard Base64"),
                new BadCall(aesDecryptJson(ciphertextBase64, aesBase64(new byte[15]), ivBase64, "header:v1"),
                        "keyBase64 must decode to 16, 24 or 32 bytes"),
                new BadCall(aesDecryptJson(ciphertextBase64, AES_KEY_BASE64, aesBase64(new byte[11]), "header:v1"),
                        "ivBase64 must decode to exactly 12 bytes"),
                new BadCall(aesDecryptJson(ciphertextBase64, AES_KEY_BASE64, aesBase64(new byte[16]), "header:v1"),
                        "ivBase64 must decode to exactly 12 bytes"),
                new BadCall(aesDecryptJson(aesBase64(tamperedCiphertext), AES_KEY_BASE64, ivBase64, "header:v1"),
                        AES_AUTH_FAILURE),
                new BadCall(aesDecryptJson(aesBase64(tamperedTag), AES_KEY_BASE64, ivBase64, "header:v1"),
                        AES_AUTH_FAILURE),
                new BadCall(aesDecryptJson(ciphertextBase64, AES_KEY_BASE64, aesBase64(tamperedIv), "header:v1"),
                        AES_AUTH_FAILURE),
                new BadCall(aesDecryptJson(ciphertextBase64, AES_KEY_BASE64, ivBase64, "header:v2"),
                        AES_AUTH_FAILURE),
                new BadCall(aesDecryptJson(ciphertextBase64, AES_WRONG_KEY_BASE64, ivBase64, "header:v1"),
                        AES_AUTH_FAILURE));

        for (BadCall call : decryptCalls) {
            String body = mockMvc.perform(post("/api/v1/utils/crypto/aes/decrypt")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(call.json()))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.success").value(false))
                    .andExpect(jsonPath("$.error").value("BAD_REQUEST"))
                    .andExpect(jsonPath("$.message").value(containsString(call.expectedSubstring())))
                    .andReturn()
                    .getResponse()
                    .getContentAsString();
            assertThat(body).doesNotContain(AES_KEY_BASE64);
            assertThat(body).doesNotContain(AES_WRONG_KEY_BASE64);
            assertThat(body).doesNotContain("attack at dawn");
        }

        // The encrypt route reaches its byte-length guards for multi-byte text under the character caps.
        String overBytePlaintext = "\u2603".repeat(2731);
        String overByteAad = "\ud834\udd1e".repeat(1366);
        record EncryptBadCall(String json, String expectedSubstring) {
        }
        List<EncryptBadCall> encryptCalls = List.of(
                new EncryptBadCall(objectMapper.writeValueAsString(
                        Map.of("plaintext", overBytePlaintext, "keyBase64", AES_KEY_BASE64)),
                        "plaintext must be at most 8192 bytes"),
                new EncryptBadCall(objectMapper.writeValueAsString(
                        Map.of("plaintext", "p", "aad", overByteAad, "keyBase64", AES_KEY_BASE64)),
                        "aad must be at most 4096 bytes"));

        for (EncryptBadCall call : encryptCalls) {
            String body = mockMvc.perform(post("/api/v1/utils/crypto/aes/encrypt")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(call.json()))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error").value("BAD_REQUEST"))
                    .andExpect(jsonPath("$.message").value(containsString(call.expectedSubstring())))
                    .andReturn()
                    .getResponse()
                    .getContentAsString();
            assertThat(body).doesNotContain(AES_KEY_BASE64);
        }
    }

    private String aesDecryptJson(String ciphertextBase64, String keyBase64, String ivBase64, String aad) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("ciphertextBase64", ciphertextBase64);
        node.put("keyBase64", keyBase64);
        node.put("ivBase64", ivBase64);
        if (aad != null) {
            node.put("aad", aad);
        }
        return node.toString();
    }

    @Test
    @DisplayName("POST /api/v1/utils/crypto/aes - should journal redacted, non-replayable entries")
    void aesShouldJournalRedactedEntries() throws Exception {
        assertThat(OperationType.CRYPTO_AES_ENCRYPT.isDeterministic()).isFalse();
        assertThat(OperationType.CRYPTO_AES_DECRYPT.isDeterministic()).isFalse();
        Set<String> before = journal.list(200, null).stream().map(AuditEntry::id).collect(Collectors.toSet());

        ObjectNode request = objectMapper.createObjectNode();
        request.put("plaintext", "attack at dawn");
        request.put("aad", "header:v1");
        request.put("keyBase64", AES_KEY_BASE64);
        JsonNode encrypted = aesEncryptOk(request);

        mockMvc.perform(post("/api/v1/utils/crypto/aes/decrypt")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(aesDecryptJson(encrypted.path("ciphertextBase64").asText(), AES_KEY_BASE64,
                                encrypted.path("ivBase64").asText(), "header:v1")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.plaintext").value("attack at dawn"));

        List<AuditEntry> encryptEntries = journal.list(200, null).stream()
                .filter(e -> !before.contains(e.id()))
                .filter(e -> e.operation() == OperationType.CRYPTO_AES_ENCRYPT)
                .toList();
        List<AuditEntry> decryptEntries = journal.list(200, null).stream()
                .filter(e -> !before.contains(e.id()))
                .filter(e -> e.operation() == OperationType.CRYPTO_AES_DECRYPT)
                .toList();
        assertThat(encryptEntries).hasSize(1);
        assertThat(decryptEntries).hasSize(1);

        AuditEntry encryptEntry = encryptEntries.get(0);
        assertThat(encryptEntry.state()).isEqualTo(JournalState.SUCCEEDED);
        assertThat(encryptEntry.request().path("keyBase64").asText()).isEqualTo("***");
        assertThat(encryptEntry.request().path("plaintext").asText()).isEqualTo("***");
        assertThat(encryptEntry.request().path("aad").asText()).isEqualTo("header:v1");
        assertThat(encryptEntry.result().path("ciphertextBase64").asText())
                .isEqualTo(encrypted.path("ciphertextBase64").asText());
        assertThat(encryptEntry.result().path("ivBase64").asText()).isEqualTo(encrypted.path("ivBase64").asText());
        assertThat(encryptEntry.result().path("algorithm").asText()).isEqualTo("AES-128-GCM");
        assertThat(encryptEntry.result().path("keyBits").asInt()).isEqualTo(128);
        assertThat(encryptEntry.result().path("aadBytes").asInt()).isEqualTo(9);

        AuditEntry decryptEntry = decryptEntries.get(0);
        assertThat(decryptEntry.state()).isEqualTo(JournalState.SUCCEEDED);
        assertThat(decryptEntry.request().path("keyBase64").asText()).isEqualTo("***");
        assertThat(decryptEntry.request().path("ciphertextBase64").asText())
                .isEqualTo(encrypted.path("ciphertextBase64").asText());
        assertThat(decryptEntry.request().path("ivBase64").asText()).isEqualTo(encrypted.path("ivBase64").asText());
        // the decrypted plaintext is masked in the journal projection, never stored or served
        assertThat(decryptEntry.result().path("plaintext").asText()).isEqualTo("***");
        assertThat(decryptEntry.result().path("algorithm").asText()).isEqualTo("AES-128-GCM");
        assertThat(decryptEntry.result().path("keyBits").asInt()).isEqualTo(128);
        assertThat(decryptEntry.result().path("ivBase64").asText()).isEqualTo(encrypted.path("ivBase64").asText());
        assertThat(decryptEntry.result().path("aadBytes").asInt()).isEqualTo(9);

        // The audit read API must not republish the key or any plaintext.
        String listing = mockMvc.perform(get("/api/v1/utils/audit/entries"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();
        assertThat(listing).contains("CRYPTO_AES_ENCRYPT");
        assertThat(listing).contains("CRYPTO_AES_DECRYPT");
        assertThat(listing).contains("\"keyBase64\":\"***\"");
        assertThat(listing).contains("\"plaintext\":\"***\"");
        assertThat(listing).doesNotContain(AES_KEY_BASE64);
        assertThat(listing).doesNotContain("attack at dawn");
    }

    @Test
    @DisplayName("POST /api/v1/utils/audit/entries/{id}/replay - should refuse AES entries with 409 REPLAY_CONFLICT")
    void aesShouldRefuseReplayWith409() throws Exception {
        ObjectNode request = objectMapper.createObjectNode();
        request.put("plaintext", "attack at dawn");
        request.put("keyBase64", AES_KEY_BASE64);

        String encryptBody = mockMvc.perform(post("/api/v1/utils/crypto/aes/encrypt")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.message").value("AES-GCM encryption completed successfully"))
                .andReturn()
                .getResponse()
                .getContentAsString();
        assertThat(encryptBody).doesNotContain(AES_KEY_BASE64);
        JsonNode encrypted = objectMapper.readTree(encryptBody).path("data");

        String decryptBody = mockMvc.perform(post("/api/v1/utils/crypto/aes/decrypt")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(aesDecryptJson(encrypted.path("ciphertextBase64").asText(), AES_KEY_BASE64,
                                encrypted.path("ivBase64").asText(), null)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.message").value("AES-GCM decryption completed successfully"))
                .andReturn()
                .getResponse()
                .getContentAsString();
        assertThat(decryptBody).doesNotContain(AES_KEY_BASE64);

        List<AuditEntry> encryptEntries = journal.list(200, null).stream()
                .filter(e -> e.operation() == OperationType.CRYPTO_AES_ENCRYPT)
                .toList();
        List<AuditEntry> decryptEntries = journal.list(200, null).stream()
                .filter(e -> e.operation() == OperationType.CRYPTO_AES_DECRYPT)
                .toList();
        assertThat(encryptEntries).isNotEmpty();
        assertThat(decryptEntries).isNotEmpty();
        int before = journal.list(200, null).size();

        for (AuditEntry entry : List.of(encryptEntries.get(0), decryptEntries.get(0))) {
            String body = mockMvc.perform(post("/api/v1/utils/audit/entries/" + entry.id() + "/replay"))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.success").value(false))
                    .andExpect(jsonPath("$.error").value("REPLAY_CONFLICT"))
                    .andExpect(jsonPath("$.message").value(containsString("non-deterministic")))
                    .andReturn()
                    .getResponse()
                    .getContentAsString();
            assertThat(body).doesNotContain(AES_KEY_BASE64);
            assertThat(body).doesNotContain("attack at dawn");
        }

        // A refused replay appends no second journal entry.
        assertThat(journal.list(200, null)).hasSize(before);
    }
}
