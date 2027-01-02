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
import org.springframework.http.MediaType;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * MockMvc surface for {@link ContactController} (DOD-05): every route answers in the standard
 * {@code ApiResponse} envelope, and the four error codes the browser form machine declares
 * ({@code CONTACT_TRANSITION_CONFLICT} / {@code CONTACT_IDEMPOTENCY_CONFLICT} /
 * {@code CONTACT_QUEUE_FULL} / {@code CONTACT_SUBMISSION_NOT_FOUND}) reach the body.
 */
@WebMvcTest(ContactController.class)
@Import(GlobalExceptionHandler.class)
@EnableConfigurationProperties(RateLimitProperties.class)
class ContactControllerTest {

    private static final String BASE = "/api/v1/utils/contact/submissions";

    private static final String VALID_BODY = """
            {"name": "Ada Lovelace", "email": "ada@example.com",
             "message": "Saturday in June - is the venue step-free?"}""";

    @Autowired
    private MockMvc mockMvc;

    @MockBean
    private ContactSubmissionService service;

    private static ContactSubmissionResponse snapshot(String id, ContactStatus status, int attempt,
            Instant now) {
        return new ContactSubmissionResponse(id, status, "Ada Lovelace", "ada@example.com",
                "Saturday in June - is the venue step-free?", null, attempt, 3,
                new ContactAttempt(attempt, status, now,
                        status == ContactStatus.DELIVERED || status == ContactStatus.FAILED
                                ? now : null,
                        status == ContactStatus.FAILED
                                ? ContactSubmissionService.CONTACT_DISPATCH_FAILED : null,
                        null, null, null, null));
    }

    @Test
    @DisplayName("POST accepts a valid payload with 202 and a QUEUED snapshot in the envelope")
    void shouldReturn202WithQueuedSnapshot() throws Exception {
        when(service.submit(any(ContactSubmissionRequest.class), anyString())).thenReturn(
                snapshot("sub-1", ContactStatus.QUEUED, 1, Instant.now()));

        mockMvc.perform(post(BASE).contentType(MediaType.APPLICATION_JSON).content(VALID_BODY))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.id").value("sub-1"))
                .andExpect(jsonPath("$.data.status").value("QUEUED"))
                .andExpect(jsonPath("$.data.attempt").value(1));
    }

    @Test
    @DisplayName("POST answers 400 VALIDATION_ERROR for an invalid or oversize payload")
    void shouldReturn400ForInvalidPayload() throws Exception {
        // Missing name.
        mockMvc.perform(post(BASE).contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\": \"ada@example.com\", \"message\": \"hi\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details").isArray());

        // An email longer than the 254-character limit the form machine declares.
        String longLocalPart = "a".repeat(253);
        String oversizeEmail = longLocalPart + "@example.com";
        mockMvc.perform(post(BASE).contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\": \"Ada\", \"email\": \"" + oversizeEmail
                        + "\", \"message\": \"hi\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));
    }

