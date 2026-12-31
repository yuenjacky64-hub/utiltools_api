package com.example.utiltools.jobs;

import com.example.utiltools.audit.model.AuditEntry;
import com.example.utiltools.audit.service.AuditJournalService;
import com.example.utiltools.common.GlobalExceptionHandler;
import com.example.utiltools.crypto.dto.HashRequest;
import com.example.utiltools.crypto.dto.HashResponse;
import com.example.utiltools.crypto.service.CryptoService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * MockMvc surface for the process-wide batch-hash job admission suspension gate (REQ-01 /
 * REQ-02 / REQ-06): the three gate routes under {@code /api/v1/utils/jobs/admission-gate}, the two
 * new 409 codes as they reach the {@code ApiResponse} envelope, and the route-shadowing proof that
 * the literal {@code /admission-gate} segment is matched before {@code GET /{jobId}}.
 *
 * <p>The {@link BatchHashJobService} here is the real service behind a standalone MockMvc wired
 * with the real {@link BatchJobController}, {@link JobAdmissionGateController} and
 * {@link GlobalExceptionHandler} - {@code BatchJobController} is registered first so the
 * literal-over-template precedence, not the registration order, is what the shadowing test
 * proves.</p>
 */
class JobAdmissionGateControllerTest {

    private static final String JOBS = "/api/v1/utils/jobs";
    private static final String GATE = JOBS + "/admission-gate";
    private static final String REASON = "planned hashing key rotation";
    private static final String CLIENT = "198.51.100.11";
    private static final int MAX_ATTEMPTS = 2;
    private static final long TIMEOUT_SECONDS = 10;

