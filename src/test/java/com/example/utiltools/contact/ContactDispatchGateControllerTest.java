package com.example.utiltools.contact;

import com.example.utiltools.audit.model.JournalState;
import com.example.utiltools.audit.service.AuditJournalService;
import com.example.utiltools.common.GlobalExceptionHandler;
import com.example.utiltools.ratelimit.RateLimitProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.aop.support.AopUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.validation.annotation.Validated;
import org.springframework.validation.beanvalidation.MethodValidationInterceptor;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * MockMvc surface for the contact dispatch admission gate (REQ-01 / REQ-02 / REQ-05): the three
 * gate routes under {@code /api/v1/utils/contact/dispatch} plus the two new 409 codes as they
 * reach the {@code ApiResponse} envelope.
 *
 * <p>The {@link ContactSubmissionService} here is the real service behind a standalone MockMvc with
 * the real {@link ContactController}, {@link ContactDispatchGateController} and
 * {@link GlobalExceptionHandler}, so every refusal is proven on live state: no attempt, no journal
 * entry and no quota charge.</p>
 */
class ContactDispatchGateControllerTest {

    private static final String BASE = "/api/v1/utils/contact/dispatch";
    private static final String SUBMISSIONS = "/api/v1/utils/contact/submissions";

    private final MutableClock clock = new MutableClock();
    private final ObjectMapper objectMapper = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    private GateDispatcher dispatcher;
    private AuditJournalService journal;
    private ContactSubmissionService service;
    private ContactDispatchGateController gateController;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        dispatcher = new GateDispatcher();
        journal = new AuditJournalService(objectMapper, 5_000, 10_000_000, 60L);
        // One worker, 8 pool slots, 2 attempts, 3 redrives, 5 active rows per client.
        service = new ContactSubmissionService(dispatcher, 1, 8, 0L, 2, 30, 1000, 0, clock,
                1000, 8000, 1000, 3, 5);
        service.setAuditJournal(journal);
        // Spring Boot's MethodValidationPostProcessor proxies @Validated controllers, so a
        // malformed {suspensionId} path variable raises ConstraintViolationException; mirror that
        // proxy here so the 400 validation branch is proven on the route.
        ProxyFactory proxyFactory = new ProxyFactory(new ContactDispatchGateController(service));
        proxyFactory.setProxyTargetClass(true);
        proxyFactory.addAdvice(new MethodValidationInterceptor());
        gateController = (ContactDispatchGateController) proxyFactory.getProxy();
        mockMvc = MockMvcBuilders.standaloneSetup(
                        gateController,
                        new ContactController(service, new RateLimitProperties(
                                true, 1000, 60_000L, 30_000L, 1000, false)))
                .setControllerAdvice(new GlobalExceptionHandler())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(objectMapper))
                .build();
    }

    @AfterEach
    void tearDown() {
        dispatcher.release();
        service.shutdown();
    }

    /**
     * DOD-01 / REQ-01 / REQ-05: {@code GET} reports the live gate, {@code POST /suspend} closes it
     * and {@code POST /resume} reopens it, while a missing, blank, oversized or control-character
     * reason and a malformed token are {@code 400 VALIDATION_ERROR} and a duplicate suspend, a
     * stale token or a resume of a released gate are {@code 409 CONTACT_DISPATCH_GATE_CONFLICT} -
     * every refusal leaving the gate snapshot unchanged.
     */
    @Test
    @DisplayName("REQ-01/DOD-01: the three gate routes validate their bodies and refuse illegal transitions")
    void gateRoutesValidateBodiesAndRefuseIllegalTransitions() throws Exception {
        // -- A released gate reports suspended=false with no components.
        mockMvc.perform(get(BASE))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.suspended").value(false))
                .andExpect(jsonPath("$.data.suspensionId").doesNotExist())
                .andExpect(jsonPath("$.data.suspendedAt").doesNotExist())
                .andExpect(jsonPath("$.data.reason").doesNotExist());

        // -- 400 VALIDATION_ERROR: missing, blank, oversized and control-character reasons.
        for (String body : List.of(
                "{}",
                "{\"reason\":\"   \"}",
                "{\"reason\":\"" + "x".repeat(201) + "\"}",
                "{\"reason\":\"line\\nbreak\"}",
                "{\"reason\":\"tab\\there\"}")) {
            mockMvc.perform(post(BASE + "/suspend").contentType(MediaType.APPLICATION_JSON)
                            .content(body))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.success").value(false))
                    .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                    .andExpect(jsonPath("$.details").isArray());
        }
        // No refused validation closed the gate.
        assertThat(service.dispatchGate().suspended()).isFalse();

        // -- 400 VALIDATION_ERROR: a malformed resume token.
        for (String body : List.of("{}", "{\"suspensionId\":\"  \"}",
                "{\"suspensionId\":\"" + "t".repeat(65) + "\"}",
                "{\"suspensionId\":\"nul\\u0000byte\"}")) {
            mockMvc.perform(post(BASE + "/resume").contentType(MediaType.APPLICATION_JSON)
                            .content(body))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));
        }

        // -- 409 NOT_SUSPENDED: there is no gate to resume yet.
        mockMvc.perform(post(BASE + "/resume").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"suspensionId\":\"no-such-token\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("CONTACT_DISPATCH_GATE_CONFLICT"))
                .andExpect(jsonPath("$.details.kind").value("NOT_SUSPENDED"));
        assertThat(service.dispatchGate().suspended()).isFalse();

        // -- 200: the suspend closes the gate and hands out the release token.
        MvcResult suspended = mockMvc.perform(post(BASE + "/suspend")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"delivery seam failing\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.suspended").value(true))
                .andExpect(jsonPath("$.data.reason").value("delivery seam failing"))
                .andReturn();
        String token = jsonText(suspended, "suspensionId");
        String suspendedAt = jsonText(suspended, "suspendedAt");
        assertThat(token).isNotBlank();

        // GET reports exactly that snapshot; reading it mutates nothing.
        mockMvc.perform(get(BASE))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.suspended").value(true))
                .andExpect(jsonPath("$.data.suspensionId").value(token))
                .andExpect(jsonPath("$.data.suspendedAt").value(suspendedAt))
                .andExpect(jsonPath("$.data.reason").value("delivery seam failing"));

        // -- 409 ALREADY_SUSPENDED: a second suspend changes nothing.
        mockMvc.perform(post(BASE + "/suspend").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"second\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("CONTACT_DISPATCH_GATE_CONFLICT"))
                .andExpect(jsonPath("$.details.kind").value("ALREADY_SUSPENDED"))
                .andExpect(jsonPath("$.details.suspendedAt").value(suspendedAt));
        assertThat(service.dispatchGate()).isEqualTo(new ContactDispatchGateResponse(
                true, token, Instant.parse(suspendedAt), "delivery seam failing"));

        // -- 409 TOKEN_MISMATCH: a stale token leaves the active suspension in place.
        mockMvc.perform(post(BASE + "/resume").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"suspensionId\":\"stale-token\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("CONTACT_DISPATCH_GATE_CONFLICT"))
                .andExpect(jsonPath("$.details.kind").value("TOKEN_MISMATCH"))
                .andExpect(jsonPath("$.details.suspendedAt").value(suspendedAt));
        assertThat(service.dispatchGate()).isEqualTo(new ContactDispatchGateResponse(
                true, token, Instant.parse(suspendedAt), "delivery seam failing"));

        // -- 200: the exact active token reopens the gate and echoes the released interval.
        mockMvc.perform(post(BASE + "/resume").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"suspensionId\":\"" + token + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.suspended").value(false))
                .andExpect(jsonPath("$.data.suspendedAt").value(suspendedAt));

        // GET after the resume: released, token dropped.
        mockMvc.perform(get(BASE))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.suspended").value(false))
                .andExpect(jsonPath("$.data.suspensionId").doesNotExist())
                .andExpect(jsonPath("$.data.suspendedAt").doesNotExist())
                .andExpect(jsonPath("$.data.reason").doesNotExist());

        // -- 409 NOT_SUSPENDED: the released token can never be replayed.
        mockMvc.perform(post(BASE + "/resume").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"suspensionId\":\"" + token + "\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("CONTACT_DISPATCH_GATE_CONFLICT"))
                .andExpect(jsonPath("$.details.kind").value("NOT_SUSPENDED"));
        assertThat(service.dispatchGate()).isEqualTo(
                new ContactDispatchGateResponse(false, null, null, null));

        // The gate is in-memory state: no gate move wrote an audit journal row (INV-G2).
        assertThat(journal.size()).isZero();
    }

    /**
     * DOD-02 / REQ-02: with the gate active a new submit, a retry and a redrive all answer {@code
     * 409 CONTACT_DISPATCH_SUSPENDED} and create no attempt, no journal entry and no quota usage,
     * while a same-key same-payload submit still replays the existing snapshot and an
     * already-{@code DISPATCHING} attempt still completes.
     */
    @Test
    @DisplayName("REQ-02/DOD-02: the suspended gate refuses submit, retry and redrive but lets a replay and an in-flight attempt through")
    void suspendedGateRefusesAdmissionsAndLetsReplayAndInFlightThrough() throws Exception {
        dispatcher.failFirstNCalls.set(3);

        // Row A: FAILED on attempt 1 of 2, so a manual retry is legal.
        MvcResult submittedA = submit("k-a", "retryable row");
        String idA = jsonText(submittedA, "id");
        assertThat(awaitStatus(idA, ContactStatus.FAILED).attempt()).isEqualTo(1);

        // Row B: attempt 1 fails, the retry spends attempt 2 -> DEAD_LETTERED, so redrive is legal.
        String idB = jsonText(submit("k-b", "quarantined row"), "id");
        assertThat(awaitStatus(idB, ContactStatus.FAILED).attempt()).isEqualTo(1);
        mockMvc.perform(post(SUBMISSIONS + "/" + idB + "/retry"))
                .andExpect(status().isOk());
        ContactSubmissionResponse quarantined = awaitStatus(idB, ContactStatus.DEAD_LETTERED);
        assertThat(quarantined.attempt()).isEqualTo(2);
        assertThat(quarantined.maxAttempts()).isEqualTo(2);
        ContactSubmissionResponse quarantinedBefore = service.get(idB);

        // Row C: admitted and DISPATCHING, held mid-flight across the suspend.
        dispatcher.hold = true;
        String idC = jsonText(submit("k-c", "in flight row"), "id");
        awaitCondition(() -> dispatcher.dispatchOrder().contains(idC + "@1"));

        int journalRowsBefore = journal.size();
        assertThat(journalRowsBefore).isEqualTo(4); // A1, B1, B2, C1
        assertThat(activeRows()).isEqualTo(1);

        // -- The operator closes the gate.
        MvcResult suspended = mockMvc.perform(post(BASE + "/suspend")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"delivery seam failing\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String suspendedAt = jsonText(suspended, "suspendedAt");

        // 1. A new submission is refused: no row, no attempt, no journal entry, no quota charge.
        mockMvc.perform(post(SUBMISSIONS).contentType(MediaType.APPLICATION_JSON)
                        .content(body("k-new", "refused row")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("CONTACT_DISPATCH_SUSPENDED"))
                .andExpect(jsonPath("$.details.suspendedAt").value(suspendedAt));

        // 2. A manual retry of the FAILED row is refused.
        mockMvc.perform(post(SUBMISSIONS + "/" + idA + "/retry"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("CONTACT_DISPATCH_SUSPENDED"))
                .andExpect(jsonPath("$.details.suspendedAt").value(suspendedAt));

        // 3. A redrive of the quarantined row is refused.
        mockMvc.perform(post(SUBMISSIONS + "/" + idB + "/redrive"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("CONTACT_DISPATCH_SUSPENDED"))
                .andExpect(jsonPath("$.details.suspendedAt").value(suspendedAt));

        // Nothing was created and nothing moved: three rows, one open attempt, quota only for C.
        assertThat(submissionRegistry()).hasSize(3);
        assertThat(idempotencyIndex()).containsOnlyKeys("k-a", "k-b", "k-c");
        assertThat(journal.size()).isEqualTo(journalRowsBefore);
        assertThat(journal.list(10, JournalState.PENDING)).hasSize(1);
        assertThat((Object) readField(service, "pendingAttempts")).isEqualTo(1);
        assertThat(activeRows()).isEqualTo(1);
        ContactSubmissionResponse failedA = service.get(idA);
        assertThat(failedA.status()).isEqualTo(ContactStatus.FAILED);
        assertThat(failedA.attempt()).isEqualTo(1);
        assertThat(failedA.maxAttempts()).isEqualTo(2);
        ContactSubmissionResponse stillQuarantined = service.get(idB);
        assertThat(stillQuarantined.status()).isEqualTo(ContactStatus.DEAD_LETTERED);
        assertThat(stillQuarantined.attempt()).isEqualTo(2);
        assertThat(stillQuarantined.maxAttempts()).isEqualTo(2);
        assertThat(stillQuarantined).isEqualTo(quarantinedBefore);

        // 4. A same-key same-payload submit still replays the existing snapshot.
        mockMvc.perform(post(SUBMISSIONS).contentType(MediaType.APPLICATION_JSON)
                        .content(body("k-a", "retryable row")))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.id").value(idA))
                .andExpect(jsonPath("$.data.status").value("FAILED"))
                .andExpect(jsonPath("$.data.attempt").value(1));
        assertThat(submissionRegistry()).hasSize(3);
        assertThat(journal.size()).isEqualTo(journalRowsBefore);
        assertThat((Object) readField(service, "pendingAttempts")).isEqualTo(1);

        // 5. The already-DISPATCHING attempt still completes while the gate is closed.
        dispatcher.hold = false;
        dispatcher.release();
        ContactSubmissionResponse delivered = awaitStatus(idC, ContactStatus.DELIVERED);
        assertThat(delivered.attempt()).isEqualTo(1);
        assertThat(service.dispatchGate().suspended()).isTrue();
        assertThat((Object) readField(service, "pendingAttempts")).isEqualTo(0);
        assertThat(activeRows()).isZero();

        // 6. Resume, and the previously refused retry is admitted as attempt+1 and delivers.
        String token = jsonText(suspended, "suspensionId");
        mockMvc.perform(post(BASE + "/resume").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"suspensionId\":\"" + token + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.suspended").value(false));
        mockMvc.perform(post(SUBMISSIONS + "/" + idA + "/retry"))
                .andExpect(status().isOk());
        ContactSubmissionResponse retried = awaitStatus(idA, ContactStatus.DELIVERED);
        assertThat(retried.attempt()).isEqualTo(2);
        assertThat(journal.size()).isEqualTo(journalRowsBefore + 1);
        assertThat(journal.list(10, JournalState.SUCCEEDED)).hasSize(2);
    }

    /**
     * DOD-03 / REQ-01 / REQ-05: the {@code CONTACT_DISPATCH_SUSPENDED} body carries
     * {@code details.suspendedAt} only - never the release token and never the operator reason -
     * and {@code CONTACT_DISPATCH_GATE_CONFLICT} carries {@code details.kind} plus
     * {@code suspendedAt}.
     */
    @Test
    @DisplayName("REQ-01/DOD-03: the 409 bodies carry bounded details only, never the token or the reason")
    void conflictBodiesCarryBoundedDetailsOnly() throws Exception {
        MvcResult suspended = mockMvc.perform(post(BASE + "/suspend")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"internal incident 4711 at the delivery seam\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String token = jsonText(suspended, "suspensionId");
        String suspendedAt = jsonText(suspended, "suspendedAt");

        // CONTACT_DISPATCH_SUSPENDED: exactly one detail, suspendedAt.
        MvcResult refused = mockMvc.perform(post(SUBMISSIONS)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body("k-blocked", "blocked row")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("CONTACT_DISPATCH_SUSPENDED"))
                .andExpect(jsonPath("$.details.suspendedAt").value(suspendedAt))
                .andExpect(jsonPath("$.details.suspensionId").doesNotExist())
                .andExpect(jsonPath("$.details.reason").doesNotExist())
                .andExpect(jsonPath("$.details.id").doesNotExist())
                .andReturn();
        String refusedBody = refused.getResponse().getContentAsString();
        assertThat(refusedBody).doesNotContain(token);
        assertThat(refusedBody).doesNotContain("internal incident 4711");
        assertThat(jsonDetails(refused).keySet()).containsExactly("suspendedAt");

        // CONTACT_DISPATCH_GATE_CONFLICT (ALREADY_SUSPENDED): kind + suspendedAt.
        MvcResult duplicate = mockMvc.perform(post(BASE + "/suspend")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"second\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("CONTACT_DISPATCH_GATE_CONFLICT"))
                .andExpect(jsonPath("$.details.kind").value("ALREADY_SUSPENDED"))
                .andExpect(jsonPath("$.details.suspendedAt").value(suspendedAt))
                .andReturn();
        assertThat(jsonDetails(duplicate).keySet())
                .containsExactlyInAnyOrder("kind", "suspendedAt");
        assertThat(duplicate.getResponse().getContentAsString()).doesNotContain(token);

        // CONTACT_DISPATCH_GATE_CONFLICT (TOKEN_MISMATCH): kind + suspendedAt, still bounded.
        MvcResult mismatch = mockMvc.perform(post(BASE + "/resume")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"suspensionId\":\"wrong-token\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("CONTACT_DISPATCH_GATE_CONFLICT"))
                .andExpect(jsonPath("$.details.kind").value("TOKEN_MISMATCH"))
                .andExpect(jsonPath("$.details.suspendedAt").value(suspendedAt))
                .andReturn();
        assertThat(jsonDetails(mismatch).keySet())
                .containsExactlyInAnyOrder("kind", "suspendedAt");
        assertThat(mismatch.getResponse().getContentAsString()).doesNotContain(token);

        // CONTACT_DISPATCH_GATE_CONFLICT (NOT_SUSPENDED): kind only, no gate instant to leak.
        mockMvc.perform(post(BASE + "/resume").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"suspensionId\":\"" + token + "\"}"))
                .andExpect(status().isOk());
        MvcResult released = mockMvc.perform(post(BASE + "/resume")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"suspensionId\":\"" + token + "\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("CONTACT_DISPATCH_GATE_CONFLICT"))
                .andExpect(jsonPath("$.details.kind").value("NOT_SUSPENDED"))
                .andReturn();
        assertThat(jsonDetails(released).keySet()).contains("kind");
        assertThat(released.getResponse().getContentAsString()).doesNotContain(token);
    }

    /**
     * DOD-01 / REQ-01: the three per-client routes are published with validated request records
     * and OpenAPI metadata, and every response and conflict detail stays payload-free - no
     * component carries the normalized client key the selector submission resolves to.
     */
    @Test
    @DisplayName("REQ-01/DOD-01: the per-client gate routes expose validated records, OpenAPI metadata and leak no client key")
    void clientGateRoutesExposeValidatedRecordsAndLeakNoClientKey() throws Exception {
        String clientKey = "10.7.0.1";
        String idA = jsonText(submitFrom(clientKey, "k-a", "noisy client row"), "id");
        assertThat(awaitStatus(idA, ContactStatus.DELIVERED).attempt()).isEqualTo(1);

        // -- GET /clients with no per-client gate: an empty list, mutating nothing.
        mockMvc.perform(get(BASE + "/clients"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data").isEmpty());

        // -- 200: POST /clients opens one gate addressed only by the selector submission id.
        MvcResult opened = mockMvc.perform(post(BASE + "/clients")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"submissionId\":\"" + idA + "\",\"reason\":\"noisy client\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.suspended").value(true))
                .andExpect(jsonPath("$.data.submissionId").value(idA))
                .andExpect(jsonPath("$.data.reason").value("noisy client"))
                .andReturn();
        String token = jsonText(opened, "suspensionId");
        String suspendedAt = jsonText(opened, "suspendedAt");
        assertThat(token).isNotBlank();
        assertThat(suspendedAt).isNotBlank();
        assertThat(jsonData(opened).keySet())
                .containsExactlyInAnyOrder("suspended", "suspensionId", "submissionId",
                        "suspendedAt", "reason");
        assertThat(opened.getResponse().getContentAsString()).doesNotContain(clientKey);

        // -- 200: GET /clients lists exactly that gate, still without the client key.
        MvcResult listed = mockMvc.perform(get(BASE + "/clients"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].suspended").value(true))
                .andExpect(jsonPath("$.data[0].suspensionId").value(token))
                .andExpect(jsonPath("$.data[0].submissionId").value(idA))
                .andExpect(jsonPath("$.data[0].suspendedAt").value(suspendedAt))
                .andExpect(jsonPath("$.data[0].reason").value("noisy client"))
                .andReturn();
        assertThat(listed.getResponse().getContentAsString())
                .doesNotContain(clientKey)
                .doesNotContain("clientKey");

        // -- 409 ALREADY_SUSPENDED: kind + suspendedAt only, and still no client key.
        MvcResult duplicate = mockMvc.perform(post(BASE + "/clients")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"submissionId\":\"" + idA + "\",\"reason\":\"second\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("CONTACT_DISPATCH_GATE_CONFLICT"))
                .andExpect(jsonPath("$.details.kind").value("ALREADY_SUSPENDED"))
                .andExpect(jsonPath("$.details.suspendedAt").value(suspendedAt))
                .andReturn();
        assertThat(jsonDetails(duplicate).keySet())
                .containsExactlyInAnyOrder("kind", "suspendedAt");
        assertThat(duplicate.getResponse().getContentAsString()).doesNotContain(clientKey);

        // -- 409 TOKEN_MISMATCH: the stale token discloses nothing either.
        MvcResult mismatch = mockMvc.perform(post(BASE + "/clients/stale-token/resume"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("CONTACT_DISPATCH_GATE_CONFLICT"))
                .andExpect(jsonPath("$.details.kind").value("TOKEN_MISMATCH"))
                .andReturn();
        assertThat(jsonDetails(mismatch).keySet())
                .containsExactlyInAnyOrder("kind", "suspendedAt");
        assertThat(mismatch.getResponse().getContentAsString()).doesNotContain(clientKey);

        // -- 200: the exact live token retires the gate; the echo is key-free as well.
        MvcResult resumed = mockMvc.perform(post(BASE + "/clients/" + token + "/resume"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.suspended").value(false))
                .andExpect(jsonPath("$.data.submissionId").value(idA))
                .andExpect(jsonPath("$.data.suspendedAt").value(suspendedAt))
                .andReturn();
        assertThat(jsonData(resumed).keySet())
                .containsExactlyInAnyOrder("suspended", "suspensionId", "submissionId",
                        "suspendedAt", "reason");
        assertThat(resumed.getResponse().getContentAsString()).doesNotContain(clientKey);
        mockMvc.perform(get(BASE + "/clients"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").isEmpty());

        // -- 409 NOT_SUSPENDED: nothing live left to resume, detail is kind only.
        MvcResult released = mockMvc.perform(post(BASE + "/clients/" + token + "/resume"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("CONTACT_DISPATCH_GATE_CONFLICT"))
                .andExpect(jsonPath("$.details.kind").value("NOT_SUSPENDED"))
                .andReturn();
        assertThat(released.getResponse().getContentAsString())
                .doesNotContain(clientKey)
                .doesNotContain(token);

        // -- DOD-01 metadata: @Validated controller, OpenAPI annotations on all three routes and
        //    a fully constrained selector/reason request record.
        Class<?> controllerType = AopUtils.getTargetClass(gateController);
        assertThat(controllerType).isEqualTo(ContactDispatchGateController.class);
        assertThat(controllerType.isAnnotationPresent(Validated.class)).isTrue();
        assertThat(controllerType.getAnnotation(Tag.class)).isNotNull();
        Method suspendClient = controllerType.getMethod("suspendClient",
                ContactClientDispatchSuspendRequest.class);
        Method listClients = controllerType.getMethod("clientGates");
        Method resumeClient = controllerType.getMethod("resumeClient", String.class);
        for (Method route : List.of(suspendClient, listClients, resumeClient)) {
            assertThat(route.getAnnotation(Operation.class)).isNotNull();
            assertThat(route.getAnnotation(ApiResponses.class).value()).isNotEmpty();
        }
        assertThat(suspendClient.getAnnotation(ApiResponses.class).value())
                .extracting(io.swagger.v3.oas.annotations.responses.ApiResponse::responseCode)
                .contains("200", "400", "404", "409");
        for (String component : List.of("submissionId", "reason")) {
            Field field = ContactClientDispatchSuspendRequest.class.getDeclaredField(component);
            assertThat(field.getAnnotation(NotBlank.class)).isNotNull();
            assertThat(field.getAnnotation(Size.class)).isNotNull();
            assertThat(field.getAnnotation(Pattern.class)).isNotNull();
        }

        // The gate moves are in-memory only: one delivered attempt, one journal entry, nothing else.
        assertThat(journal.size()).isEqualTo(1);
        assertThat(service.clientDispatchGates()).isEmpty();
    }

    /**
     * DOD-05 / REQ-01 / REQ-02 / REQ-05: the per-client envelopes answer 200 and 409 as
     * documented, reject a malformed {@code submissionId}, {@code reason} or {@code suspensionId}
     * with 400 {@code VALIDATION_ERROR} before any gate state is touched, and answer 404
     * {@code CONTACT_SUBMISSION_NOT_FOUND} for a selector submission that is missing or purged.
     */
    @Test
    @DisplayName("REQ-01/DOD-05: the per-client envelopes validate their input and answer 404 for a missing or purged selector")
    void clientGateEnvelopesValidationAndSelectorNotFound() throws Exception {
        // -- 404: an unknown selector submission opens nothing.
        mockMvc.perform(post(BASE + "/clients").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"submissionId\":\"no-such-submission\","
                                + "\"reason\":\"noisy client\"}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("CONTACT_SUBMISSION_NOT_FOUND"));
        assertThat(service.clientDispatchGates()).isEmpty();

        // -- 400 VALIDATION_ERROR: malformed selector and reason bodies, refused before the
        //    registry or the gate map is read.
        for (String invalid : List.of(
                "{}",
                "{\"reason\":\"no selector\"}",
                "{\"submissionId\":\"   \",\"reason\":\"blank selector\"}",
                "{\"submissionId\":\"" + "x".repeat(65) + "\",\"reason\":\"oversized selector\"}",
                "{\"submissionId\":\"id-a\"}",
                "{\"submissionId\":\"id-a\",\"reason\":\"   \"}",
                "{\"submissionId\":\"id-a\",\"reason\":\"" + "r".repeat(201) + "\"}",
                "{\"submissionId\":\"id-a\",\"reason\":\"line\\nbreak\"}")) {
            mockMvc.perform(post(BASE + "/clients").contentType(MediaType.APPLICATION_JSON)
                            .content(invalid))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.success").value(false))
                    .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                    .andExpect(jsonPath("$.details").isArray());
        }
        assertThat(service.clientDispatchGates()).isEmpty();

        // The selector row used by the 200 and 409 envelopes below.
        String idA = jsonText(submitFrom("10.7.0.2", "k-selectable", "selectable row"), "id");
        assertThat(awaitStatus(idA, ContactStatus.DELIVERED).attempt()).isEqualTo(1);

        // -- 409 PROCESS_WIDE_GATE_ACTIVE: the process-wide gate takes precedence, and the 409
        //    carries the already-published process-wide instant only.
        MvcResult global = mockMvc.perform(post(BASE + "/suspend")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"delivery seam failing\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String globalToken = jsonText(global, "suspensionId");
        String globalSuspendedAt = jsonText(global, "suspendedAt");
        MvcResult refused = mockMvc.perform(post(BASE + "/clients")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"submissionId\":\"" + idA + "\",\"reason\":\"noisy client\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("CONTACT_DISPATCH_GATE_CONFLICT"))
                .andExpect(jsonPath("$.details.kind").value("PROCESS_WIDE_GATE_ACTIVE"))
                .andExpect(jsonPath("$.details.suspendedAt").value(globalSuspendedAt))
                .andReturn();
        assertThat(jsonDetails(refused).keySet())
                .containsExactlyInAnyOrder("kind", "suspendedAt");
        assertThat(refused.getResponse().getContentAsString()).doesNotContain("10.7.0.2");
        assertThat(service.clientDispatchGates()).isEmpty();
        mockMvc.perform(post(BASE + "/resume").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"suspensionId\":\"" + globalToken + "\"}"))
                .andExpect(status().isOk());

        // -- 200: with the process-wide gate released the per-client suspend succeeds.
        MvcResult opened = mockMvc.perform(post(BASE + "/clients")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"submissionId\":\"" + idA + "\",\"reason\":\"noisy client\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.suspended").value(true))
                .andReturn();
        String token = jsonText(opened, "suspensionId");
        assertThat(token).isNotBlank();

        // -- 409 NOT_SUSPENDED is unreachable while a gate is live: a foreign token answers
        //    TOKEN_MISMATCH, so the malformed-token 400 path is only about the path variable.
        MvcResult mismatch = mockMvc.perform(post(BASE + "/clients/wrong-token/resume"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("CONTACT_DISPATCH_GATE_CONFLICT"))
                .andExpect(jsonPath("$.details.kind").value("TOKEN_MISMATCH"))
                .andReturn();
        assertThat(jsonDetails(mismatch).keySet())
                .containsExactlyInAnyOrder("kind", "suspendedAt");

        // -- 400: an oversized suspensionId path variable never reaches the gate map.
        mockMvc.perform(post(BASE + "/clients/" + "t".repeat(65) + "/resume"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details").isArray());
        assertThat(service.clientDispatchGates()).hasSize(1);
        assertThat(service.clientDispatchGates().get(0).suspensionId()).isEqualTo(token);

        // -- 409 NOT_SUSPENDED, then a purged selector: both leave the gate map as it was.
        mockMvc.perform(post(BASE + "/clients/" + token + "/resume"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.suspended").value(false));
        mockMvc.perform(post(BASE + "/clients/" + token + "/resume"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.details.kind").value("NOT_SUSPENDED"));
        // Purge the selector row, exactly as the retention sweep would: the id now answers 404.
        assertThat(submissionRegistry().remove(idA)).isNotNull();
        mockMvc.perform(post(BASE + "/clients").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"submissionId\":\"" + idA + "\",\"reason\":\"noisy client\"}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("CONTACT_SUBMISSION_NOT_FOUND"));
        assertThat(service.clientDispatchGates()).isEmpty();
    }

    // ---------------------------------------------------------------------
    //  Harness
    // ---------------------------------------------------------------------

    private static String body(String key, String message) {
        return "{\"name\": \"Ada Lovelace\", \"email\": \"ada@example.com\", "
                + "\"message\": \"" + message + "\", \"idempotencyKey\": \"" + key + "\"}";
    }

    private MvcResult submit(String key, String message) throws Exception {
        return mockMvc.perform(post(SUBMISSIONS).contentType(MediaType.APPLICATION_JSON)
                        .content(body(key, message)))
                .andExpect(status().isAccepted())
                .andReturn();
    }

    /** A submit from an explicit caller address, so per-client gates can address two clients. */
    private MvcResult submitFrom(String remoteAddr, String key, String message) throws Exception {
        return mockMvc.perform(post(SUBMISSIONS).contentType(MediaType.APPLICATION_JSON)
                        .with(request -> {
                            request.setRemoteAddr(remoteAddr);
                            return request;
                        })
                        .content(body(key, message)))
                .andExpect(status().isAccepted())
                .andReturn();
    }

    private ContactSubmissionResponse awaitStatus(String id, ContactStatus status) {
        long deadline = System.currentTimeMillis() + 5_000;
        ContactSubmissionResponse snapshot;
        while (true) {
            snapshot = service.get(id);
            if (snapshot.status() == status) {
                return snapshot;
            }
            if (System.currentTimeMillis() >= deadline) {
                throw new AssertionError("never reached " + status + " for " + id + ", saw "
                        + snapshot.status());
            }
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        }
    }

    private static void awaitCondition(java.util.function.Supplier<Boolean> condition) {
        long deadline = System.currentTimeMillis() + 5_000;
        while (!condition.get()) {
            if (System.currentTimeMillis() >= deadline) {
                throw new AssertionError("condition never matched");
            }
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        }
    }

    /** The {@code data.<field>} value of a response, as text. */
    private String jsonText(MvcResult result, String field) throws Exception {
        Map<String, Object> body = objectMapper
                .readValue(result.getResponse().getContentAsString(), Map.class);
        Object data = body.get("data");
        assertThat(data).isInstanceOf(Map.class);
        Object value = ((Map<?, ?>) data).get(field);
        return value == null ? null : value.toString();
    }

    /** The {@code details} object of a JSON response body. */
    private Map<String, Object> jsonDetails(MvcResult result) throws Exception {
        Map<String, Object> body = objectMapper
                .readValue(result.getResponse().getContentAsString(), Map.class);
        Object node = body.get("details");
        assertThat(node).isInstanceOf(Map.class);
        @SuppressWarnings("unchecked")
        Map<String, Object> details = (Map<String, Object>) node;
        return details;
    }

    /** The {@code data} object of a successful JSON response body. */
    private Map<String, Object> jsonData(MvcResult result) throws Exception {
        Map<String, Object> body = objectMapper
                .readValue(result.getResponse().getContentAsString(), Map.class);
        Object node = body.get("data");
        assertThat(node).isInstanceOf(Map.class);
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) node;
        return data;
    }

    private int activeRows() {
        Map<String, Integer> active = readField(service, "activeSubmissions");
        int total = 0;
        for (Integer count : active.values()) {
            total += count;
        }
        return total;
    }

    private Map<String, Object> submissionRegistry() {
        return readField(service, "submissions");
    }

    /**
     * The live {@code idempotencyIndex}, projected to (caller-supplied key -> submission id). Every
     * caller is single-client, so dropping the composite client component is lossless.
     */
    private Map<String, String> idempotencyIndex() {
        Map<ContactSubmissionService.ClientScopedKey, String> index =
                readField(service, "idempotencyIndex");
        Map<String, String> byKey = new LinkedHashMap<>();
        index.forEach((scoped, submissionId) -> byKey.put(scoped.idempotencyKey(), submissionId));
        return byKey;
    }

    @SuppressWarnings("unchecked")
    private static <T> T readField(Object target, String name) {
        try {
            Field field = target.getClass().getDeclaredField(name);
            field.setAccessible(true);
            return (T) field.get(target);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    /** Dispatcher that can hold every attempt and fail the first N dispatch calls. */
    private static final class GateDispatcher implements ContactDispatcher {
        final AtomicInteger failFirstNCalls = new AtomicInteger();
        final ConcurrentLinkedQueue<String> dispatchOrder = new ConcurrentLinkedQueue<>();
        volatile boolean hold;
        private final Object monitor = new Object();
        private boolean open;

        void release() {
            synchronized (monitor) {
                open = true;
                monitor.notifyAll();
            }
        }

        List<String> dispatchOrder() {
            return List.copyOf(dispatchOrder);
        }

        @Override
        public void dispatch(String submissionId, int generation) throws Exception {
            dispatchOrder.add(submissionId + "@" + generation);
            if (hold) {
                synchronized (monitor) {
                    if (!open) {
                        monitor.wait(60_000L); // bounded, interrupt-responsive
                    }
                }
            }
            if (failFirstNCalls.getAndUpdate(n -> n > 0 ? n - 1 : 0) > 0) {
                throw new IllegalStateException("dispatcher failure for " + submissionId + "@"
                        + generation);
            }
        }
    }

    /** Mutable clock: the gate instant and every lease stamp come from it. */
    private static final class MutableClock extends Clock {
        private final AtomicLong epochNanos = new AtomicLong(
                Instant.parse("2026-01-01T00:00:00Z").toEpochMilli() * 1_000_000L);

        MutableClock advance(long seconds) {
            epochNanos.addAndGet(seconds * 1_000_000_000L);
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(epochNanos.get() / 1_000_000L);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }
}
