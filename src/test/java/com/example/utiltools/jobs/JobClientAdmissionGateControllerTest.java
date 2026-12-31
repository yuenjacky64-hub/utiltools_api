package com.example.utiltools.jobs;

import com.example.utiltools.audit.model.AuditEntry;
import com.example.utiltools.audit.service.AuditJournalService;
import com.example.utiltools.common.GlobalExceptionHandler;
import com.example.utiltools.crypto.service.CryptoService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.validation.beanvalidation.MethodValidationInterceptor;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * MockMvc surface of the operator-fenced <em>per-client</em> batch-hash job admission gate
 * (REQ-01, REQ-02, REQ-03, REQ-06): the three routes under
 * {@code /api/v1/utils/jobs/admission-gate/clients}, every documented status code and conflict kind
 * as it reaches the {@code ApiResponse} envelope, the bounded listing, the token-fenced resume, and
 * the proof that no response, conflict detail or error message ever carries the normalized client
 * key.
 *
 * <p>The real {@link BatchHashJobService} sits behind a standalone MockMvc wired with the real
 * {@link BatchJobController}, {@link JobAdmissionGateController} and
 * {@link GlobalExceptionHandler}, so the literal {@code /admission-gate} segment and its
 * descendants are served by the gate controller and never by {@code GET /{jobId}}.</p>
 */
class JobClientAdmissionGateControllerTest {

    private static final String JOBS = "/api/v1/utils/jobs";
    private static final String GATE = JOBS + "/admission-gate";
    private static final String CLIENT_GATES = GATE + "/clients";
    private static final String REASON = "noisy client isolation window";
    private static final String CLIENT_A = "198.51.100.37";
    private static final String CLIENT_B = "203.0.113.71";
    private static final String CLIENT_C = "203.0.113.72";
    private static final int MAX_ATTEMPTS = 2;
    private static final long TIMEOUT_SECONDS = 10;

