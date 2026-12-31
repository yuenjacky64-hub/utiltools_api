package com.example.utiltools.contact;

import com.example.utiltools.common.GlobalExceptionHandler;
import com.example.utiltools.ratelimit.RateLimitProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.util.List;

import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * MockMvc surface of the operator-abort route pair (REQ-01 / REQ-06): the validated abort body,
 * the {@code DEAD_LETTERED} snapshot with {@code CONTACT_OPERATOR_ABORTED}, the 400 / 404 / 409
 * envelopes, and the read-only newest-first abort log that must not be swallowed by
 * {@code GET /{id}}.
 */
@WebMvcTest(ContactController.class)
@Import(GlobalExceptionHandler.class)
@EnableConfigurationProperties(RateLimitProperties.class)
class ContactAbortControllerTest {

    private static final String BASE = "/api/v1/utils/contact/submissions";

    @Autowired
    private MockMvc mockMvc;

    @MockBean
    private ContactSubmissionService service;

    /** The {@code DEAD_LETTERED} snapshot a winning abort returns: no lease, no next retry. */
    private static ContactSubmissionResponse abortedSnapshot(String id, int attempt, Instant now) {
        return new ContactSubmissionResponse(id, ContactStatus.DEAD_LETTERED, "Ada Lovelace",
                "ada@example.com", "Saturday in June - is the venue step-free?", null, attempt, 3,
                new ContactAttempt(attempt, ContactStatus.DEAD_LETTERED, null, now,
                        ContactSubmissionService.CONTACT_OPERATOR_ABORTED, null, null, null, null));
    }

    @Test
    @DisplayName("DOD-01: POST {id}/abort answers 200 with the DEAD_LETTERED snapshot and its error envelopes")
    void abortReturnsDeadLetteredSnapshotAndErrorEnvelopes() throws Exception {
        Instant at = Instant.parse("2026-01-01T00:00:10Z");
        when(service.abort("sub-1", 2, "worker wedged"))
                .thenReturn(abortedSnapshot("sub-1", 2, at));

        mockMvc.perform(post(BASE + "/sub-1/abort").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"attempt\": 2, \"reason\": \"worker wedged\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.id").value("sub-1"))
                .andExpect(jsonPath("$.data.status").value("DEAD_LETTERED"))
                .andExpect(jsonPath("$.data.attempt").value(2))
                .andExpect(jsonPath("$.data.currentAttempt.error")
                        .value(ContactSubmissionService.CONTACT_OPERATOR_ABORTED))
                .andExpect(jsonPath("$.data.currentAttempt.lastHeartbeatAt").doesNotExist())
                .andExpect(jsonPath("$.data.currentAttempt.executionLeaseExpiresAt").doesNotExist())
                .andExpect(jsonPath("$.data.currentAttempt.nextRetryAt").doesNotExist());

        // The validated attempt and reason reach the service verbatim; nothing else is touched.
        verify(service, times(1)).abort("sub-1", 2, "worker wedged");
        verify(service, never()).heartbeat(anyString(), anyInt());
        verify(service, never()).redrive(anyString());

        // 400 VALIDATION_ERROR before the service is entered: missing attempt, attempt 0,
        // missing/blank/oversize/control-character reason.
        String[] invalidBodies = {
                "{\"reason\": \"worker wedged\"}",
                "{\"attempt\": 0, \"reason\": \"worker wedged\"}",
                "{\"attempt\": -3, \"reason\": \"worker wedged\"}",
                "{\"attempt\": 2}",
                "{\"attempt\": 2, \"reason\": \"   \"}",
                "{\"attempt\": 2, \"reason\": \"" + "r".repeat(201) + "\"}",
                "{\"attempt\": 2, \"reason\": \"bad\\nreason\"}",
                "{\"attempt\": 2, \"reason\": \"bad\\u0007reason\"}"
        };
        for (String body : invalidBodies) {
            mockMvc.perform(post(BASE + "/sub-1/abort").contentType(MediaType.APPLICATION_JSON)
                            .content(body))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.success").value(false))
                    .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                    .andExpect(jsonPath("$.details").isArray());
        }