    @Test
    @DisplayName("POST accepts a valid deadlineSeconds and projects the frozen deadlineAt (REQ-01/REQ-04)")
    void shouldAcceptDeadlineSecondsAndProjectDeadlineAt() throws Exception {
        Instant admitted = Instant.parse("2026-01-01T00:00:00Z");
        when(service.submit(any(ContactSubmissionRequest.class), anyString())).thenReturn(
                new ContactSubmissionResponse("sub-dl", ContactStatus.QUEUED, "Ada Lovelace",
                        "ada@example.com", "Saturday in June - is the venue step-free?", null, 1,
                        3, new ContactAttempt(1, ContactStatus.QUEUED, admitted, null, null, null,
                                null, null, null),
                        admitted.plusSeconds(120)));

        mockMvc.perform(post(BASE).contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\": \"Ada Lovelace\", \"email\": \"ada@example.com\", "
                        + "\"message\": \"Saturday in June - is the venue step-free?\", "
                        + "\"deadlineSeconds\": 120}"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.deadlineAt").value("2026-01-01T00:02:00Z"));

        // The bound reached the service unchanged; an unbounded snapshot omits the field.
        verify(service).submit(eq(new ContactSubmissionRequest("Ada Lovelace", "ada@example.com",
                "Saturday in June - is the venue step-free?", null, 120)), anyString());

        when(service.submit(any(ContactSubmissionRequest.class), anyString())).thenReturn(
                snapshot("sub-nobound", ContactStatus.QUEUED, 1, admitted));
        mockMvc.perform(post(BASE).contentType(MediaType.APPLICATION_JSON).content(VALID_BODY))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.deadlineAt").doesNotExist());
    }

    @Test
    @DisplayName("POST answers 400 VALIDATION_ERROR for a missing-in-range deadlineSeconds (REQ-01)")
    void shouldReturn400ForOutOfRangeDeadline() throws Exception {
        for (String deadline : new String[] {"0", "-1", "3601"}) {
            mockMvc.perform(post(BASE).contentType(MediaType.APPLICATION_JSON)
                    .content("{\"name\": \"Ada\", \"email\": \"ada@example.com\", "
                            + "\"message\": \"hi\", \"deadlineSeconds\": " + deadline + "}"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.success").value(false))
                    .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                    .andExpect(jsonPath("$.details").isArray());
        }
        // A malformed (non-numeric) bound is an unreadable body, i.e. the existing BAD_REQUEST
        // envelope — never a 500.
        mockMvc.perform(post(BASE).contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\": \"Ada\", \"email\": \"ada@example.com\", "
                        + "\"message\": \"hi\", \"deadlineSeconds\": \"soon\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"));
        verify(service, never()).submit(any(ContactSubmissionRequest.class), anyString());
    }

    @Test
    @DisplayName("POST answers 409 CONTACT_IDEMPOTENCY_CONFLICT for a reused key with a different payload")
    void shouldReturn409ForIdempotencyConflict() throws Exception {
        when(service.submit(any(ContactSubmissionRequest.class), anyString())).thenThrow(
                new ContactIdempotencyConflictException("conflict-key", "sub-original"));

        mockMvc.perform(post(BASE).contentType(MediaType.APPLICATION_JSON)
                .content(VALID_BODY + ", \"idempotencyKey\": \"conflict-key\""))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("CONTACT_IDEMPOTENCY_CONFLICT"))
                .andExpect(jsonPath("$.details.idempotencyKey").value("conflict-key"))
                .andExpect(jsonPath("$.details.existingSubmissionId").value("sub-original"));
    }

    @Test
    @DisplayName("POST answers 429 CONTACT_QUEUE_FULL when the dispatch pool cannot reserve a slot")
    void shouldReturn429WhenQueueFull() throws Exception {
        when(service.submit(any(ContactSubmissionRequest.class), anyString()))
                .thenThrow(new ContactQueueFullException());

        mockMvc.perform(post(BASE).contentType(MediaType.APPLICATION_JSON).content(VALID_BODY))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("CONTACT_QUEUE_FULL"));
    }

    /**
     * REQ-01 / REQ-02 / REQ-05 (DOD-04): the new {@link ContactQuotaExceededException} reaches the
     * body as 429 {@code CONTACT_QUOTA_EXCEEDED} carrying only the bounded {@code limit} /
     * {@code activeSubmissions} integers, and the very next caller - a different client the mock
     * accepts - still gets its 202, i.e. one client at quota never blocks the endpoint.
     */
    @Test
    @DisplayName("POST answers 429 CONTACT_QUOTA_EXCEEDED with bounded counts, then 202 for the next client")
    void shouldReturn429WhenClientQuotaExceeded() throws Exception {
        when(service.submit(any(ContactSubmissionRequest.class), anyString()))
                .thenThrow(new ContactQuotaExceededException(1, 1))
                .thenReturn(snapshot("sub-2", ContactStatus.QUEUED, 1, Instant.now()));

        mockMvc.perform(post(BASE).contentType(MediaType.APPLICATION_JSON).content(VALID_BODY))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("CONTACT_QUOTA_EXCEEDED"))
                .andExpect(jsonPath("$.details.limit").value(1))
                .andExpect(jsonPath("$.details.activeSubmissions").value(1))
                .andExpect(jsonPath("$.details.id").doesNotExist());

        mockMvc.perform(post(BASE).contentType(MediaType.APPLICATION_JSON).content(VALID_BODY))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.id").value("sub-2"))
                .andExpect(jsonPath("$.data.status").value("QUEUED"));

