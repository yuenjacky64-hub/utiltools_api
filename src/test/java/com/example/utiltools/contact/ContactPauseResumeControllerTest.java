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

import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * MockMvc surface of the operator-fenced pause / resume route pair (REQ-02 / REQ-03 / REQ-05): the
 * validated bodies, the {@code PAUSED} and {@code DISPATCHING} snapshots, the omitted pause fields
 * and the 400 / 404 / 409 / 429 envelopes.
 */
@WebMvcTest(ContactController.class)
@Import(GlobalExceptionHandler.class)
@EnableConfigurationProperties(RateLimitProperties.class)
class ContactPauseResumeControllerTest {

    private static final String BASE = "/api/v1/utils/contact/submissions";
    private static final String REASON = "waiting on the mail relay";

    @Autowired
    private MockMvc mockMvc;

    @MockBean
    private ContactSubmissionService service;

    /** The {@code PAUSED} snapshot a winning pause returns: no lease, no heartbeat, no worker. */
    private static ContactSubmissionResponse pausedSnapshot(String id, int attempt, Instant at) {
        return new ContactSubmissionResponse(id, ContactStatus.PAUSED, "Ada Lovelace",
                "ada@example.com", "Saturday in June - is the venue step-free?", null, attempt, 3,
                new ContactAttempt(attempt, ContactStatus.PAUSED, at.minusSeconds(1), null, null,
                        "entry-1", null, null, null),
                null, at, REASON);
    }

    /** The {@code DISPATCHING} snapshot a winning resume returns: fresh lease, pause cleared. */
    private static ContactSubmissionResponse resumedSnapshot(String id, int attempt, Instant at) {
        return new ContactSubmissionResponse(id, ContactStatus.DISPATCHING, "Ada Lovelace",
                "ada@example.com", "Saturday in June - is the venue step-free?", null, attempt, 3,
                new ContactAttempt(attempt, ContactStatus.DISPATCHING, at.minusSeconds(1), null,
                        null, "entry-1", at, at.plusSeconds(30), null),
                null, null, null);
    }

    @Test
    @DisplayName("DOD-10: POST {id}/pause answers 200 with the PAUSED snapshot and its 400/404/409 "
            + "envelopes")
    void pauseRouteReturnsPausedSnapshotAndErrorEnvelopes() throws Exception {
        Instant at = Instant.parse("2026-01-01T00:00:10Z");
        when(service.pause("sub-1", 1, REASON)).thenReturn(pausedSnapshot("sub-1", 1, at));

        mockMvc.perform(post(BASE + "/sub-1/pause").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"attempt\": 1, \"reason\": \"" + REASON + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.id").value("sub-1"))
                .andExpect(jsonPath("$.data.status").value("PAUSED"))
                .andExpect(jsonPath("$.data.attempt").value(1))
                .andExpect(jsonPath("$.data.pausedAt").value("2026-01-01T00:00:10Z"))
                .andExpect(jsonPath("$.data.pauseReason").value(REASON))
                .andExpect(jsonPath("$.data.deadlineAt").doesNotExist())
                .andExpect(jsonPath("$.data.currentAttempt.lastHeartbeatAt").doesNotExist())
                .andExpect(jsonPath("$.data.currentAttempt.executionLeaseExpiresAt").doesNotExist())
                .andExpect(jsonPath("$.data.currentAttempt.nextRetryAt").doesNotExist());

        // A snapshot with no pause bookkeeping omits both fields entirely (REQ-05).
        when(service.pause("sub-2", 2, REASON)).thenReturn(new ContactSubmissionResponse("sub-2",
                ContactStatus.PAUSED, "Ada Lovelace", "ada@example.com", "message", null, 2, 3,
                new ContactAttempt(2, ContactStatus.PAUSED, at, null, null, "entry-2", null, null,
                        null)));
        mockMvc.perform(post(BASE + "/sub-2/pause").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"attempt\": 2, \"reason\": \"" + REASON + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.pausedAt").doesNotExist())
                .andExpect(jsonPath("$.data.pauseReason").doesNotExist());

        verify(service, times(1)).pause("sub-1", 1, REASON);
        verify(service, never()).heartbeat(anyString(), anyInt());
        verify(service, never()).resume(anyString(), anyInt());

        // 400 VALIDATION_ERROR before the service is entered.
        String[] invalidBodies = {
                "{\"reason\": \"" + REASON + "\"}",
                "{\"attempt\": 0, \"reason\": \"" + REASON + "\"}",
                "{\"attempt\": -3, \"reason\": \"" + REASON + "\"}",
                "{\"attempt\": 1}",
                "{\"attempt\": 1, \"reason\": \"   \"}",
                "{\"attempt\": 1, \"reason\": \"" + "r".repeat(201) + "\"}",
                "{\"attempt\": 1, \"reason\": \"bad\\nreason\"}",
                "{\"attempt\": 1, \"reason\": \"bad\\u0007reason\"}"
        };
        for (String body : invalidBodies) {
            mockMvc.perform(post(BASE + "/sub-1/pause").contentType(MediaType.APPLICATION_JSON)
                            .content(body))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.success").value(false))
                    .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                    .andExpect(jsonPath("$.details").isArray());
        }
        // A missing body never reaches bean validation: it is still a 400.
        mockMvc.perform(post(BASE + "/sub-1/pause").contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false));

        // 404 CONTACT_SUBMISSION_NOT_FOUND.
        when(service.pause("ghost", 1, REASON))
                .thenThrow(new ContactSubmissionNotFoundException("ghost"));
        mockMvc.perform(post(BASE + "/ghost/pause").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"attempt\": 1, \"reason\": \"" + REASON + "\"}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("CONTACT_SUBMISSION_NOT_FOUND"));

        // 409 CONTACT_TRANSITION_CONFLICT: stale attempt, in-flight dispatch, terminal row.
        when(service.pause("sub-3", 1, REASON))
                .thenThrow(new ContactTransitionConflictException("sub-3", ContactStatus.PAUSED,
                        2, 3, "stale attempt generation"));
        when(service.pause("sub-4", 1, REASON))
                .thenThrow(new ContactTransitionConflictException("sub-4",
                        ContactStatus.DISPATCHING, 1, 3, "already inside the dispatcher"));
        when(service.pause("sub-5", 1, REASON))
                .thenThrow(new ContactTransitionConflictException("sub-5",
                        ContactStatus.DELIVERED, 1, 3, "may only be paused while pre-dispatch"));
        for (String id : new String[] {"sub-3", "sub-4", "sub-5"}) {
            mockMvc.perform(post(BASE + "/" + id + "/pause")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"attempt\": 1, \"reason\": \"" + REASON + "\"}"))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.success").value(false))
                    .andExpect(jsonPath("$.error").value("CONTACT_TRANSITION_CONFLICT"));
        }

        verify(service, never()).pause(eq("sub-1"), eq(0), anyString());
        verify(service, never()).pause(eq("sub-1"), eq(-3), anyString());
    }

    @Test
    @DisplayName("DOD-11: POST {id}/resume answers 200 with the DISPATCHING snapshot at the same "
            + "attempt and its 400/404/409/429 envelopes")
    void resumeRouteReturnsDispatchingSnapshotAndErrorEnvelopes() throws Exception {
        Instant at = Instant.parse("2026-01-01T00:00:20Z");
        when(service.resume("sub-1", 1)).thenReturn(resumedSnapshot("sub-1", 1, at));

        mockMvc.perform(post(BASE + "/sub-1/resume").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"attempt\": 1}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.id").value("sub-1"))
                .andExpect(jsonPath("$.data.status").value("DISPATCHING"))
                .andExpect(jsonPath("$.data.attempt").value(1))
                .andExpect(jsonPath("$.data.pausedAt").doesNotExist())
                .andExpect(jsonPath("$.data.pauseReason").doesNotExist())
                .andExpect(jsonPath("$.data.currentAttempt.lastHeartbeatAt")
                        .value("2026-01-01T00:00:20Z"))
                .andExpect(jsonPath("$.data.currentAttempt.executionLeaseExpiresAt")
                        .value("2026-01-01T00:00:50Z"))
                .andExpect(jsonPath("$.data.currentAttempt.auditEntryId").value("entry-1"));

        // The validated attempt reaches the service verbatim; no attempt is spent or restarted.
        verify(service, times(1)).resume("sub-1", 1);
        verify(service, never()).pause(anyString(), anyInt(), anyString());
        verify(service, never()).heartbeat(anyString(), anyInt());
        verify(service, never()).redrive(anyString());
        verify(service, never()).retry(anyString());

        // 400 VALIDATION_ERROR before the service is entered.
        String[] invalidBodies = {
                "{}",
                "{\"attempt\": 0}",
                "{\"attempt\": -1}"
        };
        for (String body : invalidBodies) {
            mockMvc.perform(post(BASE + "/sub-1/resume").contentType(MediaType.APPLICATION_JSON)
                            .content(body))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.success").value(false))
                    .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                    .andExpect(jsonPath("$.details").isArray());
        }
        // A missing body is a 400 as well, before the service is entered.
        mockMvc.perform(post(BASE + "/sub-1/resume").contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false));