    private final ObjectMapper objectMapper = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    private GateCryptoService crypto;
    private AuditJournalService journal;
    private BatchHashJobService service;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        crypto = new GateCryptoService();
        journal = new AuditJournalService(new ObjectMapper(), 200, 65536, 300L);
        // Two workers, 10 queue slots, 2 attempts, a 30 s lease, no auto-failover, a fixed clock.
        service = new BatchHashJobService(crypto, 2, 10, 300, MAX_ATTEMPTS, 30, 5000, 2, 10, 0L,
                BatchHashJobService.DEFAULT_MAX_RETAINED_JOBS, 0,
                BatchHashJobService.DEFAULT_MAX_REDRIVES,
                new MutableJobClock(Instant.parse("2026-01-01T00:00:00Z")), journal);
        mockMvc = MockMvcBuilders.standaloneSetup(
                        new BatchJobController(service), new JobAdmissionGateController(service))
                .setControllerAdvice(new GlobalExceptionHandler())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(objectMapper))
                .build();
    }

    @AfterEach
    void tearDown() {
        service.shutdown();
    }

    /**
     * DOD-03 / REQ-01: {@code GET} reports the live gate, {@code POST /suspend} closes it with its
     * release token and reason, and {@code POST /resume} reopens it with the exact active token -
     * the three routes returning the validated {@link JobAdmissionGateResponse} snapshot and
     * touching no job row and no audit journal entry.
     */
    @Test
    @DisplayName("REQ-01/DOD-03: the three gate routes return the live gate snapshot")
    void admissionGateRoutesReturnSnapshots() throws Exception {
        List<BatchHashJobResponse> jobsBefore = service.listJobs(null, 100);

        // -- A released gate reports suspended=false with no components.
        mockMvc.perform(get(GATE))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.suspended").value(false))
                .andExpect(jsonPath("$.data.suspensionId").doesNotExist())
                .andExpect(jsonPath("$.data.suspendedAt").doesNotExist())
                .andExpect(jsonPath("$.data.reason").doesNotExist());

        // -- 200: the suspend closes the gate and hands out the release token.
        MvcResult suspended = mockMvc.perform(post(GATE + "/suspend")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"" + REASON + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.suspended").value(true))
                .andExpect(jsonPath("$.data.reason").value(REASON))
                .andReturn();
        String token = jsonText(suspended, "suspensionId");
        String suspendedAt = jsonText(suspended, "suspendedAt");
        assertThat(token).isNotBlank();
        assertThat(fieldNames(jsonData(suspended))).containsExactlyInAnyOrder(
                "suspended", "suspensionId", "suspendedAt", "reason");

        // GET reports exactly that snapshot; reading it mutates nothing.
        mockMvc.perform(get(GATE))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.suspended").value(true))
                .andExpect(jsonPath("$.data.suspensionId").value(token))
                .andExpect(jsonPath("$.data.suspendedAt").value(suspendedAt))
                .andExpect(jsonPath("$.data.reason").value(REASON));
        assertThat(service.admissionGate())
                .isEqualTo(new JobAdmissionGateResponse(true, token, Instant.parse(suspendedAt),
                        REASON));

        // -- 200: the exact active token reopens the gate and echoes the released interval.
        mockMvc.perform(post(GATE + "/resume").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"suspensionId\":\"" + token + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.suspended").value(false))
                .andExpect(jsonPath("$.data.suspendedAt").value(suspendedAt));

        // GET after the resume: released, token dropped.
        mockMvc.perform(get(GATE))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.suspended").value(false))
                .andExpect(jsonPath("$.data.suspensionId").doesNotExist())
                .andExpect(jsonPath("$.data.suspendedAt").doesNotExist())
                .andExpect(jsonPath("$.data.reason").doesNotExist());

        // No gate move created, rewrote or evicted a job row, and none of them wrote a journal entry.
        assertThat(service.listJobs(null, 100)).isEqualTo(jobsBefore);
        assertThat(service.admissionGate()).isEqualTo(
                new JobAdmissionGateResponse(false, null, null, null));
        assertThat(journal.list(500, null)).isEmpty();
    }

    /**
     * DOD-03 / REQ-01: every body and token refusal on {@code POST /suspend} and
     * {@code POST /resume} reaches the {@code ApiResponse} envelope as {@code 400
     * VALIDATION_ERROR} or {@code 409 JOB_ADMISSION_GATE_CONFLICT} ({@code NOT_SUSPENDED},
     * {@code ALREADY_SUSPENDED}, {@code TOKEN_MISMATCH}) and leaves the gate snapshot, the job
     * registry and the audit journal byte-identical.
     */
    @Test
    @DisplayName("REQ-01/DOD-03: gate suspend and resume validation refusals answer 400 or 409 with no state change")
    void admissionGateSuspendAndResumeValidationEnvelopesAre400Or409() throws Exception {
        List<BatchHashJobResponse> jobsBefore = service.listJobs(null, 100);

        // -- 400 VALIDATION_ERROR: missing, blank, oversized and control-character reasons.
        for (String body : List.of(
                "{}",
                "{\"reason\":\"   \"}",
                "{\"reason\":\"" + "x".repeat(201) + "\"}",
                "{\"reason\":\"line\\nbreak\"}",
                "{\"reason\":\"tab\\there\"}")) {
            mockMvc.perform(post(GATE + "/suspend").contentType(MediaType.APPLICATION_JSON)
                            .content(body))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.success").value(false))
                    .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                    .andExpect(jsonPath("$.details").isArray());
        }
        // No refused validation closed the gate.
        assertThat(service.admissionGate().suspended()).isFalse();

        // -- 400 VALIDATION_ERROR: a malformed resume token.
        for (String body : List.of("{}", "{\"suspensionId\":\"  \"}",
                "{\"suspensionId\":\"" + "t".repeat(65) + "\"}",
                "{\"suspensionId\":\"nul\\u0000byte\"}")) {
            mockMvc.perform(post(GATE + "/resume").contentType(MediaType.APPLICATION_JSON)
                            .content(body))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.success").value(false))
                    .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));
        }

        // -- 409 NOT_SUSPENDED: there is no gate to resume yet.
        mockMvc.perform(post(GATE + "/resume").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"suspensionId\":\"no-such-token\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("JOB_ADMISSION_GATE_CONFLICT"))
                .andExpect(jsonPath("$.details.kind").value("NOT_SUSPENDED"));
        assertThat(service.admissionGate().suspended()).isFalse();

        // -- A successful suspend to have an active gate for the 409 conflict cases.
        MvcResult suspended = mockMvc.perform(post(GATE + "/suspend")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"" + REASON + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.suspended").value(true))
                .andReturn();
        String token = jsonText(suspended, "suspensionId");
        String suspendedAt = jsonText(suspended, "suspendedAt");
        JobAdmissionGateResponse active = new JobAdmissionGateResponse(
                true, token, Instant.parse(suspendedAt), REASON);
        assertThat(service.admissionGate()).isEqualTo(active);

        // -- 409 ALREADY_SUSPENDED: a second suspend changes nothing.
        MvcResult duplicate = mockMvc.perform(post(GATE + "/suspend")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"second\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("JOB_ADMISSION_GATE_CONFLICT"))
                .andExpect(jsonPath("$.details.kind").value("ALREADY_SUSPENDED"))
                .andExpect(jsonPath("$.details.suspendedAt").value(suspendedAt))
                .andReturn();
        assertThat(fieldNames(jsonDetails(duplicate))).containsExactlyInAnyOrder("kind",
                "suspendedAt");
        assertThat(duplicate.getResponse().getContentAsString()).doesNotContain(token);
        assertThat(service.admissionGate()).isEqualTo(active);

        // -- 409 TOKEN_MISMATCH: a stale token leaves the active suspension in place.
        MvcResult mismatch = mockMvc.perform(post(GATE + "/resume")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"suspensionId\":\"stale-token\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("JOB_ADMISSION_GATE_CONFLICT"))
                .andExpect(jsonPath("$.details.kind").value("TOKEN_MISMATCH"))
                .andExpect(jsonPath("$.details.suspendedAt").value(suspendedAt))
                .andReturn();
        assertThat(fieldNames(jsonDetails(mismatch))).containsExactlyInAnyOrder("kind",
                "suspendedAt");
        assertThat(mismatch.getResponse().getContentAsString()).doesNotContain(token);
        assertThat(service.admissionGate()).isEqualTo(active);

        // -- The exact token reopens the gate, and the released token can never be replayed.
        mockMvc.perform(post(GATE + "/resume").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"suspensionId\":\"" + token + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.suspended").value(false));
        mockMvc.perform(post(GATE + "/resume").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"suspensionId\":\"" + token + "\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("JOB_ADMISSION_GATE_CONFLICT"))
                .andExpect(jsonPath("$.details.kind").value("NOT_SUSPENDED"))
                .andExpect(jsonPath("$.details.suspendedAt").doesNotExist());

        // No refused or accepted gate move touched a job row or wrote a journal entry.
        assertThat(service.listJobs(null, 100)).isEqualTo(jobsBefore);
        assertThat(service.admissionGate()).isEqualTo(
                new JobAdmissionGateResponse(false, null, null, null));
        assertThat(journal.list(500, null)).isEmpty();
    }

    /**
     * DOD-01 / DOD-02 / REQ-02: while the gate is closed every admission route answers {@code 409
     * JOB_ADMISSION_SUSPENDED} with {@code details.suspendedAt} only - never the release token and
     * never the operator reason - and the job registry, the counters and the audit journal are
     * byte-identical afterwards.
     */
    @Test
    @DisplayName("REQ-02/DOD-01: a closed gate refuses submit, retry, retry-failed and redrive over HTTP")
    void suspendedGateRefusesEveryAdmissionRouteOverHttp() throws Exception {
        // Row R: FAILED on attempt 1 of 2, so POST /{jobId}/retry is legal.
        crypto.wholeAttemptFault("retryme", 2);
        String idR = jsonText(submit("k-retry", "retryme"), "jobId");
        assertThat(awaitStatus(idR, JobStatus.FAILED).attempt()).isEqualTo(1);

        // Row F: one item fails at item level, so the job is FAILED/BATCH_ITEM_HASH_FAILED on
        // attempt 1 with recorded failed items - the exactly retry-failed-eligible shape.
        crypto.itemFault("rehashme", 1);
        String idF = jsonText(submit("k-rehash", "rehashme"), "jobId");
        BatchHashJobResponse rehashable = awaitStatus(idF, JobStatus.FAILED);
        assertThat(rehashable.attempt()).isEqualTo(1);
        assertThat(rehashable.failedItems()).isNotEmpty();

        // Row D: the whole attempt budget is spent through the retry route, so redrive is legal.
        crypto.wholeAttemptFault("redriveme", MAX_ATTEMPTS);
        String idD = jsonText(submit("k-redrive", "redriveme"), "jobId");
        assertThat(awaitStatus(idD, JobStatus.FAILED).attempt()).isEqualTo(1);
        mockMvc.perform(post(JOBS + "/" + idD + "/retry"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.status").value("QUEUED"));
        assertThat(awaitStatus(idD, JobStatus.FAILED).attempt()).isEqualTo(MAX_ATTEMPTS);

        List<BatchHashJobResponse> jobsBefore = service.listJobs(null, 100);
        List<AuditEntry> journalBefore = journal.list(500, null);
        assertThat(jobsBefore).hasSize(3);
        assertThat(journalBefore).isNotEmpty();

        // -- The operator closes the gate.
        MvcResult suspended = mockMvc.perform(post(GATE + "/suspend")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"" + REASON + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String token = jsonText(suspended, "suspensionId");
        String suspendedAt = jsonText(suspended, "suspendedAt");

        // 1. A new submission is refused: no job row, no journal entry, no quota charge.
        MvcResult refusedSubmit = mockMvc.perform(post(JOBS + "/hash")
                        .contentType(MediaType.APPLICATION_JSON)
                        .with(request -> {
                            request.setRemoteAddr(CLIENT);
                            return request;
                        })
                        .content(hashBody("k-new", "blocked")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("JOB_ADMISSION_SUSPENDED"))
                .andExpect(jsonPath("$.details.suspendedAt").value(suspendedAt))
                .andReturn();
        assertThat(fieldNames(jsonDetails(refusedSubmit))).containsExactly("suspendedAt");
        assertThat(refusedSubmit.getResponse().getContentAsString())
                .doesNotContain(token)
                .doesNotContain(REASON);

        // 2. A manual retry of the FAILED row is refused.
        MvcResult refusedRetry = mockMvc.perform(post(JOBS + "/" + idR + "/retry"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("JOB_ADMISSION_SUSPENDED"))
                .andExpect(jsonPath("$.details.suspendedAt").value(suspendedAt))
                .andReturn();
        assertThat(fieldNames(jsonDetails(refusedRetry))).containsExactly("suspendedAt");

        // 3. A retry-failed of the item-failure row is refused.
        mockMvc.perform(post(JOBS + "/" + idF + "/retry-failed")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedAttempt\":1}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("JOB_ADMISSION_SUSPENDED"))
                .andExpect(jsonPath("$.details.suspendedAt").value(suspendedAt));

        // 4. A redrive of the exhausted row is refused.
        mockMvc.perform(post(JOBS + "/" + idD + "/redrive")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedAttempt\":" + MAX_ATTEMPTS + "}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("JOB_ADMISSION_SUSPENDED"))
                .andExpect(jsonPath("$.details.suspendedAt").value(suspendedAt));

        // Nothing was created and nothing moved.
        assertThat(service.listJobs(null, 100)).isEqualTo(jobsBefore);
        assertThat(journal.list(500, null)).isEqualTo(journalBefore);
        assertThat(service.getJob(idR)).isEqualTo(jobsBefore.stream()
                .filter(job -> job.jobId().equals(idR)).findFirst().orElseThrow());
        assertThat(service.getJob(idF)).isEqualTo(rehashable);
        assertThat(service.activeJobsForClient(CLIENT)).isZero();

        // -- 200: resume admits the retry again, so a closed gate only ever paused admissions.
        mockMvc.perform(post(GATE + "/resume").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"suspensionId\":\"" + token + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.suspended").value(false));
        mockMvc.perform(post(JOBS + "/" + idR + "/retry"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.status").value("QUEUED"))
                .andExpect(jsonPath("$.data.attempt").value(2));
        assertThat(awaitStatus(idR, JobStatus.FAILED).attempt()).isEqualTo(2);
    }

    /**
     * DOD-01 / DOD-02 / REQ-02: a new submit behind a closed gate answers {@code 409
     * JOB_ADMISSION_SUSPENDED} with {@code details.suspendedAt} only - never the release token
     * and never the operator reason - and creates no job row, charges no quota and writes no
     * journal entry; once resumed, the same submit is accepted.
     */
    @Test
    @DisplayName("REQ-02/DOD-01: a refused submit answers the 409 JOB_ADMISSION_SUSPENDED envelope")
    void refusedSubmitAnswers409JobAdmissionSuspendedEnvelope() throws Exception {
        MvcResult suspended = mockMvc.perform(post(GATE + "/suspend")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"" + REASON + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String token = jsonText(suspended, "suspensionId");
        String suspendedAt = jsonText(suspended, "suspendedAt");
        List<BatchHashJobResponse> jobsBefore = service.listJobs(null, 100);
        List<AuditEntry> journalBefore = journal.list(500, null);

        MvcResult refused = mockMvc.perform(post(JOBS + "/hash")
                        .contentType(MediaType.APPLICATION_JSON)
                        .with(request -> {
                            request.setRemoteAddr(CLIENT);
                            return request;
                        })
                        .content(hashBody("k-refused", "blocked")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("JOB_ADMISSION_SUSPENDED"))
                .andExpect(jsonPath("$.message").exists())
                .andExpect(jsonPath("$.details.suspendedAt").value(suspendedAt))
                .andReturn();

        // The envelope leaks neither the release token nor the operator reason.
        assertThat(fieldNames(jsonDetails(refused))).containsExactly("suspendedAt");
        assertThat(refused.getResponse().getContentAsString())
                .doesNotContain(token)
                .doesNotContain(REASON);

        // Refused before any admission: no job row, no idempotency row, no quota charge, no journal.
        assertThat(service.listJobs(null, 100)).isEqualTo(jobsBefore).isEmpty();
        assertThat(service.activeJobsForClient(CLIENT)).isZero();
        assertThat(service.reservedCapacityForTests()).isZero();
        assertThat(service.runningJobsTotalForTests()).isZero();
        assertThat(journal.list(500, null)).isEqualTo(journalBefore).isEmpty();

        // -- Resume: the identical submit is admitted, so the gate only ever paused admissions.
        mockMvc.perform(post(GATE + "/resume").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"suspensionId\":\"" + token + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.suspended").value(false));
        String jobId = jsonText(submit("k-refused", "blocked"), "jobId");
        assertThat(awaitStatus(jobId, JobStatus.COMPLETED).status())
                .isEqualTo(JobStatus.COMPLETED);
    }

    /**
     * DOD-04 / REQ-01 / REQ-06: the literal {@code /admission-gate} segment is served by
     * {@link JobAdmissionGateController} and is never swallowed by {@code GET /{jobId}} or by
     * {@code POST /{jobId}/...} on {@link BatchJobController}, which is registered first.
     */
    @Test
    @DisplayName("REQ-01/DOD-04: the literal /admission-gate route is not shadowed by GET /{jobId}")
    void admissionGateLiteralPathIsNotShadowedByJobIdRoute() throws Exception {
        // A real job makes the sibling template route concrete: 200 for a known id, 404 otherwise.
        String jobId = jsonText(submit("k-live", "shadowcheck"), "jobId");
        assertThat(awaitStatus(jobId, JobStatus.COMPLETED).status()).isEqualTo(JobStatus.COMPLETED);
        mockMvc.perform(get(JOBS + "/" + jobId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.jobId").value(jobId))
                .andExpect(jsonPath("$.data.status").value("COMPLETED"));
        mockMvc.perform(get(JOBS + "/no-such-job"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("JOB_NOT_FOUND"));

        // GET /admission-gate answers the gate snapshot: not JOB_NOT_FOUND, not a job row.
        MvcResult gate = mockMvc.perform(get(GATE))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.suspended").value(false))
                .andExpect(jsonPath("$.data.jobId").doesNotExist())
                .andReturn();
        assertThat(fieldNames(jsonData(gate))).contains("suspended");

        // The two POST moves resolve to their own literal handlers, not to POST /{jobId}/... and
        // not to a JOB_NOT_FOUND lookup of the literal segment as a job id.
        MvcResult suspended = mockMvc.perform(post(GATE + "/suspend")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"" + REASON + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.suspended").value(true))
                .andReturn();
        String token = jsonText(suspended, "suspensionId");

        // While gated, GET /admission-gate still reports the gate and GET /{jobId} still works.
        mockMvc.perform(get(GATE))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.suspensionId").value(token));
        mockMvc.perform(get(JOBS + "/" + jobId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.jobId").value(jobId));

        mockMvc.perform(post(GATE + "/resume").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"suspensionId\":\"" + token + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.suspended").value(false));

        // The literal segment was never registered as a job id and the registry holds one row.
        assertThat(service.listJobs(null, 100)).hasSize(1);
    }

    // ---------------------------------------------------------------------
    //  Harness
    // ---------------------------------------------------------------------

    private static String hashBody(String key, String item) {
        return "{\"algorithm\":\"SHA-256\",\"items\":[\"" + item + "\"],"
                + "\"idempotencyKey\":\"" + key + "\"}";
    }

    private MvcResult submit(String key, String item) throws Exception {
        return mockMvc.perform(post(JOBS + "/hash").contentType(MediaType.APPLICATION_JSON)
                        .with(request -> {
                            request.setRemoteAddr(CLIENT);
                            return request;
                        })
                        .content(hashBody(key, item)))
                .andExpect(status().isAccepted())
                .andReturn();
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

    private JsonNode jsonOf(MvcResult result) throws Exception {
        return objectMapper.readTree(result.getResponse().getContentAsString());
    }

    private JsonNode jsonData(MvcResult result) throws Exception {
        return jsonOf(result).get("data");
    }

    private JsonNode jsonDetails(MvcResult result) throws Exception {
        return jsonOf(result).get("details");
    }

    private String jsonText(MvcResult result, String field) throws Exception {
        JsonNode node = jsonData(result).get(field);
        return node == null ? null : node.asText();
    }

    /**
     * Hashing stub that can abort a whole attempt or fail a single item a bounded number of times,
     * so a FAILED job of the retry, retry-failed or redrive shape can be built deterministically.
     */
    private static final class GateCryptoService extends CryptoService {

        private final Map<String, AtomicInteger> attemptFaults = new ConcurrentHashMap<>();
        private final Map<String, AtomicInteger> itemFaults = new ConcurrentHashMap<>();

        /** The next {@code times} hashes of {@code item} abort the whole attempt. */
        private void wholeAttemptFault(String item, int times) {
            attemptFaults.put(item, new AtomicInteger(times));
        }

        /** The next {@code times} hashes of {@code item} fail that item only. */
        private void itemFault(String item, int times) {
            itemFaults.put(item, new AtomicInteger(times));
        }

        @Override
        public HashResponse hash(HashRequest request) {
            String content = request.content();
            AtomicInteger aborts = attemptFaults.get(content);
            if (aborts != null && aborts.getAndUpdate(n -> n > 0 ? n - 1 : 0) > 0) {
                throw new WholeAttemptFault("transient hashing failure for " + content);
            }
            AtomicInteger failures = itemFaults.get(content);
            if (failures != null && failures.getAndUpdate(n -> n > 0 ? n - 1 : 0) > 0) {
                throw new IllegalStateException("transient item failure for " + content);
            }
            return super.hash(request);
        }
    }

    /**
     * The whole-attempt fault the stub raises as an unchecked {@link Error}: it reaches the
     * worker's outer fence and fails the whole attempt (an item-level {@link RuntimeException}
     * would instead be recorded as that item's own failure).
     */
    private static final class WholeAttemptFault extends Error {

        private WholeAttemptFault(String message) {
            super(message);
        }
    }
}