    private final ObjectMapper objectMapper = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    private AuditJournalService journal;
    private BatchHashJobService service;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        useService(BatchHashJobService.DEFAULT_MAX_CLIENT_ADMISSION_GATES);
    }

    @AfterEach
    void tearDown() {
        if (service != null) {
            service.shutdown();
        }
    }

    /**
     * DOD-01 / DOD-06 (REQ-01, REQ-06): {@code POST /clients} opens one gate for the client the
     * selector resolves to and reports only the opaque token, the selector, the opening instant and
     * the reason; {@code GET /clients} lists the live gates oldest first and mutates nothing;
     * {@code POST /clients/{suspensionId}/resume} retires exactly that gate with the exact live
     * token. Neither the selector job's row nor the audit journal changes, and no body carries the
     * normalized client key.
     */
    @Test
    @DisplayName("REQ-01/DOD-01: the three per-client gate routes return snapshots oldest first and mutate nothing")
    void clientGateRouteContract() throws Exception {
        String selectorA = completedJob(CLIENT_A, "k-a", "selector-a");
        String selectorB = completedJob(CLIENT_B, "k-b", "selector-b");
        List<BatchHashJobResponse> jobsBefore = service.listJobs(null, 100);
        List<AuditEntry> journalBefore = journal.list(500, null);
        assertThat(journalBefore).isNotEmpty();

        // -- A released gate map is an empty list, not an error.
        mockMvc.perform(get(CLIENT_GATES))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data").isArray())
                .andExpect(jsonPath("$.data").isEmpty());

        // -- 200: the suspend opens one gate and hands out the opaque release token.
        MvcResult suspendedA = mockMvc.perform(post(CLIENT_GATES)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(suspendBody(selectorA, REASON)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.suspended").value(true))
                .andExpect(jsonPath("$.data.jobId").value(selectorA))
                .andExpect(jsonPath("$.data.reason").value(REASON))
                .andReturn();
        String tokenA = jsonText(suspendedA, "suspensionId");
        String suspendedAtA = jsonText(suspendedA, "suspendedAt");
        assertThat(tokenA).isNotBlank()
                .hasSizeLessThanOrEqualTo(
                        BatchHashJobService.MAX_CLIENT_ADMISSION_SUSPENSION_ID_LENGTH);
        assertThat(fieldNames(jsonData(suspendedA))).containsExactlyInAnyOrder(
                "suspended", "suspensionId", "jobId", "suspendedAt", "reason");
        assertThat(suspendedA.getResponse().getContentAsString()).doesNotContain(CLIENT_A);

        // A second client's gate is a separate row and is listed after the first.
        MvcResult suspendedB = mockMvc.perform(post(CLIENT_GATES)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(suspendBody(selectorB, REASON)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.jobId").value(selectorB))
                .andReturn();
        String tokenB = jsonText(suspendedB, "suspensionId");
        assertThat(tokenB).isNotEqualTo(tokenA);

        // -- GET lists both oldest first, and reading twice changes nothing.
        MvcResult listed = mockMvc.perform(get(CLIENT_GATES))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.data[0].jobId").value(selectorA))
                .andExpect(jsonPath("$.data[0].suspensionId").value(tokenA))
                .andExpect(jsonPath("$.data[0].suspended").value(true))
                .andExpect(jsonPath("$.data[0].suspendedAt").value(suspendedAtA))
                .andExpect(jsonPath("$.data[1].jobId").value(selectorB))
                .andExpect(jsonPath("$.data[1].suspensionId").value(tokenB))
                .andReturn();
        assertThat(listed.getResponse().getContentAsString())
                .doesNotContain(CLIENT_A)
                .doesNotContain(CLIENT_B);
        mockMvc.perform(get(CLIENT_GATES))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(2));

        // -- 200: the exact token retires exactly that gate; the other one survives untouched.
        mockMvc.perform(post(CLIENT_GATES + "/" + tokenA + "/resume"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.suspended").value(false))
                .andExpect(jsonPath("$.data.suspensionId").value(tokenA))
                .andExpect(jsonPath("$.data.jobId").value(selectorA))
                .andExpect(jsonPath("$.data.suspendedAt").value(suspendedAtA));
        mockMvc.perform(get(CLIENT_GATES))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].suspensionId").value(tokenB));

        // The retired token is dropped: a replay is a 409 TOKEN_MISMATCH, never a release.
        mockMvc.perform(post(CLIENT_GATES + "/" + tokenA + "/resume"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("JOB_ADMISSION_GATE_CONFLICT"))
                .andExpect(jsonPath("$.details.kind").value("TOKEN_MISMATCH"));
        mockMvc.perform(get(CLIENT_GATES))
                .andExpect(jsonPath("$.data.length()").value(1));

        // -- No gate move created, rewrote or evicted a job row, and none wrote a journal entry.
        assertThat(service.listJobs(null, 100)).isEqualTo(jobsBefore);
        assertThat(service.getJob(selectorA).status()).isEqualTo(JobStatus.COMPLETED);
        assertThat(service.getJob(selectorB).status()).isEqualTo(JobStatus.COMPLETED);
        assertThat(journal.list(500, null)).isEqualTo(journalBefore);
        assertThat(service.activeJobsForClient(CLIENT_A)).isZero();
        assertThat(service.reservedCapacityForTests()).isZero();
        assertThat(service.runningJobsTotalForTests()).isZero();
    }

    /**
     * DOD-05 (REQ-01, REQ-02, REQ-03): every documented refusal of the three routes reaches the
     * {@code ApiResponse} envelope with its status code and conflict kind — {@code 400
     * VALIDATION_ERROR}, {@code 404 JOB_NOT_FOUND}, and {@code 409 JOB_ADMISSION_GATE_CONFLICT}
     * with {@code NOT_SUSPENDED}, {@code ALREADY_SUSPENDED}, {@code TOKEN_MISMATCH},
     * {@code PROCESS_WIDE_GATE_ACTIVE} and {@code CLIENT_GATE_CAPACITY_EXCEEDED} — and none of them
     * mutates the gate map, a job row or the audit journal.
     */
    @Test
    @DisplayName("REQ-02/REQ-03/DOD-05: per-client suspend and resume refusals answer 400, 404 or 409 with no state change")
    void clientGateRefusalsAnswer400Or404Or409WithNoStateChange() throws Exception {
        // A bound of two live gates makes the capacity refusal reachable through the route.
        useService(2);
        String selectorA = completedJob(CLIENT_A, "k-cap-a", "cap-a");
        String selectorB = completedJob(CLIENT_B, "k-cap-b", "cap-b");
        String selectorC = completedJob(CLIENT_C, "k-cap-c", "cap-c");
        List<BatchHashJobResponse> jobsBefore = service.listJobs(null, 100);
        List<AuditEntry> journalBefore = journal.list(500, null);

        // -- 400 VALIDATION_ERROR: missing, blank, oversized and control-character bodies.
        for (String body : List.of(
                "{}",
                "{\"reason\":\"" + REASON + "\"}",
                "{\"jobId\":\"   \",\"reason\":\"" + REASON + "\"}",
                "{\"jobId\":\"" + "j".repeat(65) + "\",\"reason\":\"" + REASON + "\"}",
                "{\"jobId\":\"line\\u0001break\",\"reason\":\"" + REASON + "\"}",
                "{\"jobId\":\"" + selectorA + "\"}",
                "{\"jobId\":\"" + selectorA + "\",\"reason\":\"   \"}",
                "{\"jobId\":\"" + selectorA + "\",\"reason\":\"" + "r".repeat(201) + "\"}",
                "{\"jobId\":\"" + selectorA + "\",\"reason\":\"tab\\u0009here\"}")) {
            mockMvc.perform(post(CLIENT_GATES).contentType(MediaType.APPLICATION_JSON)
                            .content(body))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.success").value(false))
                    .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                    .andExpect(jsonPath("$.details").isArray());
        }
        // -- 400 VALIDATION_ERROR: an oversized resume token.
        mockMvc.perform(post(CLIENT_GATES + "/" + "t".repeat(65) + "/resume"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));
        assertThat(service.clientAdmissionGates()).isEmpty();

        // -- 404 JOB_NOT_FOUND: an unknown selector opens no gate.
        mockMvc.perform(post(CLIENT_GATES).contentType(MediaType.APPLICATION_JSON)
                        .content(suspendBody("no-such-job", REASON)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("JOB_NOT_FOUND"));
        assertThat(service.clientAdmissionGates()).isEmpty();

        // -- 409 NOT_SUSPENDED: no per-client gate is open yet.
        mockMvc.perform(post(CLIENT_GATES + "/no-such-token/resume"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("JOB_ADMISSION_GATE_CONFLICT"))
                .andExpect(jsonPath("$.details.kind").value("NOT_SUSPENDED"))
                .andExpect(jsonPath("$.details.suspendedAt").doesNotExist());

        // -- 409 PROCESS_WIDE_GATE_ACTIVE: the process-wide gate overlays every client.
        MvcResult processWide = mockMvc.perform(post(GATE + "/suspend")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"" + REASON + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String processWideToken = jsonText(processWide, "suspensionId");
        String processWideAt = jsonText(processWide, "suspendedAt");
        mockMvc.perform(post(CLIENT_GATES).contentType(MediaType.APPLICATION_JSON)
                        .content(suspendBody(selectorA, REASON)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("JOB_ADMISSION_GATE_CONFLICT"))
                .andExpect(jsonPath("$.details.kind").value("PROCESS_WIDE_GATE_ACTIVE"))
                .andExpect(jsonPath("$.details.suspendedAt").value(processWideAt));
        assertThat(service.clientAdmissionGates()).isEmpty();
        mockMvc.perform(post(GATE + "/resume").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"suspensionId\":\"" + processWideToken + "\"}"))
                .andExpect(status().isOk());

        // -- 200, then 409 ALREADY_SUSPENDED for the same client: the live gate is untouched.
        MvcResult openedA = mockMvc.perform(post(CLIENT_GATES)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(suspendBody(selectorA, REASON)))
                .andExpect(status().isOk())
                .andReturn();
        String tokenA = jsonText(openedA, "suspensionId");
        String atA = jsonText(openedA, "suspendedAt");
        mockMvc.perform(post(CLIENT_GATES).contentType(MediaType.APPLICATION_JSON)
                        .content(suspendBody(selectorA, "competing operator")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.details.kind").value("ALREADY_SUSPENDED"))
                .andExpect(jsonPath("$.details.suspendedAt").value(atA));
        assertThat(service.clientAdmissionGates())
                .extracting(JobClientAdmissionGateResponse::suspensionId)
                .containsExactly(tokenA);

        // -- Second client fits the bound, then 409 CLIENT_GATE_CAPACITY_EXCEEDED for the third
        // with no live gate evicted.
        mockMvc.perform(post(CLIENT_GATES).contentType(MediaType.APPLICATION_JSON)
                        .content(suspendBody(selectorB, REASON)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.jobId").value(selectorB));
        mockMvc.perform(post(CLIENT_GATES).contentType(MediaType.APPLICATION_JSON)
                        .content(suspendBody(selectorC, REASON)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("JOB_ADMISSION_GATE_CONFLICT"))
                .andExpect(jsonPath("$.details.kind").value("CLIENT_GATE_CAPACITY_EXCEEDED"))
                .andExpect(jsonPath("$.details.suspendedAt").doesNotExist());
        mockMvc.perform(get(CLIENT_GATES))
                .andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.data[0].suspensionId").value(tokenA));

        // -- 409 TOKEN_MISMATCH for a stale and for a foreign token: no gate is released.
        for (String token : List.of("stale-token", tokenA.toUpperCase(), tokenA + "x")) {
            mockMvc.perform(post(CLIENT_GATES + "/" + token + "/resume"))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.error").value("JOB_ADMISSION_GATE_CONFLICT"))
                    .andExpect(jsonPath("$.details.kind").value("TOKEN_MISMATCH"));
        }
        mockMvc.perform(get(CLIENT_GATES))
                .andExpect(jsonPath("$.data.length()").value(2));

        // Every refusal in this test left the job registry, the journal and the quota untouched.
        assertThat(service.listJobs(null, 100)).isEqualTo(jobsBefore);
        assertThat(journal.list(500, null)).isEqualTo(journalBefore);
        assertThat(service.activeJobsForClient(CLIENT_A)).isZero();
        assertThat(service.activeJobsForClient(CLIENT_C)).isZero();
        assertThat(service.reservedCapacityForTests()).isZero();
        assertThat(service.runningJobsTotalForTests()).isZero();
    }

    /**
     * DOD-06 (REQ-06): no success body, no conflict body and no error message from the three
     * routes contains the normalized client key, and no response carries a key-like field; the
     * {@code GET} route is a pure read.
     */
    @Test
    @DisplayName("REQ-06/DOD-06: no per-client gate response, detail or message carries the client key")
    void noResponseDisclosesTheClientKey() throws Exception {
        String selectorA = completedJob(CLIENT_A, "k-key-a", "key-a");
        String selectorB = completedJob(CLIENT_B, "k-key-b", "key-b");
        List<BatchHashJobResponse> jobsBefore = service.listJobs(null, 100);

        MvcResult opened = mockMvc.perform(post(CLIENT_GATES)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(suspendBody(selectorA, REASON)))
                .andExpect(status().isOk())
                .andReturn();
        String token = jsonText(opened, "suspensionId");

        List<MvcResult> everyResponse = new ArrayList<>();
        everyResponse.add(opened);
        everyResponse.add(mockMvc.perform(get(CLIENT_GATES)).andExpect(status().isOk())
                .andReturn());
        // Refusals: duplicate, capacity-free conflict path (409), unknown selector (404), a resume
        // with a foreign token (409) and a malformed body (400).
        everyResponse.add(mockMvc.perform(post(CLIENT_GATES)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(suspendBody(selectorA, REASON)))
                .andExpect(status().isConflict()).andReturn());
        everyResponse.add(mockMvc.perform(post(CLIENT_GATES)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(suspendBody("nope-selector", REASON)))
                .andExpect(status().isNotFound()).andReturn());
        everyResponse.add(mockMvc.perform(post(CLIENT_GATES + "/foreign-token/resume"))
                .andExpect(status().isConflict()).andReturn());
        everyResponse.add(mockMvc.perform(post(CLIENT_GATES)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jobId\":\"" + CLIENT_A + "-ctl\",\"reason\":\"\"}"))
                .andExpect(status().isBadRequest()).andReturn());
        // A process-wide conflict reached through the per-client route.
        MvcResult processWide = mockMvc.perform(post(GATE + "/suspend")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"" + REASON + "\"}"))
                .andExpect(status().isOk()).andReturn();
        everyResponse.add(mockMvc.perform(post(CLIENT_GATES)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(suspendBody(selectorB, REASON)))
                .andExpect(status().isConflict()).andReturn());
        everyResponse.add(mockMvc.perform(post(GATE + "/resume")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"suspensionId\":\"" + jsonText(processWide, "suspensionId")
                                + "\" }"))
                .andExpect(status().isOk()).andReturn());
        everyResponse.add(mockMvc.perform(post(CLIENT_GATES + "/" + token + "/resume"))
                .andExpect(status().isOk()).andReturn());

        for (MvcResult result : everyResponse) {
            String body = result.getResponse().getContentAsString();
            assertThat(body).doesNotContain(CLIENT_A).doesNotContain(CLIENT_B);
            // No key-like component anywhere in the payload, at any depth.
            assertThat(body).doesNotContain("clientKey").doesNotContain("client-address");
        }

        // The opaque token is not derived from the client key either.
        assertThat(token).doesNotContain(CLIENT_A).doesNotContain(CLIENT_B);

        // GET is read-only: the same request twice returns the same body and touches nothing.
        MvcResult firstRead = mockMvc.perform(get(CLIENT_GATES)).andExpect(status().isOk())
                .andReturn();
        MvcResult secondRead = mockMvc.perform(get(CLIENT_GATES)).andExpect(status().isOk())
                .andReturn();
        assertThat(jsonData(secondRead)).isEqualTo(jsonData(firstRead));
        assertThat(service.listJobs(null, 100)).isEqualTo(jobsBefore);
        assertThat(service.reservedCapacityForTests()).isZero();
        assertThat(service.runningJobsTotalForTests()).isZero();
    }

    // ---------------------------------------------------------------------
    //  Harness
    // ---------------------------------------------------------------------

    /** Rebuilds the service under test with an explicit bound on the live per-client gates. */
    private void useService(int maxClientAdmissionGates) {
        journal = new AuditJournalService(new ObjectMapper(), 200, 65536, 300L);
        service = new BatchHashJobService(new CryptoService(), 2, 10, 300, MAX_ATTEMPTS, 30, 5000, 2,
                10, 0L, BatchHashJobService.DEFAULT_MAX_RETAINED_JOBS, 0,
                BatchHashJobService.DEFAULT_MAX_REDRIVES,
                BatchHashJobService.DEFAULT_MAX_RUNNING_JOBS_PER_CLIENT, maxClientAdmissionGates,
                new MutableJobClock(Instant.parse("2026-01-01T00:00:00Z")), journal);
        // Spring Boot's MethodValidationPostProcessor proxies the @Validated gate controller, so a
        // malformed {suspensionId} path variable raises ConstraintViolationException; mirror that
        // proxy here so the 400 validation branch is proven on the route.
        ProxyFactory proxyFactory = new ProxyFactory(new JobAdmissionGateController(service));
        proxyFactory.setProxyTargetClass(true);
        proxyFactory.addAdvice(new MethodValidationInterceptor());
        JobAdmissionGateController gateController =
                (JobAdmissionGateController) proxyFactory.getProxy();
        mockMvc = MockMvcBuilders.standaloneSetup(
                        new BatchJobController(service), gateController)
                .setControllerAdvice(new GlobalExceptionHandler())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(objectMapper))
                .build();
    }

    private static String suspendBody(String jobId, String reason) {
        return "{\"jobId\":\"" + jobId + "\",\"reason\":\"" + reason + "\"}";
    }

    /** Submits a one-item job from {@code client} and waits for its completion. */
    private String completedJob(String client, String key, String item) throws Exception {
        MvcResult submitted = mockMvc.perform(post(JOBS + "/hash")
                        .contentType(MediaType.APPLICATION_JSON)
                        .with(request -> {
                            request.setRemoteAddr(client);
                            return request;
                        })
                        .content("{\"algorithm\":\"SHA-256\",\"items\":[\"" + item
                                + "\"],\"idempotencyKey\":\"" + key + "\"}"))
                .andExpect(status().isAccepted())
                .andReturn();
        String jobId = jsonText(submitted, "jobId");
        awaitStatus(jobId, JobStatus.COMPLETED);
        return jobId;
    }

    private BatchHashJobResponse awaitStatus(String jobId, JobStatus expected)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
        while (System.nanoTime() < deadline) {
            BatchHashJobResponse snapshot = service.getJob(jobId);
            if (snapshot.status() == expected) {
                return snapshot;
            }
            Thread.sleep(10);
        }
        throw new AssertionError("job " + jobId + " did not reach " + expected + "; last="
                + service.getJob(jobId));
    }

    private static List<String> fieldNames(JsonNode node) {
        List<String> names = new ArrayList<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }

    private JsonNode jsonData(MvcResult result) throws Exception {
        return objectMapper.readTree(result.getResponse().getContentAsString()).get("data");
    }

    private String jsonText(MvcResult result, String field) throws Exception {
        JsonNode node = jsonData(result).get(field);
        return node == null ? null : node.asText();
    }
}
