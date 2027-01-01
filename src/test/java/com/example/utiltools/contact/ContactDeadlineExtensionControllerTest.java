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
 * MockMvc surface of the operator deadline-extension route pair (REQ-01 / REQ-05, DOD-05 / DOD-06):
 * the bounded payload-free extension log that must not be swallowed by {@code GET /{id}} and must
 * mutate nothing when polled, plus the 400 {@code VALIDATION_ERROR} bodies that never reach the
 * service and the 404 {@code CONTACT_SUBMISSION_NOT_FOUND} answers for unknown or purged ids.
 */
@WebMvcTest(ContactController.class)
@Import(GlobalExceptionHandler.class)
@EnableConfigurationProperties(RateLimitProperties.class)
class ContactDeadlineExtensionControllerTest {

    private static final String BASE = "/api/v1/utils/contact/submissions";
    private static final String REASON = "venue re-opened";

    @Autowired
    private MockMvc mockMvc;

    @MockBean
    private ContactSubmissionService service;

    // ── DOD-05 ─────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("DOD-05: GET /deadline-extensions returns the bounded payload-free log newest "
            + "first, is not swallowed by GET /{id} and mutates nothing when polled")
    void logIsBoundedPayloadFreeAndReadOnly() throws Exception {
        // A fresh registry answers an empty list with the default limit and the fixed capacity.
        when(service.deadlineExtensionLog(isNull()))
                .thenReturn(new ContactDeadlineExtensionLogResponse(List.of(), 20,
                        ContactSubmissionService.DEADLINE_EXTENSION_LOG_CAPACITY));
        mockMvc.perform(get(BASE + "/deadline-extensions"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.extensions.length()").value(0))
                .andExpect(jsonPath("$.data.limit").value(20))
                .andExpect(jsonPath("$.data.capacity").value(100));

        // The literal segment must resolve ahead of GET /{id}: the {id} capture would look up a
        // submission literally called "deadline-extensions" and answer 404.
        when(service.get("deadline-extensions"))
                .thenThrow(new ContactSubmissionNotFoundException("deadline-extensions"));
        mockMvc.perform(get(BASE + "/deadline-extensions"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));
        verify(service, never()).get("deadline-extensions");

        // Newest first, honouring the caller limit, carrying exactly the eight record components
        // and none of the submission payload.
        when(service.deadlineExtensionLog(5))
                .thenReturn(new ContactDeadlineExtensionLogResponse(List.of(
                        new ContactDeadlineExtensionRecord("sub-2", 2, 3,
                                Instant.parse("2026-01-02T00:00:00Z"),
                                Instant.parse("2026-01-02T00:01:00Z"), 1, "venue re-opened",
                                Instant.parse("2026-01-02T00:00:20Z")),
                        new ContactDeadlineExtensionRecord("sub-1", 1, 2,
                                Instant.parse("2026-01-01T00:00:00Z"),
                                Instant.parse("2026-01-01T00:01:00Z"), 1, "carrier outage",
                                Instant.parse("2026-01-01T00:00:20Z"))), 5,
                        ContactSubmissionService.DEADLINE_EXTENSION_LOG_CAPACITY));
        mockMvc.perform(get(BASE + "/deadline-extensions").param("limit", "5"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.limit").value(5))
                .andExpect(jsonPath("$.data.capacity").value(100))
                .andExpect(jsonPath("$.data.extensions.length()").value(2))
                .andExpect(jsonPath("$.data.extensions[0].submissionId").value("sub-2"))
                .andExpect(jsonPath("$.data.extensions[0].previousAttempt").value(2))
                .andExpect(jsonPath("$.data.extensions[0].attempt").value(3))
                .andExpect(jsonPath("$.data.extensions[0].previousDeadlineAt")
                        .value("2026-01-02T00:00:00Z"))
                .andExpect(jsonPath("$.data.extensions[0].newDeadlineAt")
                        .value("2026-01-02T00:01:00Z"))
                .andExpect(jsonPath("$.data.extensions[0].deadlineExtensions").value(1))
                .andExpect(jsonPath("$.data.extensions[0].reason").value("venue re-opened"))
                .andExpect(jsonPath("$.data.extensions[0].extendedAt")
                        .value("2026-01-02T00:00:20Z"))
                .andExpect(jsonPath("$.data.extensions[0].name").doesNotExist())
                .andExpect(jsonPath("$.data.extensions[0].email").doesNotExist())
                .andExpect(jsonPath("$.data.extensions[0].message").doesNotExist())
                .andExpect(jsonPath("$.data.extensions[0].clientKey").doesNotExist())
                .andExpect(jsonPath("$.data.extensions[0].idempotencyKey").doesNotExist())
                .andExpect(jsonPath("$.data.extensions[1].submissionId").value("sub-1"))
                .andExpect(jsonPath("$.data.extensions[1].reason").value("carrier outage"));

        // An out-of-range limit is passed through so the service clamps it (1..100) and the
        // capacity the log retains stays visible on every answer.
        when(service.deadlineExtensionLog(999))
                .thenReturn(new ContactDeadlineExtensionLogResponse(List.of(), 100,
                        ContactSubmissionService.DEADLINE_EXTENSION_LOG_CAPACITY));
        mockMvc.perform(get(BASE + "/deadline-extensions").param("limit", "999"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.limit").value(100))
                .andExpect(jsonPath("$.data.capacity").value(100));

        // Repeated polling is a pure read: the same answer, the same call count growth and no
        // extension, retry, redrive, heartbeat, abort or purge entry.
        mockMvc.perform(get(BASE + "/deadline-extensions").param("limit", "5"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.extensions[0].submissionId").value("sub-2"));
        verify(service, times(2)).deadlineExtensionLog(isNull());
        verify(service, times(2)).deadlineExtensionLog(5);
        verify(service, times(1)).deadlineExtensionLog(999);
        verify(service, never()).extendDeadline(anyString(), anyInt(), anyInt(), anyString());
        verify(service, never()).retry(anyString());
        verify(service, never()).redrive(anyString());
        verify(service, never()).heartbeat(anyString(), anyInt());
        verify(service, never()).abort(anyString(), anyInt(), anyString());
    }

    // ── DOD-06 ─────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("DOD-06: invalid extend bodies are 400 VALIDATION_ERROR before the service is "
            + "entered and unknown or already-purged ids are 404 CONTACT_SUBMISSION_NOT_FOUND")
    void invalidBodyIsValidationErrorAndUnknownOrPurgedIdIsNotFound() throws Exception {
        // 400 VALIDATION_ERROR before the service is entered: missing attempt, attempt 0, missing
        // or out-of-range extensionSeconds, missing/blank/oversize/control-character reason.
        String[] invalidBodies = {
                "{\"extensionSeconds\": 60, \"reason\": \"" + REASON + "\"}",
                "{\"attempt\": 0, \"extensionSeconds\": 60, \"reason\": \"" + REASON + "\"}",
                "{\"attempt\": -2, \"extensionSeconds\": 60, \"reason\": \"" + REASON + "\"}",
                "{\"attempt\": 1, \"reason\": \"" + REASON + "\"}",
                "{\"attempt\": 1, \"extensionSeconds\": 0, \"reason\": \"" + REASON + "\"}",
                "{\"attempt\": 1, \"extensionSeconds\": 3601, \"reason\": \"" + REASON + "\"}",
                "{\"attempt\": 1, \"extensionSeconds\": -5, \"reason\": \"" + REASON + "\"}",
                "{\"attempt\": 1, \"extensionSeconds\": 60}",
                "{\"attempt\": 1, \"extensionSeconds\": 60, \"reason\": \"   \"}",
                "{\"attempt\": 1, \"extensionSeconds\": 60, \"reason\": \""
                        + "r".repeat(201) + "\"}",
                "{\"attempt\": 1, \"extensionSeconds\": 60, \"reason\": \"bad\\nreason\"}",
                "{\"attempt\": 1, \"extensionSeconds\": 60, \"reason\": \"bad\\u0007reason\"}"
        };
        for (String body : invalidBodies) {
            mockMvc.perform(post(BASE + "/sub-1/deadline/extend")
                            .contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.success").value(false))
                    .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                    .andExpect(jsonPath("$.details").isArray());
        }
        // Not one of the refused bodies reached the service, so no row, counter, lane entry,
        // journal entry or extension record could have moved.
        verify(service, never()).extendDeadline(anyString(), anyInt(), anyInt(), anyString());
        verify(service, never()).get(anyString());

        // 404 for an unknown id and for an id that has already been purged out of the registry.
        when(service.extendDeadline("ghost", 1, 60, REASON))
                .thenThrow(new ContactSubmissionNotFoundException("ghost"));
        when(service.extendDeadline("purged-1", 1, 60, REASON))
                .thenThrow(new ContactSubmissionNotFoundException("purged-1"));
        for (String id : new String[] {"ghost", "purged-1"}) {
            mockMvc.perform(post(BASE + "/" + id + "/deadline/extend")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"attempt\": 1, \"extensionSeconds\": 60, \"reason\": \""
                                    + REASON + "\"}"))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.success").value(false))
                    .andExpect(jsonPath("$.error").value("CONTACT_SUBMISSION_NOT_FOUND"));
        }
        verify(service, times(1)).extendDeadline("ghost", 1, 60, REASON);
        verify(service, times(1)).extendDeadline("purged-1", 1, 60, REASON);

        // 409 envelopes for the ineligible states the service reports once the id does resolve,
        // including the closed dispatch gate: the codes are distinct and both are conflicts.
        when(service.extendDeadline("sub-spent", 1, 60, REASON))
                .thenThrow(new ContactTransitionConflictException("sub-spent",
                        ContactStatus.FAILED, 1, 3,
                        "has exhausted its 1 deadline extensions"));
        when(service.extendDeadline("sub-gated", 1, 60, REASON))
                .thenThrow(ContactDispatchSuspendedException
                        .suspended(Instant.parse("2026-01-01T00:00:30Z")));
        mockMvc.perform(post(BASE + "/sub-spent/deadline/extend")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"attempt\": 1, \"extensionSeconds\": 60, \"reason\": \""
                                + REASON + "\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("CONTACT_TRANSITION_CONFLICT"));
        mockMvc.perform(post(BASE + "/sub-gated/deadline/extend")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"attempt\": 1, \"extensionSeconds\": 60, \"reason\": \""
                                + REASON + "\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("CONTACT_DISPATCH_SUSPENDED"));
        verify(service, never()).extendDeadline(eq("sub-1"), eq(0), anyInt(), anyString());
        verify(service, never()).extendDeadline(eq("sub-1"), eq(1), eq(0), anyString());
        verify(service, never()).extendDeadline(eq("sub-1"), eq(1), eq(3601), anyString());
    }
}
