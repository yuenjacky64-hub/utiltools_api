package com.example.utiltools.common;

import com.example.utiltools.UtiltoolsApiApplication;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * End-to-end proof that the body gate runs before any endpoint work: an oversized request through
 * the real chain leaves no audit entry, job or contact submission behind, while the default 8 MiB
 * limit still accepts the 1,000,000-character payloads the DTO {@code @Size} bounds allow.
 */
@DisplayName("RequestBodyLimitFilter end-to-end")
class RequestBodyLimitSideEffectTest {

    private static final String CONTACT_PATH = "/api/v1/utils/contact/submissions";
    private static final String JOBS_PATH = "/api/v1/utils/jobs/hash";
    private static final String JOBS_LIST_PATH = "/api/v1/utils/jobs";
    private static final String AUDIT_ENTRIES_PATH = "/api/v1/utils/audit/entries";

    private static String oversizedJson(int filler) {
        return "{\"message\":\"" + "x".repeat(filler) + "\"}";
    }

    @Nested
    @SpringBootTest(classes = UtiltoolsApiApplication.class,
            properties = "utiltools.http.max-request-body-bytes=1024")
    @AutoConfigureMockMvc
    @DisplayName("with a small configured limit")
    class SmallLimit {

        @Autowired
        private MockMvc mockMvc;

        @Test
        @DisplayName("a rejected oversized request leaves no audit entry, job or contact submission")
        void rejectedOversizedRequestLeavesNoDomainState() throws Exception {
            String oversized = oversizedJson(4_096);

            mockMvc.perform(post(CONTACT_PATH)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(oversized))
                    .andExpect(status().is(RequestBodyLimitFilter.STATUS_PAYLOAD_TOO_LARGE))
                    .andExpect(header().exists(RequestContext.HEADER))
                    .andExpect(jsonPath("$.success").value(false))
                    .andExpect(jsonPath("$.error").value(RequestBodyLimitFilter.CODE))
                    .andExpect(jsonPath("$.details.limitBytes").value(1_024));

            mockMvc.perform(post(JOBS_PATH)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(oversized))
                    .andExpect(status().is(RequestBodyLimitFilter.STATUS_PAYLOAD_TOO_LARGE))
                    .andExpect(jsonPath("$.success").value(false))
                    .andExpect(jsonPath("$.error").value(RequestBodyLimitFilter.CODE));

            // No controller ran, so no domain state and no journal entry exist afterwards.
            mockMvc.perform(get(CONTACT_PATH))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data").isEmpty());
            mockMvc.perform(get(JOBS_LIST_PATH))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data").isEmpty());
            mockMvc.perform(get(AUDIT_ENTRIES_PATH))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data").isEmpty());
        }
    }

    @Nested
    @SpringBootTest(classes = UtiltoolsApiApplication.class)
    @AutoConfigureMockMvc
    @DisplayName("with the default 8388608 limit")
    class DefaultLimit {

        @Autowired
        private MockMvc mockMvc;

        @Test
        @DisplayName("a 1,000,000-character text and JSON payload is still accepted end to end")
        void defaultLimitAcceptsMillionCharacterPayload() throws Exception {
            String text = "a".repeat(1_000_000);
            mockMvc.perform(post("/api/v1/utils/text/transform")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"text\":\"" + text + "\",\"operation\":\"UPPER\"}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.success").value(true));

            String json = "[" + "1,".repeat(499_998) + "11]";
            mockMvc.perform(post("/api/v1/utils/json/format")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"json\":" + quote(json) + ",\"minify\":true}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.success").value(true));
        }

        /** Escapes the payload so it is a legal JSON string value. */
        private static String quote(String value) {
            return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
        }
    }
}