        // 404 for an unknown id.
        when(service.abort("ghost", 1, "worker wedged"))
                .thenThrow(new ContactSubmissionNotFoundException("ghost"));
        mockMvc.perform(post(BASE + "/ghost/abort").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"attempt\": 1, \"reason\": \"worker wedged\"}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("CONTACT_SUBMISSION_NOT_FOUND"));

        // 409 for a stale generation or a row that is not DISPATCHING.
        when(service.abort("sub-2", 1, "worker wedged"))
                .thenThrow(new ContactTransitionConflictException("sub-2", ContactStatus.DISPATCHING,
                        2, 3, "stale attempt generation"));
        when(service.abort("sub-3", 1, "worker wedged"))
                .thenThrow(new ContactTransitionConflictException("sub-3", ContactStatus.QUEUED,
                        1, 3, "may only be aborted while DISPATCHING"));
        for (String id : new String[] {"sub-2", "sub-3"}) {
            mockMvc.perform(post(BASE + "/" + id + "/abort").contentType(MediaType.APPLICATION_JSON)
                            .content("{\"attempt\": 1, \"reason\": \"worker wedged\"}"))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.success").value(false))
                    .andExpect(jsonPath("$.error").value("CONTACT_TRANSITION_CONFLICT"));
        }

        // The refused bodies never reached the service: only the valid calls were recorded.
        verify(service, never()).abort(eq("sub-1"), eq(0), anyString());
        verify(service, never()).abort(eq("sub-1"), eq(-3), anyString());
    }

    @Test
    @DisplayName("DOD-02: GET /aborts returns newest-first records and is not swallowed by GET /{id}")
    void abortLogReturnsNewestFirstRecordsAndIsNotSwallowedByIdRoute() throws Exception {
        // A fresh registry answers an empty list with the default limit and the fixed capacity.
        when(service.abortLog(isNull()))
                .thenReturn(new ContactAbortLogResponse(List.of(), 20,
                        ContactSubmissionService.ABORT_LOG_CAPACITY));
        mockMvc.perform(get(BASE + "/aborts"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.aborts.length()").value(0))
                .andExpect(jsonPath("$.data.limit").value(20))
                .andExpect(jsonPath("$.data.capacity").value(100));

        // The literal segment must resolve ahead of GET /{id}: the {id} capture would look up a
        // submission literally called "aborts" and answer 404.
        when(service.get("aborts")).thenThrow(new ContactSubmissionNotFoundException("aborts"));
        mockMvc.perform(get(BASE + "/aborts"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));
        verify(service, never()).get("aborts");

        // Newest first, honouring the clamped limit, payload-free.
        when(service.abortLog(5)).thenReturn(new ContactAbortLogResponse(List.of(
                new ContactAbortRecord("sub-2", 2, ContactStatus.DISPATCHING,
                        ContactStatus.DEAD_LETTERED, 0, "worker wedged",
                        Instant.parse("2026-01-02T00:00:00Z")),
                new ContactAbortRecord("sub-1", 1, ContactStatus.DISPATCHING,
                        ContactStatus.DEAD_LETTERED, 1, "stuck lease",
                        Instant.parse("2026-01-01T00:00:00Z"))), 5,
                ContactSubmissionService.ABORT_LOG_CAPACITY));
        mockMvc.perform(get(BASE + "/aborts").param("limit", "5"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.limit").value(5))
                .andExpect(jsonPath("$.data.capacity").value(100))
                .andExpect(jsonPath("$.data.aborts.length()").value(2))
                .andExpect(jsonPath("$.data.aborts[0].submissionId").value("sub-2"))
                .andExpect(jsonPath("$.data.aborts[0].attempt").value(2))
                .andExpect(jsonPath("$.data.aborts[0].previousStatus").value("DISPATCHING"))
                .andExpect(jsonPath("$.data.aborts[0].status").value("DEAD_LETTERED"))
                .andExpect(jsonPath("$.data.aborts[0].redrives").value(0))
                .andExpect(jsonPath("$.data.aborts[0].reason").value("worker wedged"))
                .andExpect(jsonPath("$.data.aborts[0].abortedAt")
                        .value("2026-01-02T00:00:00Z"))
                .andExpect(jsonPath("$.data.aborts[0].name").doesNotExist())
                .andExpect(jsonPath("$.data.aborts[0].email").doesNotExist())
                .andExpect(jsonPath("$.data.aborts[0].message").doesNotExist())
                .andExpect(jsonPath("$.data.aborts[0].clientKey").doesNotExist())
                .andExpect(jsonPath("$.data.aborts[0].idempotencyKey").doesNotExist())
                .andExpect(jsonPath("$.data.aborts[1].submissionId").value("sub-1"));

        // An out-of-range limit is passed through so the service clamps it (1..100).
        when(service.abortLog(999)).thenReturn(new ContactAbortLogResponse(List.of(), 100,
                ContactSubmissionService.ABORT_LOG_CAPACITY));
        mockMvc.perform(get(BASE + "/aborts").param("limit", "999"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.limit").value(100));

        verify(service, times(2)).abortLog(isNull());
        verify(service, times(1)).abortLog(5);
        verify(service, times(1)).abortLog(999);

        // The read-only route opens no operation: no abort, no redrive, no purge, no heartbeat.
        verify(service, never()).abort(anyString(), anyInt(), anyString());
        verify(service, never()).redrive(anyString());
        verify(service, never()).heartbeat(anyString(), anyInt());
    }
}