        // REQ-01: the controller always resolves the caller key and passes it to the service.
        verify(service, times(2)).submit(any(ContactSubmissionRequest.class), anyString());
    }

    @Test
    @DisplayName("GET {id} returns the terminal snapshot with 200 in the envelope")
    void shouldReturn200ForSubmissionSnapshot() throws Exception {
        when(service.get("sub-1")).thenReturn(
                snapshot("sub-1", ContactStatus.DELIVERED, 1, Instant.now()));

        mockMvc.perform(get(BASE + "/{id}", "sub-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.id").value("sub-1"))
                .andExpect(jsonPath("$.data.status").value("DELIVERED"));
    }

    @Test
    @DisplayName("GET {id} answers 404 CONTACT_SUBMISSION_NOT_FOUND for an unknown id")
    void shouldReturn404ForUnknownSubmission() throws Exception {
        when(service.get("unknown")).thenThrow(new ContactSubmissionNotFoundException("unknown"));

        mockMvc.perform(get(BASE + "/{id}", "unknown"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("CONTACT_SUBMISSION_NOT_FOUND"));
    }

    @Test
    @DisplayName("GET lists submissions newest first with an optional limit")
    void shouldListSubmissionsNewestFirst() throws Exception {
        Instant now = Instant.now();
        when(service.list(isNull())).thenReturn(List.of(
                snapshot("newer", ContactStatus.DELIVERED, 1, now),
                snapshot("older", ContactStatus.FAILED, 2, now)));

        mockMvc.perform(get(BASE))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data[0].id").value("newer"))
                .andExpect(jsonPath("$.data[1].id").value("older"));
    }

    /**
     * DOD-03 / REQ-04 / REQ-05 / DOD-15: the new operator route answers 200 with the aggregate
     * projection under the standard envelope, carries counts only (no {@code data.id} / {@code name} /
     * {@code email} / {@code message} key), and polling it dispatches no mutating service call at all -
     * so the submission registry and the CONTACT_SUBMIT journal cannot be touched by the read.
     */
    @Test
    @DisplayName("GET " + BASE + "/quarantine-status projects the redrive budget and mutates nothing")
    void quarantineStatusReportsAggregateWithoutMutatingCalls() throws Exception {
        when(service.quarantineStatus())
                .thenReturn(new ContactQuarantineStatusResponse(3, 2, 1, 4, 2, 5, 20, 2, 2, 7, 0));

        mockMvc.perform(get(BASE + "/quarantine-status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.maxRedrives").value(3))
                .andExpect(jsonPath("$.data.deadLetteredCount").value(2))
                .andExpect(jsonPath("$.data.redriveExhaustedCount").value(1))
                .andExpect(jsonPath("$.data.pendingCount").value(4))
                .andExpect(jsonPath("$.data.pendingDispatchGate").value(2))
                .andExpect(jsonPath("$.data.retainedSubmissionCount").value(5))
                .andExpect(jsonPath("$.data.maxActiveSubmissionsPerClient").value(20))
                .andExpect(jsonPath("$.data.maxDispatchingPerClient").value(2))
                .andExpect(jsonPath("$.data.maxPendingSubmissionsPerClient").value(2))
                .andExpect(jsonPath("$.data.purgedCount").value(7))
                .andExpect(jsonPath("$.data.id").doesNotExist())
                .andExpect(jsonPath("$.data.status").doesNotExist())
                .andExpect(jsonPath("$.data.name").doesNotExist())
                .andExpect(jsonPath("$.data.email").doesNotExist())
                .andExpect(jsonPath("$.data.message").doesNotExist());

        verify(service, times(1)).quarantineStatus();
        verify(service, never()).submit(any(ContactSubmissionRequest.class), anyString());
        verify(service, never()).retry(anyString());
        verify(service, never()).redrive(anyString());
        verify(service, never()).cancel(anyString());
        verify(service, never()).list(any());
    }

    /**
     * DOD-04 / REQ-04: the literal mapping wins over {@code @GetMapping("/{id}")} even when the
     * service holds a row - a {@code {id}} capture would resolve {@code "quarantine-status"}, find no
     * such submission and answer 404 CONTACT_SUBMISSION_NOT_FOUND instead of the aggregate.
     */
    @Test
    @DisplayName("GET " + BASE + "/quarantine-status is not shadowed by the {id} route")
    void quarantineStatusIsNotShadowedBySubmissionIdRoute() throws Exception {
        when(service.get("quarantine-status"))
                .thenThrow(new ContactSubmissionNotFoundException("quarantine-status"));
        when(service.quarantineStatus())
                .thenReturn(new ContactQuarantineStatusResponse(3, 2, 1, 4, 2, 5, 20, 2, 2, 7, 0));

        mockMvc.perform(get(BASE + "/quarantine-status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.error").doesNotExist())
                .andExpect(jsonPath("$.data.maxRedrives").value(3))
                .andExpect(jsonPath("$.data.deadLetteredCount").value(2));

        verify(service, never()).get(anyString());
    }

    /**
     * DOD-06 / REQ-01: the projection carries the effective
     * {@code utiltools.contact.max-dispatching-per-client} cap as {@code maxDispatchingPerClient}
     * - {@code 0}, the disabled default, as well as a configured value - and widens no other
     * surface: the {@code data} object is exactly the eleven aggregate components, every value is an
     * integer count, and no client key, submission id or payload field reaches the JSON body.
     */
    @Test
    @DisplayName("GET " + BASE + "/quarantine-status carries maxDispatchingPerClient and no client key")
    void quarantineStatusCarriesMaxDispatchingPerClientWithoutClientKeys() throws Exception {
        for (int cap : new int[] {0, 2}) {
            when(service.quarantineStatus()).thenReturn(
                    new ContactQuarantineStatusResponse(3, 2, 1, 4, 2, 5, 20, cap, 0, 7, 0));

            String body = mockMvc.perform(get(BASE + "/quarantine-status"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.maxDispatchingPerClient").value(cap))
                    .andExpect(jsonPath("$.data.maxActiveSubmissionsPerClient").value(20))
                    .andReturn().getResponse().getContentAsString();

            JsonNode data = new ObjectMapper().readTree(body).get("data");
            List<String> names = new ArrayList<>();
            data.fieldNames().forEachRemaining(names::add);
            assertThat(names).containsExactlyInAnyOrder(
                    "maxRedrives", "deadLetteredCount", "redriveExhaustedCount", "pendingCount",
                    "pendingDispatchGate", "retainedSubmissionCount", "maxActiveSubmissionsPerClient",
                    "maxDispatchingPerClient", "maxPendingSubmissionsPerClient", "purgedCount",
                    "maxPauseSeconds");
            data.forEach(value -> assertThat(value.isInt()).isTrue());
        }
    }

    @Test
    @DisplayName("POST {id}/retry returns the re-queued attempt+1 snapshot with 200")
    void shouldReturn200ForRetry() throws Exception {
        when(service.retry("sub-1")).thenReturn(
                snapshot("sub-1", ContactStatus.QUEUED, 2, Instant.now()));

        mockMvc.perform(post(BASE + "/{id}/retry", "sub-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.id").value("sub-1"))
                .andExpect(jsonPath("$.data.attempt").value(2));
    }

    @Test
    @DisplayName("POST {id}/retry answers 409 CONTACT_TRANSITION_CONFLICT for an illegal transition")
    void shouldReturn409ForIllegalTransition() throws Exception {
        when(service.retry("sub-1")).thenThrow(new ContactTransitionConflictException("sub-1",
                ContactStatus.DELIVERED, 1, 3, "may not leave terminal state DELIVERED"));

        mockMvc.perform(post(BASE + "/{id}/retry", "sub-1"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("CONTACT_TRANSITION_CONFLICT"))
                .andExpect(jsonPath("$.details.submissionId").value("sub-1"))
                .andExpect(jsonPath("$.details.status").value("DELIVERED"))
                .andExpect(jsonPath("$.details.attempt").value(1));
    }

    @Test
    @DisplayName("POST {id}/retry answers 404 for an unknown id and 429 when the pool is saturated")
    void shouldReturn404And429ForRetryEdgeCases() throws Exception {
        when(service.retry(anyString())).thenAnswer(invocation -> {
            String id = invocation.getArgument(0);
            if ("unknown".equals(id)) {
                throw new ContactSubmissionNotFoundException(id);
            }
            throw new ContactQueueFullException();
        });

        mockMvc.perform(post(BASE + "/unknown/retry"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("CONTACT_SUBMISSION_NOT_FOUND"));

        mockMvc.perform(post(BASE + "/{id}/retry", "sub-1"))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.error").value("CONTACT_QUEUE_FULL"));
    }

    @Test
    @DisplayName("POST {id}/redrive returns 200 with the requeued attempt+1 snapshot (REQ-03/DOD-05)")
    void shouldReturn200ForRedrive() throws Exception {
        Instant now = Instant.now();
        when(service.redrive("sub-1")).thenReturn(new ContactSubmissionResponse("sub-1",
                ContactStatus.DISPATCHING, "Ada Lovelace", "ada@example.com",
                "Saturday in June - is the venue step-free?", null, 2, 2,
                new ContactAttempt(2, ContactStatus.DISPATCHING, now, null, null, "entry-2", now,
                        now.plusSeconds(30), null)));

        mockMvc.perform(post(BASE + "/{id}/redrive", "sub-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.id").value("sub-1"))
                .andExpect(jsonPath("$.data.status").value("DISPATCHING"))
                .andExpect(jsonPath("$.data.attempt").value(2))
                .andExpect(jsonPath("$.data.maxAttempts").value(2));
    }

    @Test
    @DisplayName("POST {id}/redrive answers 409 CONTACT_TRANSITION_CONFLICT when the row is not DEAD_LETTERED")
    void shouldReturn409ForIllegalRedrive() throws Exception {
        when(service.redrive("sub-1")).thenThrow(new ContactTransitionConflictException("sub-1",
                ContactStatus.FAILED, 1, 3, "may only be redriven while DEAD_LETTERED"));

        mockMvc.perform(post(BASE + "/{id}/redrive", "sub-1"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("CONTACT_TRANSITION_CONFLICT"))
                .andExpect(jsonPath("$.details.submissionId").value("sub-1"))
                .andExpect(jsonPath("$.details.status").value("FAILED"));
    }

    @Test
    @DisplayName("POST {id}/redrive answers 404 for an unknown id and 429 when the pool is saturated")
    void shouldReturn404And429ForRedriveEdgeCases() throws Exception {
        when(service.redrive(anyString())).thenAnswer(invocation -> {
            String id = invocation.getArgument(0);
            if ("unknown".equals(id)) {
                throw new ContactSubmissionNotFoundException(id);
            }
            throw new ContactQueueFullException();
        });

        mockMvc.perform(post(BASE + "/unknown/redrive"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("CONTACT_SUBMISSION_NOT_FOUND"));

        mockMvc.perform(post(BASE + "/{id}/redrive", "sub-1"))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.error").value("CONTACT_QUEUE_FULL"));
    }

    @Test
    @DisplayName("POST {id}/heartbeat returns 200 for a live attempt and 400 for a malformed generation (REQ-01/DOD-06)")
    void shouldHeartbeatLiveAttemptAndRejectMalformedGeneration() throws Exception {
        Instant now = Instant.now();
        when(service.heartbeat("sub-1", 2)).thenReturn(new ContactSubmissionResponse("sub-1",
                ContactStatus.DISPATCHING, "Ada Lovelace", "ada@example.com",
                "Saturday in June - is the venue step-free?", null, 2, 3,
                new ContactAttempt(2, ContactStatus.DISPATCHING, now.minusSeconds(10), null, null,
                        "entry-2", now, now.plusSeconds(30), null)));

        mockMvc.perform(post(BASE + "/{id}/heartbeat", "sub-1")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"attempt\":2}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.id").value("sub-1"))
                .andExpect(jsonPath("$.data.status").value("DISPATCHING"))
                .andExpect(jsonPath("$.data.attempt").value(2))
                .andExpect(jsonPath("$.data.currentAttempt.lastHeartbeatAt").exists())
                .andExpect(jsonPath("$.data.currentAttempt.executionLeaseExpiresAt").exists());

        verify(service, times(1)).heartbeat("sub-1", 2);

        // T-6: an absent, null or non-positive generation is a bean-validation failure, not a 409.
        mockMvc.perform(post(BASE + "/{id}/heartbeat", "sub-1")
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));

        mockMvc.perform(post(BASE + "/{id}/heartbeat", "sub-1")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"attempt\":0}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));

        // Only the one well-formed renewal reached the service: the malformed bodies were
        // rejected by bean validation before the route body ran.
        verify(service, times(1)).heartbeat(anyString(), anyInt());
    }

    @Test
    @DisplayName("POST {id}/heartbeat answers 404 for an unknown id and 409 for a stale or non-DISPATCHING generation (REQ-01/REQ-03)")
    void shouldRefuseUnknownIdAndStaleGenerationHeartbeat() throws Exception {
        when(service.heartbeat("unknown", 1))
                .thenThrow(new ContactSubmissionNotFoundException("unknown"));

        mockMvc.perform(post(BASE + "/{id}/heartbeat", "unknown")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"attempt\":1}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("CONTACT_SUBMISSION_NOT_FOUND"));

        when(service.heartbeat("sub-1", 1)).thenThrow(new ContactTransitionConflictException(
                "sub-1", ContactStatus.DELIVERED, 1, 3,
                "may only be heartbeated while DISPATCHING"));
        when(service.heartbeat("sub-2", 1)).thenThrow(new ContactTransitionConflictException(
                "sub-2", ContactStatus.DISPATCHING, 2, 3, "stale attempt generation"));
        when(service.heartbeat("sub-3", 2)).thenThrow(new ContactTransitionConflictException(
                "sub-3", ContactStatus.DISPATCHING, 2, 3, "execution lease expired"));

        mockMvc.perform(post(BASE + "/{id}/heartbeat", "sub-1")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"attempt\":1}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("CONTACT_TRANSITION_CONFLICT"))
                .andExpect(jsonPath("$.details.submissionId").value("sub-1"))
                .andExpect(jsonPath("$.details.status").value("DELIVERED"))
                .andExpect(jsonPath("$.details.reason").value("may only be heartbeated while DISPATCHING"));

        mockMvc.perform(post(BASE + "/{id}/heartbeat", "sub-2")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"attempt\":1}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("CONTACT_TRANSITION_CONFLICT"))
                .andExpect(jsonPath("$.details.attempt").value(2))
                .andExpect(jsonPath("$.details.reason").value("stale attempt generation"));

        mockMvc.perform(post(BASE + "/{id}/heartbeat", "sub-3")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"attempt\":2}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("CONTACT_TRANSITION_CONFLICT"))
                .andExpect(jsonPath("$.details.reason").value("execution lease expired"));
    }

    @Test
    @DisplayName("DELETE {id} returns 200 with the CANCELLED snapshot (or the idempotent repeat)")
    void shouldReturn200ForCancelSnapshot() throws Exception {
        when(service.cancel("sub-1")).thenReturn(
                snapshot("sub-1", ContactStatus.CANCELLED, 1, Instant.now()));

        mockMvc.perform(delete(BASE + "/{id}", "sub-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.id").value("sub-1"))
                .andExpect(jsonPath("$.data.status").value("CANCELLED"));
    }

    @Test
    @DisplayName("DELETE {id} answers 404 CONTACT_SUBMISSION_NOT_FOUND for an unknown id")
    void shouldReturn404ForUnknownCancel() throws Exception {
        when(service.cancel("unknown")).thenThrow(new ContactSubmissionNotFoundException("unknown"));

        mockMvc.perform(delete(BASE + "/{id}", "unknown"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("CONTACT_SUBMISSION_NOT_FOUND"));
    }

    @Test
    @DisplayName("DELETE {id} answers 409 CONTACT_TRANSITION_CONFLICT when the dispatch is in flight")
    void shouldReturn409ForInFlightCancel() throws Exception {
        when(service.cancel("sub-1")).thenThrow(new ContactTransitionConflictException("sub-1",
                ContactStatus.DISPATCHING, 1, 3, "dispatch in flight: cancellation refused"));

        mockMvc.perform(delete(BASE + "/{id}", "sub-1"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("CONTACT_TRANSITION_CONFLICT"))
                .andExpect(jsonPath("$.details.submissionId").value("sub-1"))
                .andExpect(jsonPath("$.details.status").value("DISPATCHING"))
                .andExpect(jsonPath("$.details.attempt").value(1));
    }

    @Test
    @DisplayName("POST {id}/purge returns 200 with the payload-free tombstone for a DEAD_LETTERED row")
    void purgeReturnsPurgedTombstoneForDeadLetteredRow() throws Exception {
        ContactPurgeRecord record = new ContactPurgeRecord("sub-1", 3, ContactStatus.DEAD_LETTERED,
                1, Instant.parse("2026-01-01T00:00:00Z"));
        when(service.purge("sub-1", 3)).thenReturn(record);

        mockMvc.perform(post(BASE + "/{id}/purge", "sub-1")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"attempt\": 3}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.submissionId").value("sub-1"))
                .andExpect(jsonPath("$.data.attempt").value(3))
                .andExpect(jsonPath("$.data.priorStatus").value("DEAD_LETTERED"))
                .andExpect(jsonPath("$.data.redrives").value(1))
                .andExpect(jsonPath("$.data.purgedAt").exists())
                .andExpect(jsonPath("$.data.name").doesNotExist())
                .andExpect(jsonPath("$.data.email").doesNotExist())
                .andExpect(jsonPath("$.data.message").doesNotExist())
                .andExpect(jsonPath("$.data.fingerprint").doesNotExist());

        verify(service, times(1)).purge("sub-1", 3);
    }

    
    @Test
    @DisplayName("POST {id}/purge answers 404 CONTACT_SUBMISSION_NOT_FOUND for an unknown id "
            + "and 400 VALIDATION_ERROR for a missing or non-positive attempt")
    void purgeUnknownIdIsNotFoundAndInvalidBodyIsValidationError() throws Exception {
        when(service.purge("gone", 1)).thenThrow(new ContactSubmissionNotFoundException("gone"));

        mockMvc.perform(post(BASE + "/{id}/purge", "gone")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"attempt\": 1}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("CONTACT_SUBMISSION_NOT_FOUND"));

        // Missing, null and non-positive generations are bean-validation failures, not 409s.
        mockMvc.perform(post(BASE + "/{id}/purge", "sub-1")
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));

        mockMvc.perform(post(BASE + "/{id}/purge", "sub-1")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"attempt\": null}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));

        mockMvc.perform(post(BASE + "/{id}/purge", "sub-1")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"attempt\": 0}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));

        verify(service, times(1)).purge("gone", 1);
        verify(service, never()).purge(eq("sub-1"), anyInt());
    }

    @Test
    @DisplayName("POST {id}/purge answers 409 CONTACT_TRANSITION_CONFLICT for a live row or a "
            + "stale generation")
    void shouldReturn409ForIllegalPurge() throws Exception {
        when(service.purge("live", 1)).thenThrow(new ContactTransitionConflictException("live",
                ContactStatus.QUEUED, 1, 3, "purge requires DEAD_LETTERED"));
        when(service.purge("stale", 1)).thenThrow(new ContactTransitionConflictException("stale",
                ContactStatus.DEAD_LETTERED, 2, 3, "stale attempt generation: expected 2"));

        mockMvc.perform(post(BASE + "/{id}/purge", "live")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"attempt\": 1}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("CONTACT_TRANSITION_CONFLICT"))
                .andExpect(jsonPath("$.details.submissionId").value("live"))
                .andExpect(jsonPath("$.details.status").value("QUEUED"));

        mockMvc.perform(post(BASE + "/{id}/purge", "stale")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"attempt\": 1}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("CONTACT_TRANSITION_CONFLICT"))
                .andExpect(jsonPath("$.details.attempt").value(2));
    }

    @Test
    @DisplayName("GET " + BASE + "/purges returns the read-only payload-free tombstone listing")
    void shouldReturnPurgeLog() throws Exception {
        when(service.purgeLog(5)).thenReturn(new ContactPurgeLogResponse(List.of(
                new ContactPurgeRecord("sub-2", 2, ContactStatus.DEAD_LETTERED, 0,
                        Instant.parse("2026-01-02T00:00:00Z")),
                new ContactPurgeRecord("sub-1", 3, ContactStatus.DEAD_LETTERED, 1,
                        Instant.parse("2026-01-01T00:00:00Z"))), 5, 200));

        mockMvc.perform(get(BASE + "/purges").param("limit", "5"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.limit").value(5))
                .andExpect(jsonPath("$.data.capacity").value(200))
                .andExpect(jsonPath("$.data.purges.length()").value(2))
                .andExpect(jsonPath("$.data.purges[0].submissionId").value("sub-2"))
                .andExpect(jsonPath("$.data.purges[0].purgedAt").exists())
                .andExpect(jsonPath("$.data.purges[0].name").doesNotExist())
                .andExpect(jsonPath("$.data.purges[0].email").doesNotExist())
                .andExpect(jsonPath("$.data.purges[0].message").doesNotExist())
                .andExpect(jsonPath("$.data.purges[0].fingerprint").doesNotExist());

        verify(service, times(1)).purgeLog(5);
        verify(service, never()).purge(anyString(), anyInt());
    }

    @Test
    @DisplayName("GET " + BASE + "/purges passes a null limit through so the service clamps it")
    void shouldReturnPurgeLogWithoutLimit() throws Exception {
        when(service.purgeLog(isNull()))
                .thenReturn(new ContactPurgeLogResponse(List.of(), 100, 200));

        mockMvc.perform(get(BASE + "/purges"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.purges.length()").value(0))
                .andExpect(jsonPath("$.data.limit").value(100));

        verify(service, times(1)).purgeLog(isNull());
    }

    @Test
    @DisplayName("a purged id answers 404 on fetch and the purge listing holds exactly one payload-free row")
    void purgeThenFetchIsNotFoundAndPurgesListsOneRow() throws Exception {
        ContactPurgeRecord record = new ContactPurgeRecord("sub-1", 3, ContactStatus.DEAD_LETTERED,
                1, Instant.parse("2026-01-01T00:00:00Z"));
        when(service.purge("sub-1", 3)).thenReturn(record);
        when(service.get("sub-1")).thenThrow(new ContactSubmissionNotFoundException("sub-1"));
        when(service.purgeLog(isNull())).thenReturn(new ContactPurgeLogResponse(
                List.of(record), 20, 200));

        mockMvc.perform(post(BASE + "/{id}/purge", "sub-1")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"attempt\":3}"))
                .andExpect(status().isOk());

        mockMvc.perform(get(BASE + "/{id}", "sub-1"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("CONTACT_SUBMISSION_NOT_FOUND"));

        mockMvc.perform(get(BASE + "/purges"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.purges.length()").value(1))
                .andExpect(jsonPath("$.data.purges[0].submissionId").value("sub-1"))
                .andExpect(jsonPath("$.data.purges[0].attempt").value(3))
                .andExpect(jsonPath("$.data.purges[0].purgedAt").value(record.purgedAt().toString()));

        verify(service, times(1)).purge("sub-1", 3);
        verify(service, times(1)).purgeLog(isNull());
    }

    @Test
    @DisplayName("a second purge of the same id answers 404 and writes no second tombstone")
    void secondPurgeIsNotFoundAndWritesNoTombstone() throws Exception {
        ContactPurgeRecord record = new ContactPurgeRecord("sub-1", 3, ContactStatus.DEAD_LETTERED,
                1, Instant.parse("2026-01-01T00:00:00Z"));
        when(service.purge("sub-1", 3)).thenReturn(record)
                .thenThrow(new ContactSubmissionNotFoundException("sub-1"));
        when(service.purgeLog(isNull())).thenReturn(new ContactPurgeLogResponse(
                List.of(record), 20, 200));

        mockMvc.perform(post(BASE + "/{id}/purge", "sub-1")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"attempt\":3}"))
                .andExpect(status().isOk());

        mockMvc.perform(post(BASE + "/{id}/purge", "sub-1")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"attempt\":3}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("CONTACT_SUBMISSION_NOT_FOUND"));

        // The listing still holds exactly the one tombstone written by the first purge.
        mockMvc.perform(get(BASE + "/purges"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.purges.length()").value(1));

        verify(service, times(2)).purge("sub-1", 3);
        verify(service, times(1)).purgeLog(isNull());
    }

    @Test
    @DisplayName("GET " + BASE + "/purges clamps its limit and repeated polling is a pure read")
    void purgesLimitIsClampedAndPollingIsReadOnly() throws Exception {
        when(service.purgeLog(0)).thenReturn(new ContactPurgeLogResponse(List.of(), 1, 200));
        when(service.purgeLog(9999)).thenReturn(new ContactPurgeLogResponse(List.of(),
                ContactSubmissionService.MAX_LIST_LIMIT, 200));

        mockMvc.perform(get(BASE + "/purges").param("limit", "0"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.limit").value(1))
                .andExpect(jsonPath("$.data.purges.length()").value(0));

        mockMvc.perform(get(BASE + "/purges").param("limit", "9999"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.limit").value(ContactSubmissionService.MAX_LIST_LIMIT))
                .andExpect(jsonPath("$.data.purges.length()").value(0));

        // Repeated polling with no limit returns the same bounded tombstone listing.
        when(service.purgeLog(isNull())).thenReturn(new ContactPurgeLogResponse(
                List.of(new ContactPurgeRecord("sub-1", 3, ContactStatus.DEAD_LETTERED, 1,
                        Instant.parse("2026-01-01T00:00:00Z"))), 20, 200));
        mockMvc.perform(get(BASE + "/purges"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.purges.length()").value(1));
        mockMvc.perform(get(BASE + "/purges"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.purges.length()").value(1));

        verify(service, times(2)).purgeLog(isNull());
        verify(service, never()).purge(anyString(), anyInt());
        verify(service, never()).get(anyString());
    }

    @Test
    @DisplayName("GET " + BASE + "/purges is not shadowed by the {id} route")
    void purgesIsNotShadowedBySubmissionIdRoute() throws Exception {
        when(service.purgeLog(isNull()))
                .thenReturn(new ContactPurgeLogResponse(List.of(), 100, 200));

        mockMvc.perform(get(BASE + "/purges"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));

        verify(service, never()).get(anyString());
    }

    /**
     * DOD-03 / REQ-01: the projection carries the effective
     * {@code utiltools.contact.max-pause-seconds} bound as {@code maxPauseSeconds} — {@code 0}, the
     * disabled default, as well as a configured value — and the read stays read-only: the only
     * service call is {@code quarantineStatus()}, so no row, counter, tombstone or
     * {@code CONTACT_SUBMIT} entry is created or closed and no pause expiry is triggered by it.
     */
    @Test
    @DisplayName("GET " + BASE + "/quarantine-status carries maxPauseSeconds and triggers no expiry")
    void quarantineStatusCarriesMaxPauseSecondsAndStaysReadOnly() throws Exception {
        for (int bound : new int[] {0, 45}) {
            when(service.quarantineStatus()).thenReturn(
                    new ContactQuarantineStatusResponse(3, 2, 1, 4, 2, 5, 20, 2, 2, 7, bound));

            mockMvc.perform(get(BASE + "/quarantine-status"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.maxPauseSeconds").value(bound))
                    .andExpect(jsonPath("$.data.purgedCount").value(7));
        }

        verify(service, times(2)).quarantineStatus();
        verify(service, never()).reapPass();
        verify(service, never()).pause(anyString(), anyInt(), anyString());
        verify(service, never()).resume(anyString(), anyInt());
        verify(service, never()).cancel(anyString());
        verify(service, never()).submit(any(ContactSubmissionRequest.class), anyString());
    }
}