        // 404 CONTACT_SUBMISSION_NOT_FOUND.
        when(service.resume("ghost", 1)).thenThrow(new ContactSubmissionNotFoundException("ghost"));
        mockMvc.perform(post(BASE + "/ghost/resume").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"attempt\": 1}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("CONTACT_SUBMISSION_NOT_FOUND"));

        // 409 CONTACT_TRANSITION_CONFLICT: not PAUSED, stale attempt, expired deadline.
        when(service.resume("sub-2", 1))
                .thenThrow(new ContactTransitionConflictException("sub-2",
                        ContactStatus.DISPATCHING, 1, 3, "may only be resumed while PAUSED"));
        when(service.resume("sub-3", 1))
                .thenThrow(new ContactTransitionConflictException("sub-3", ContactStatus.PAUSED,
                        2, 3, "stale attempt generation"));
        when(service.resume("sub-4", 1))
                .thenThrow(new ContactTransitionConflictException("sub-4", ContactStatus.PAUSED,
                        1, 3, "deadline already expired"));
        for (String id : new String[] {"sub-2", "sub-3", "sub-4"}) {
            mockMvc.perform(post(BASE + "/" + id + "/resume").contentType(MediaType.APPLICATION_JSON)
                            .content("{\"attempt\": 1}"))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.success").value(false))
                    .andExpect(jsonPath("$.error").value("CONTACT_TRANSITION_CONFLICT"));
        }

        // 409 CONTACT_DISPATCH_SUSPENDED: a closed process-wide or per-client gate.
        when(service.resume("sub-5", 1))
                .thenThrow(ContactDispatchSuspendedException.suspended(
                        Instant.parse("2026-01-01T00:00:00Z")));
        mockMvc.perform(post(BASE + "/sub-5/resume").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"attempt\": 1}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("CONTACT_DISPATCH_SUSPENDED"));

        // 429 CONTACT_QUEUE_FULL: the pending pool is saturated.
        when(service.resume("sub-6", 1)).thenThrow(new ContactQueueFullException());
        mockMvc.perform(post(BASE + "/sub-6/resume").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"attempt\": 1}"))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("CONTACT_QUEUE_FULL"));

        verify(service, never()).resume(eq("sub-1"), eq(0));
        verify(service, never()).resume(eq("sub-1"), eq(-1));
    }
}
