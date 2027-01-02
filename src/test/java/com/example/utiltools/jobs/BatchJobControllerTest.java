package com.example.utiltools.jobs;

import com.example.utiltools.common.GlobalExceptionHandler;
import com.example.utiltools.crypto.dto.HashRequest;
import com.example.utiltools.crypto.dto.HashResponse;
import com.example.utiltools.crypto.service.CryptoService;
import com.example.utiltools.ratelimit.ClientKeyResolver;
import com.example.utiltools.ratelimit.RateLimitProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.Trigger;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.test.web.servlet.MvcResult;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Delayed;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

// The application class carries @EnableScheduling; in this slice the startup sweep of the
// @Scheduled evictExpiredJobs()/reapExpiredExecutions() would run on a background thread and could
// land between doReturn(...).when(spy) and the request, hijacking the recorded stubbing
// (Mockito CannotStubVoidMethodWithReturnValue) and letting the real getJob answer 404.
// A scheduler bean that never runs a task keeps this slice deterministic.
@WebMvcTest(BatchJobController.class)
@EnableConfigurationProperties(RateLimitProperties.class)
@Import({BatchHashJobService.class, CryptoService.class, GlobalExceptionHandler.class,
        BatchJobControllerTest.ClockConfig.class})
class BatchJobControllerTest {

    /** The application-wide clock (see {@code RateLimitConfig}); slices need their own. */
    @TestConfiguration
    static class ClockConfig {

        @Bean
        Clock clock() {
            return Clock.systemUTC();
        }

        /** Accepts every scheduled registration and never executes it (see class comment). */
        @Bean
        TaskScheduler noOpTaskScheduler() {
            return new NoOpTaskScheduler();
        }
    }

    static final class NoOpTaskScheduler implements TaskScheduler {

        private static final ScheduledFuture<?> NEVER = new ScheduledFuture<>() {
            @Override
            public long getDelay(TimeUnit unit) {
                return Long.MAX_VALUE;
            }

            @Override
            public int compareTo(Delayed other) {
                return 0;
            }

            @Override
            public boolean cancel(boolean mayInterruptIfRunning) {
                return true;
            }

            @Override
            public boolean isCancelled() {
                return false;
            }

            @Override
            public boolean isDone() {
                return false;
            }

            @Override
            public Object get() {
                throw new UnsupportedOperationException("no-op scheduler");
            }

            @Override
            public Object get(long timeout, TimeUnit unit) {
                throw new UnsupportedOperationException("no-op scheduler");
            }
        };

        @Override
        public ScheduledFuture<?> schedule(Runnable task, Trigger trigger) {
            return NEVER;
        }

        @Override
        public ScheduledFuture<?> schedule(Runnable task, Instant startTime) {
            return NEVER;
        }

        @Override
        public ScheduledFuture<?> scheduleAtFixedRate(Runnable task, Instant startTime, Duration period) {
            return NEVER;
        }

        @Override
        public ScheduledFuture<?> scheduleAtFixedRate(Runnable task, Duration period) {
            return NEVER;
        }

        @Override
        public ScheduledFuture<?> scheduleWithFixedDelay(Runnable task, Instant startTime, Duration delay) {
            return NEVER;
        }

        @Override
        public ScheduledFuture<?> scheduleWithFixedDelay(Runnable task, Duration delay) {
            return NEVER;
        }

        @Override
        @SuppressWarnings("deprecation")
        public Clock getClock() {
            return Clock.systemUTC();
        }
    }

    @Autowired
    private MockMvc mockMvc;

    @MockitoSpyBean
    private BatchHashJobService jobService;

    @Test
    @DisplayName("POST /api/v1/utils/jobs/hash - should return 202 with a jobId")
    void shouldReturn202WithJobId() throws Exception {
        String body = """
                {
                    "algorithm": "SHA-256",
                    "items": ["alpha", "beta"],
                    "idempotencyKey": "controller-key"
                }
                """;

        mockMvc.perform(post("/api/v1/utils/jobs/hash")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.jobId").isNotEmpty())
                .andExpect(jsonPath("$.data.status").value("QUEUED"))
                .andExpect(jsonPath("$.data.itemCount").value(2));
    }

    @Test
    @DisplayName("POST /api/v1/utils/jobs/hash - should reject blank items with 400")
    void shouldReturn400WhenItemsBlank() throws Exception {
        String body = """
                {
                    "algorithm": "SHA-256",
                    "items": [""]
                }
                """;

        mockMvc.perform(post("/api/v1/utils/jobs/hash")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details").isArray());
    }

    @Test
    @DisplayName("GET /api/v1/utils/jobs/{jobId} - should return 404 for an unknown job id")
    void shouldReturn404ForUnknownJobId() throws Exception {
        mockMvc.perform(get("/api/v1/utils/jobs/does-not-exist"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("JOB_NOT_FOUND"));
    }

    /**
     * DOD-01 / REQ-02 / REQ-05: the new operator route answers 200 with the aggregate projection and
     * is a pure read - the registry size and a representative row snapshot (the single-job GET body)
     * are byte-identical before and after the call.
     */
    @Test
    @DisplayName("GET /api/v1/utils/jobs/quarantine-status - should report the aggregate and mutate nothing")
    void quarantineStatusReportsAggregateAndMutatesNothing() throws Exception {
        String jobId = com.jayway.jsonpath.JsonPath.read(mockMvc.perform(post("/api/v1/utils/jobs/hash")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"algorithm": "SHA-256", "items": ["alpha"]}
                                """))
                .andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString(), "$.data.jobId");
        awaitStatus(jobService, jobId, JobStatus.COMPLETED);
        assertThat(jobService.getJob(jobId).status()).isEqualTo(JobStatus.COMPLETED);

        List<BatchHashJobResponse> registryBefore =
                jobService.listJobs(null, BatchHashJobService.MAX_LIST_LIMIT);
        String rowSnapshotBefore = com.jayway.jsonpath.JsonPath.read(
                mockMvc.perform(get("/api/v1/utils/jobs/{jobId}", jobId))
                        .andExpect(status().isOk())
                        .andReturn().getResponse().getContentAsString(), "$.data").toString();

        mockMvc.perform(get("/api/v1/utils/jobs/quarantine-status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.maxAutoFailovers").isNumber())
                .andExpect(jsonPath("$.data.autoFailoverEnabled").isBoolean())
                .andExpect(jsonPath("$.data.autoFailoverExhaustedCount").value(0))
                .andExpect(jsonPath("$.data.failedLeaseExpiredCount").value(0))
                .andExpect(jsonPath("$.data.queuedCount").isNumber())
                .andExpect(jsonPath("$.data.retainedJobCount").value(registryBefore.size()));

        List<BatchHashJobResponse> registryAfter =
                jobService.listJobs(null, BatchHashJobService.MAX_LIST_LIMIT);
        assertThat(registryAfter).isEqualTo(registryBefore);
        assertThat(com.jayway.jsonpath.JsonPath.read(
                mockMvc.perform(get("/api/v1/utils/jobs/{jobId}", jobId))
                        .andExpect(status().isOk())
                        .andReturn().getResponse().getContentAsString(), "$.data").toString())
                .isEqualTo(rowSnapshotBefore);
    }

    /**
     * DOD-02 / REQ-02 / DOD-15: the literal mapping wins over {@code @GetMapping("/{jobId}")} with a
     * live row in the registry (a template capture would answer 404 JOB_NOT_FOUND), and the payload
     * carries counts only - no job-snapshot key leaks through.
     */
    @Test
    @DisplayName("GET /api/v1/utils/jobs/quarantine-status - should not be shadowed by the {jobId} route")
    void quarantineStatusIsNotShadowedByJobIdRoute() throws Exception {
        String jobId = com.jayway.jsonpath.JsonPath.read(mockMvc.perform(post("/api/v1/utils/jobs/hash")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"algorithm": "SHA-256", "items": ["bravo"]}
                                """))
                .andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString(), "$.data.jobId");
        awaitStatus(jobService, jobId, JobStatus.COMPLETED);
        int registrySize = jobService.listJobs(null, BatchHashJobService.MAX_LIST_LIMIT).size();
        assertThat(registrySize).isGreaterThanOrEqualTo(1);

        mockMvc.perform(get("/api/v1/utils/jobs/quarantine-status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.retainedJobCount").value(registrySize))
                .andExpect(jsonPath("$.data.jobId").doesNotExist())
                .andExpect(jsonPath("$.data.status").doesNotExist())
                .andExpect(jsonPath("$.data.id").doesNotExist())
                .andExpect(jsonPath("$.error").doesNotExist());
    }

    /**
     * DOD-02 / REQ-02: the route projects the record's seven fields onto the documented JSON names and
     * drives no mutation of the job machine - it never submits, retries, cancels, evicts or reaps.
     */
    @Test
    @DisplayName("GET /api/v1/utils/jobs/quarantine-status - should project every field and touch no mutating path")
    void shouldProjectJobsQuarantineStatusWithoutMutating() throws Exception {
        doReturn(new JobsQuarantineStatusResponse(3, true, 2, 1, 4, 7))
                .when(jobService).quarantineStatus();

        mockMvc.perform(get("/api/v1/utils/jobs/quarantine-status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.maxAutoFailovers").value(3))
                .andExpect(jsonPath("$.data.autoFailoverEnabled").value(true))
                .andExpect(jsonPath("$.data.autoFailoverExhaustedCount").value(2))
                .andExpect(jsonPath("$.data.failedLeaseExpiredCount").value(1))
                .andExpect(jsonPath("$.data.queuedCount").value(4))
                .andExpect(jsonPath("$.data.retainedJobCount").value(7));

        verify(jobService, times(1)).quarantineStatus();
        verify(jobService, never()).submit(any(BatchHashRequest.class), anyString());
        verify(jobService, never()).retry(anyString());
        verify(jobService, never()).cancel(anyString());
        verify(jobService, never()).evictExpiredJobs(any());
        verify(jobService, never()).reapExpiredExecutions(any());
    }

    @Test
    @DisplayName("POST /api/v1/utils/jobs/hash - should map a full queue to 429 QUEUE_FULL")
    void shouldReturn429WhenQueueFull() throws Exception {
        doThrow(new JobQueueFullException("Hash job queue is full (worker-count=2, queue-capacity=100); retry after capacity frees"))
                .when(jobService).submit(any(BatchHashRequest.class), anyString());

        String body = """
                {
                    "algorithm": "SHA-256",
                    "items": ["alpha"]
                }
                """;

        mockMvc.perform(post("/api/v1/utils/jobs/hash")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("QUEUE_FULL"));
    }

    @Test
    @DisplayName("POST /api/v1/utils/jobs/hash - reused key with a different body is 409 IDEMPOTENCY_CONFLICT")
    void shouldReturn409WhenIdempotencyKeyReusedWithDifferentBody() throws Exception {
        String acceptedBody = """
                {
                    "algorithm": "SHA-256",
                    "items": ["alpha"],
                    "idempotencyKey": "controller-conflict-key"
                }
                """;
        String conflictingBody = """
                {
                    "algorithm": "SHA-256",
                    "items": ["gamma"],
                    "idempotencyKey": "controller-conflict-key"
                }
                """;

        MvcResult accepted = mockMvc.perform(post("/api/v1/utils/jobs/hash")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(acceptedBody))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.jobId").isNotEmpty())
                .andReturn();
        String jobId = com.jayway.jsonpath.JsonPath.read(accepted.getResponse().getContentAsString(),
                "$.data.jobId");

        mockMvc.perform(post("/api/v1/utils/jobs/hash")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(conflictingBody))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("IDEMPOTENCY_CONFLICT"))
                .andExpect(jsonPath("$.message",
                        org.hamcrest.Matchers.containsString("controller-conflict-key")))
                .andExpect(jsonPath("$.details.idempotencyKey").value("controller-conflict-key"))
                .andExpect(jsonPath("$.details.existingJobId").value(jobId));
    }

    @Test
    @DisplayName("POST /api/v1/utils/jobs/hash - identical retry still returns 202 with the same jobId")
    void shouldReturn202WithSameJobIdForIdenticalRetry() throws Exception {
        String body = """
                {
                    "algorithm": "SHA-256",
                    "items": ["alpha", "beta"],
                    "secretKey": "s3cret",
                    "idempotencyKey": "controller-identical-key"
                }
                """;

        MvcResult first = mockMvc.perform(post("/api/v1/utils/jobs/hash")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.itemCount").value(2))
                .andReturn();
        String jobId = com.jayway.jsonpath.JsonPath.read(first.getResponse().getContentAsString(),
                "$.data.jobId");

        MvcResult retry = mockMvc.perform(post("/api/v1/utils/jobs/hash")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isAccepted())
                .andReturn();

        String retryJobId = com.jayway.jsonpath.JsonPath.read(retry.getResponse().getContentAsString(),
                "$.data.jobId");
        assertThat(retryJobId).isEqualTo(jobId);
    }

    @Test
    @DisplayName("DELETE /api/v1/utils/jobs/{jobId} - should return 200 with the CANCELLED snapshot")
    void shouldReturn200WhenCancellingQueuedJob() throws Exception {
        Instant createdAt = Instant.parse("2026-11-06T10:00:00Z");
        Instant completedAt = Instant.parse("2026-11-06T10:00:01Z");
        BatchHashJobResponse cancelled = new BatchHashJobResponse("job-cancelled-1", "controller-cancel-key",
                JobStatus.CANCELLED, 2, null, null, createdAt, null, completedAt, 1, 3,
                List.of(new JobAttempt(1, JobStatus.CANCELLED, null, completedAt, null)));
        doReturn(cancelled).when(jobService).cancel("job-cancelled-1");
        doReturn(cancelled).when(jobService).getJob("job-cancelled-1");

        mockMvc.perform(delete("/api/v1/utils/jobs/job-cancelled-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.message").value("Job cancelled"))
                .andExpect(jsonPath("$.data.jobId").value("job-cancelled-1"))
                .andExpect(jsonPath("$.data.status").value("CANCELLED"))
                .andExpect(jsonPath("$.data.completedAt").isNotEmpty())
                .andExpect(jsonPath("$.data.itemCount").value(2))
                .andExpect(jsonPath("$.data.startedAt").doesNotExist())
                .andExpect(jsonPath("$.data.results").doesNotExist());

        // Polling afterwards returns the very same cancelled snapshot.
        mockMvc.perform(get("/api/v1/utils/jobs/job-cancelled-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.jobId").value("job-cancelled-1"))
                .andExpect(jsonPath("$.data.status").value("CANCELLED"))
                .andExpect(jsonPath("$.data.completedAt").value("2026-11-06T10:00:01Z"))
                .andExpect(jsonPath("$.data.results").doesNotExist());
    }

    @Test
    @DisplayName("DELETE /api/v1/utils/jobs/{jobId} - should return 200 CANCELLING when cancelling a RUNNING job")
    void shouldReturn200WithCancellingWhenCancellingRunningJob() throws Exception {
        Instant createdAt = Instant.parse("2026-11-06T10:00:00Z");
        Instant startedAt = Instant.parse("2026-11-06T10:00:01Z");
        Instant completedAt = Instant.parse("2026-11-06T10:00:05Z");
        BatchHashJobResponse cancelling = new BatchHashJobResponse("job-running-2", "controller-cancel-key",
                JobStatus.CANCELLING, 2, null, null, createdAt, startedAt, null, 1, 3,
                List.of(new JobAttempt(1, JobStatus.CANCELLING, startedAt, null, null)));
        BatchHashJobResponse cancelled = new BatchHashJobResponse("job-running-2", "controller-cancel-key",
                JobStatus.CANCELLED, 2, null, null, createdAt, startedAt, completedAt, 1, 3,
                List.of(new JobAttempt(1, JobStatus.CANCELLED, startedAt, completedAt, null)));
        doReturn(cancelling).when(jobService).cancel("job-running-2");
        doReturn(cancelled).when(jobService).getJob("job-running-2");

        mockMvc.perform(delete("/api/v1/utils/jobs/job-running-2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.message").value("Job cancelled"))
                .andExpect(jsonPath("$.data.jobId").value("job-running-2"))
                .andExpect(jsonPath("$.data.status").value("CANCELLING"))
                .andExpect(jsonPath("$.data.completedAt").doesNotExist())
                .andExpect(jsonPath("$.data.completedItems").value(0))
                .andExpect(jsonPath("$.data.results").doesNotExist());
        // A repeated DELETE is idempotent: same snapshot, same 200.
        mockMvc.perform(delete("/api/v1/utils/jobs/job-running-2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("CANCELLING"));

        // Once the worker hits its checkpoint the poll projects the terminal CANCELLED snapshot.
        mockMvc.perform(get("/api/v1/utils/jobs/job-running-2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("CANCELLED"))
                .andExpect(jsonPath("$.data.completedAt").value("2026-11-06T10:00:05Z"))
                .andExpect(jsonPath("$.data.completedItems").value(0))
                .andExpect(jsonPath("$.data.results").doesNotExist());
        verify(jobService, times(2)).cancel("job-running-2");
    }

    @Test
    @DisplayName("DELETE /api/v1/utils/jobs/{jobId} - should map cancelling a COMPLETED job to 409 JOB_CANCELLATION_CONFLICT")
    void shouldReturn409WhenCancellationConflicts() throws Exception {
        doThrow(new JobCancellationConflictException("job-completed-9", JobStatus.COMPLETED))
                .when(jobService).cancel("job-completed-9");

        mockMvc.perform(delete("/api/v1/utils/jobs/job-completed-9"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("JOB_CANCELLATION_CONFLICT"))
                .andExpect(jsonPath("$.details.jobId").value("job-completed-9"))
                .andExpect(jsonPath("$.details.status").value("COMPLETED"));
    }

    @Test
    @DisplayName("DELETE /api/v1/utils/jobs/{jobId} - should return 404 JOB_NOT_FOUND for an unknown job id")
    void shouldReturn404WhenCancellingUnknownJob() throws Exception {
        mockMvc.perform(delete("/api/v1/utils/jobs/does-not-exist"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("JOB_NOT_FOUND"));
    }

    @Test
    @DisplayName("POST /api/v1/utils/jobs/{jobId}/retry - should return 202 with the requeued snapshot")
    void shouldReturn202WhenRetryingFailedJob() throws Exception {
        Instant createdAt = Instant.parse("2026-11-06T10:00:00Z");
        Instant failedAt = Instant.parse("2026-11-06T10:00:02Z");
        BatchHashJobResponse requeued = new BatchHashJobResponse("job-failed-1", "controller-retry-key",
                JobStatus.QUEUED, 2, null, null, createdAt, null, null, 2, 3,
                List.of(new JobAttempt(1, JobStatus.FAILED, createdAt, failedAt, "IllegalStateException: boom")));
        doReturn(requeued).when(jobService).retry("job-failed-1");

        mockMvc.perform(post("/api/v1/utils/jobs/job-failed-1/retry"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.message").value("Job retried"))
                .andExpect(jsonPath("$.data.jobId").value("job-failed-1"))
                .andExpect(jsonPath("$.data.idempotencyKey").value("controller-retry-key"))
                .andExpect(jsonPath("$.data.status").value("QUEUED"))
                .andExpect(jsonPath("$.data.attempt").value(2))
                .andExpect(jsonPath("$.data.maxAttempts").value(3))
                .andExpect(jsonPath("$.data.attempts[0].attempt").value(1))
                .andExpect(jsonPath("$.data.attempts[0].status").value("FAILED"))
                .andExpect(jsonPath("$.data.attempts[0].error").value("IllegalStateException: boom"));
    }

    @Test
    @DisplayName("POST /api/v1/utils/jobs/{jobId}/retry - should map a conflict to 409 JOB_RETRY_CONFLICT")
    void shouldReturn409WhenRetryConflicts() throws Exception {
        doThrow(new JobRetryConflictException("job-running-1", JobStatus.RUNNING, 1, 3))
                .when(jobService).retry("job-running-1");

        mockMvc.perform(post("/api/v1/utils/jobs/job-running-1/retry"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("JOB_RETRY_CONFLICT"))
                .andExpect(jsonPath("$.details.jobId").value("job-running-1"))
                .andExpect(jsonPath("$.details.status").value("RUNNING"))
                .andExpect(jsonPath("$.details.attempt").value(1))
                .andExpect(jsonPath("$.details.maxAttempts").value(3));
    }

    @Test
    @DisplayName("POST /api/v1/utils/jobs/{jobId}/retry - should return 404 JOB_NOT_FOUND for an unknown job id")
    void shouldReturn404WhenRetryingUnknownJob() throws Exception {
        mockMvc.perform(post("/api/v1/utils/jobs/does-not-exist/retry"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("JOB_NOT_FOUND"));
    }

    /** DOD-05 / REQ-01: the rehash route answers 202 with the requeued attempt+1 snapshot. */
    @Test
    @DisplayName("POST /api/v1/utils/jobs/{jobId}/retry-failed - should return 202 with the requeued snapshot")
    void shouldReturn202WhenRehashingFailedItems() throws Exception {
        Instant createdAt = Instant.parse("2026-11-06T10:00:00Z");
        Instant failedAt = Instant.parse("2026-11-06T10:00:02Z");
        BatchHashJobResponse requeued = new BatchHashJobResponse("job-failed-items", "controller-rehash-key",
                JobStatus.QUEUED, 2, null, null, createdAt, null, null, 2, 3,
                List.of(new JobAttempt(1, JobStatus.FAILED, createdAt, failedAt, "BATCH_ITEM_HASH_FAILED")));
        doReturn(requeued).when(jobService).retryFailedItems("job-failed-items", 1);

        mockMvc.perform(post("/api/v1/utils/jobs/job-failed-items/retry-failed")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"expectedAttempt": 1}
                                """))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.message").value("Job failed items requeued"))
                .andExpect(jsonPath("$.data.jobId").value("job-failed-items"))
                .andExpect(jsonPath("$.data.idempotencyKey").value("controller-rehash-key"))
                .andExpect(jsonPath("$.data.status").value("QUEUED"))
                .andExpect(jsonPath("$.data.attempt").value(2))
                .andExpect(jsonPath("$.data.attempts[0].status").value("FAILED"))
                .andExpect(jsonPath("$.data.attempts[0].error").value("BATCH_ITEM_HASH_FAILED"));
        verify(jobService).retryFailedItems("job-failed-items", 1);
    }

    /** DOD-06 / REQ-02: a stale fence or an ineligible generation is 409 JOB_RETRY_CONFLICT. */
    @Test
    @DisplayName("POST /api/v1/utils/jobs/{jobId}/retry-failed - should map a conflict to 409 JOB_RETRY_CONFLICT")
    void shouldReturn409WhenRehashConflicts() throws Exception {
        doThrow(new JobRetryConflictException("job-stale-fence", JobStatus.FAILED, 2, 3))
                .when(jobService).retryFailedItems("job-stale-fence", 1);

        mockMvc.perform(post("/api/v1/utils/jobs/job-stale-fence/retry-failed")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"expectedAttempt": 1}
                                """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("JOB_RETRY_CONFLICT"))
                .andExpect(jsonPath("$.details.jobId").value("job-stale-fence"))
                .andExpect(jsonPath("$.details.status").value("FAILED"))
                .andExpect(jsonPath("$.details.attempt").value(2))
                .andExpect(jsonPath("$.details.maxAttempts").value(3));
    }

    /** DOD-06 / REQ-02: an unknown or evicted id is 404 JOB_NOT_FOUND and never reaches the fence. */
    @Test
    @DisplayName("POST /api/v1/utils/jobs/{jobId}/retry-failed - should return 404 JOB_NOT_FOUND for an unknown id")
    void shouldReturn404WhenRehashingUnknownJob() throws Exception {
        doThrow(new JobNotFoundException("does-not-exist"))
                .when(jobService).retryFailedItems("does-not-exist", 2);

        mockMvc.perform(post("/api/v1/utils/jobs/does-not-exist/retry-failed")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"expectedAttempt": 2}
                                """))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("JOB_NOT_FOUND"));
    }

    /** DOD-06 / REQ-01: expectedAttempt is required and must be at least 1; both are 400. */
    @Test
    @DisplayName("POST /api/v1/utils/jobs/{jobId}/retry-failed - a missing or non-positive fence is 400")
    void shouldReturn400WhenExpectedAttemptIsMissingOrNonPositive() throws Exception {
        mockMvc.perform(post("/api/v1/utils/jobs/job-failed-items/retry-failed")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));

        mockMvc.perform(post("/api/v1/utils/jobs/job-failed-items/retry-failed")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"expectedAttempt": 0}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));

        verify(jobService, never()).retryFailedItems(anyString(), anyInt());
    }

    /** DOD-04 / REQ-04: a refused admission is 429 QUEUE_FULL or 429 JOB_QUOTA_EXCEEDED. */
    @Test
    @DisplayName("POST /api/v1/utils/jobs/{jobId}/retry-failed - should map a refused admission to 429")
    void shouldReturn429WhenRehashAdmissionIsRefused() throws Exception {
        doThrow(new JobQueueFullException("Hash job queue is full (worker-count=2, queue-capacity=100); retry after capacity frees"))
                .when(jobService).retryFailedItems("job-queue-full", 1);
        doThrow(new JobQuotaExceededException(3, 3)).when(jobService).retryFailedItems("job-quota-full", 1);

        mockMvc.perform(post("/api/v1/utils/jobs/job-queue-full/retry-failed")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"expectedAttempt": 1}
                                """))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("QUEUE_FULL"));

        mockMvc.perform(post("/api/v1/utils/jobs/job-quota-full/retry-failed")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"expectedAttempt": 1}
                                """))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("JOB_QUOTA_EXCEEDED"));
    }

    @Test
    @DisplayName("GET /api/v1/utils/jobs/{jobId} - attempt history serializes without a journal bean (auditEntryId omitted)")
    void shouldReturnAttemptHistoryWithoutJournalBean() throws Exception {
        Instant createdAt = Instant.parse("2026-11-06T10:00:00Z");
        Instant completedAt = Instant.parse("2026-11-06T10:00:01Z");
        BatchHashJobResponse completed = new BatchHashJobResponse("job-completed-1", "controller-history-key",
                JobStatus.COMPLETED, 1, List.of(new HashResponse("SHA-256", "abc123", false)), null,
                createdAt, createdAt, completedAt, 1, 3,
                List.of(new JobAttempt(1, JobStatus.COMPLETED, createdAt, completedAt, null)));
        doReturn(completed).when(jobService).getJob("job-completed-1");

        // The slice wires BatchHashJobService without an AuditJournalService bean, so
        // attemptHistory entries carry a null auditEntryId and Jackson omits the field.
        mockMvc.perform(get("/api/v1/utils/jobs/job-completed-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("COMPLETED"))
                .andExpect(jsonPath("$.data.results[0].digest").value("abc123"))
                .andExpect(jsonPath("$.data.attempts[0].attempt").value(1))
                .andExpect(jsonPath("$.data.attempts[0].status").value("COMPLETED"))
                .andExpect(jsonPath("$.data.attempts[0].auditEntryId").doesNotExist());
    }

    @Test
    @DisplayName("GET /api/v1/utils/jobs/{jobId} - should expose completedItems additively beside every existing field")
    void shouldExposeCompletedItemsInJobSnapshot() throws Exception {
        Instant createdAt = Instant.parse("2026-11-06T10:00:00Z");
        Instant failedAt = Instant.parse("2026-11-06T10:00:02Z");
        // A FAILED job that checkpointed two of its four items: the count is public, the digests are not.
        BatchHashJobResponse failed = new BatchHashJobResponse("job-checkpoint-1", "controller-checkpoint-key",
                JobStatus.FAILED, 4, null, "IllegalStateException: transient", createdAt, createdAt, failedAt,
                1, 3, List.of(new JobAttempt(1, JobStatus.FAILED, createdAt, failedAt,
                        "IllegalStateException: transient", null, 0)),
                null, null, 2);
        doReturn(failed).when(jobService).getJob("job-checkpoint-1");

        mockMvc.perform(get("/api/v1/utils/jobs/job-checkpoint-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.jobId").value("job-checkpoint-1"))
                .andExpect(jsonPath("$.data.idempotencyKey").value("controller-checkpoint-key"))
                .andExpect(jsonPath("$.data.status").value("FAILED"))
                .andExpect(jsonPath("$.data.itemCount").value(4))
                .andExpect(jsonPath("$.data.completedItems").value(2))
                .andExpect(jsonPath("$.data.results").doesNotExist())
                .andExpect(jsonPath("$.data.error").value("IllegalStateException: transient"))
                .andExpect(jsonPath("$.data.createdAt").exists())
                .andExpect(jsonPath("$.data.startedAt").exists())
                .andExpect(jsonPath("$.data.completedAt").exists())
                .andExpect(jsonPath("$.data.attempt").value(1))
                .andExpect(jsonPath("$.data.maxAttempts").value(3))
                .andExpect(jsonPath("$.data.attempts[0].attempt").value(1))
                .andExpect(jsonPath("$.data.attempts[0].status").value("FAILED"))
                .andExpect(jsonPath("$.data.attempts[0].resumedFrom").value(0));
    }

    @Test
    @DisplayName("POST /api/v1/utils/jobs/{jobId}/retry - the three retry failure modes answer 409, 429 and 404 in one run")
    void shouldReturn409Then429Then404ForRetryFailuresInOneRun() throws Exception {
        doThrow(new JobRetryConflictException("job-completed-1", JobStatus.COMPLETED, 3, 3))
                .when(jobService).retry("job-completed-1");
        doThrow(new JobQueueFullException("Hash job queue is full (worker-count=2, queue-capacity=100); retry after capacity frees"))
                .when(jobService).retry("job-failed-3");
        doThrow(new JobNotFoundException("evicted-1"))
                .when(jobService).retry("evicted-1");

        // Every retry on one snapshot of the route: conflict first, then saturation, then an id the
        // eviction pass has already unregistered. Each call must leave the others' routes intact.
        mockMvc.perform(post("/api/v1/utils/jobs/job-completed-1/retry"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("JOB_RETRY_CONFLICT"))
                .andExpect(jsonPath("$.details.attempt").value(3))
                .andExpect(jsonPath("$.details.maxAttempts").value(3));
        mockMvc.perform(post("/api/v1/utils/jobs/job-failed-3/retry"))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.error").value("QUEUE_FULL"));
        mockMvc.perform(post("/api/v1/utils/jobs/evicted-1/retry"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("JOB_NOT_FOUND"));
    }

    @Test
    @DisplayName("GET /api/v1/utils/jobs - should return 200 with a newest-first list envelope")
    void shouldReturn200WithJobList() throws Exception {
        Instant newestStamp = Instant.parse("2026-11-06T10:00:02Z");
        Instant olderStamp = Instant.parse("2026-11-06T10:00:00Z");
        doReturn(List.of(
                new BatchHashJobResponse("job-newest", null, JobStatus.COMPLETED, 1, List.of(),
                        null, newestStamp, newestStamp, newestStamp, 1, 3, List.of()),
                new BatchHashJobResponse("job-older", null, JobStatus.CANCELLED, 2, null,
                        null, olderStamp, null, olderStamp, 1, 3, List.of())))
                .when(jobService).listJobs(null, 20);

        mockMvc.perform(get("/api/v1/utils/jobs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.message").value("Job list retrieved"))
                .andExpect(jsonPath("$.data").isArray())
                .andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.data[0].jobId").value("job-newest"))
                .andExpect(jsonPath("$.data[0].status").value("COMPLETED"))
                .andExpect(jsonPath("$.data[0].results").isArray())
                .andExpect(jsonPath("$.data[1].jobId").value("job-older"))
                .andExpect(jsonPath("$.data[1].status").value("CANCELLED"))
                .andExpect(jsonPath("$.data[1].results").doesNotExist());
    }

    @Test
    @DisplayName("GET /api/v1/utils/jobs - should forward the status filter and the limit")
    void shouldForwardStatusAndLimit() throws Exception {
        doReturn(List.of()).when(jobService).listJobs(JobStatus.RUNNING, 50);

        mockMvc.perform(get("/api/v1/utils/jobs")
                        .param("status", "RUNNING")
                        .param("limit", "50"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data").isArray())
                .andExpect(jsonPath("$.data").isEmpty());

        verify(jobService).listJobs(JobStatus.RUNNING, 50);
        verify(jobService, never()).listJobs(JobStatus.RUNNING, 20);
    }

    @Test
    @DisplayName("GET /api/v1/utils/jobs - an unknown status answers 400 BAD_REQUEST")
    void shouldReturn400ForUnknownStatus() throws Exception {
        mockMvc.perform(get("/api/v1/utils/jobs").param("status", "NOT_A_STATUS"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"));
    }

    @Test
    @DisplayName("GET /api/v1/utils/jobs - an out-of-range limit is forwarded unchanged and still answers 200")
    void shouldForwardExplicitLimit() throws Exception {
        doReturn(List.of()).when(jobService).listJobs(null, 5000);

        mockMvc.perform(get("/api/v1/utils/jobs").param("limit", "5000"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data").isArray())
                .andExpect(jsonPath("$.data").isEmpty());

        // The bounded window is the service's job (clamp to [1, 100]); the controller never rewrites it.
        verify(jobService).listJobs(null, 5000);
        verify(jobService, never()).listJobs(null, 100);
    }

    @Test
    @DisplayName("GET /api/v1/utils/jobs - an empty registry answers 200 with an empty data array")
    void shouldReturnJobListEmptyArray() throws Exception {
        doReturn(List.of()).when(jobService).listJobs(null, 20);

        mockMvc.perform(get("/api/v1/utils/jobs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.message").value("Job list retrieved"))
                .andExpect(jsonPath("$.data").isArray())
                .andExpect(jsonPath("$.data").isEmpty());
    }

    @Test
    @DisplayName("POST /api/v1/utils/jobs/{jobId}/retry - should map a rejected requeue to 429 QUEUE_FULL")
    void shouldReturn429WhenRetryQueueFull() throws Exception {
        doThrow(new JobQueueFullException("Hash job queue is full (worker-count=2, queue-capacity=100); retry after capacity frees"))
                .when(jobService).retry("job-failed-2");

        mockMvc.perform(post("/api/v1/utils/jobs/job-failed-2/retry"))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("QUEUE_FULL"));
    }
    /**
     * DOD-13 / REQ-04: the quota refusal surfaces as 429 JOB_QUOTA_EXCEEDED with bounded
     * {@code limit}/{@code activeJobs} details and no client identity.
     */
    @Test
    @DisplayName("POST /api/v1/utils/jobs/hash - should map an exhausted quota to 429 JOB_QUOTA_EXCEEDED")
    void shouldReturn429WhenQuotaExceeded() throws Exception {
        doThrow(new JobQuotaExceededException(20, 20))
                .when(jobService).submit(any(BatchHashRequest.class), anyString());

        String body = """
                {
                    "algorithm": "SHA-256",
                    "items": ["alpha"]
                }
                """;

        MvcResult result = mockMvc.perform(post("/api/v1/utils/jobs/hash")
                        .with(request -> {
                            request.setRemoteAddr("203.0.113.70");
                            return request;
                        })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("JOB_QUOTA_EXCEEDED"))
                .andExpect(jsonPath("$.details.limit").value(20))
                .andExpect(jsonPath("$.details.activeJobs").value(20))
                .andExpect(jsonPath("$.message")
                        .value(org.hamcrest.Matchers.containsString("activeJobs=20")))
                .andReturn();

        assertThat(result.getResponse().getContentAsString()).doesNotContain("203.0.113.70");
    }

    /** DOD-13 / REQ-06: an exhausted quota on the retry endpoint is also 429 JOB_QUOTA_EXCEEDED. */
    @Test
    @DisplayName("POST /api/v1/utils/jobs/{jobId}/retry - should map an exhausted quota to 429")
    void shouldReturn429WhenRetryQuotaExceeded() throws Exception {
        doThrow(new JobQuotaExceededException(3, 3)).when(jobService).retry("job-failed");

        mockMvc.perform(post("/api/v1/utils/jobs/job-failed/retry"))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("JOB_QUOTA_EXCEEDED"))
                .andExpect(jsonPath("$.details.limit").value(3))
                .andExpect(jsonPath("$.details.activeJobs").value(3));
    }

    /**
     * DOD-13 / REQ-02: the quota key is the rate limiter's identity — the remote address, and not an
     * untrusted {@code X-Forwarded-For} header while {@code trust-forwarded-header} is false.
     */
    @Test
    @DisplayName("POST /api/v1/utils/jobs/hash - should charge quota to the resolved client key")
    void shouldChargeQuotaToTheRateLimiterClientKey() throws Exception {
        List<String> resolvedKeys = new ArrayList<>();
        doAnswer(invocation -> {
            resolvedKeys.add(invocation.getArgument(1));
            return invocation.callRealMethod();
        }).when(jobService).submit(any(BatchHashRequest.class), anyString());

        String body = """
                {
                    "algorithm": "SHA-256",
                    "items": ["alpha"]
                }
                """;

        mockMvc.perform(post("/api/v1/utils/jobs/hash")
                        .with(request -> {
                            request.setRemoteAddr("203.0.113.71");
                            return request;
                        })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isAccepted());

        mockMvc.perform(post("/api/v1/utils/jobs/hash")
                        .with(request -> {
                            request.setRemoteAddr("198.51.100.6");
                            return request;
                        })
                        .header(ClientKeyResolver.FORWARDED_HEADER, "203.0.113.99")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isAccepted());

        assertThat(resolvedKeys).containsExactly("203.0.113.71", "198.51.100.6");
    }

    /** DOD-02 / REQ-01, REQ-03, REQ-04: a running job renews its lease with no request body. */
    @Test
    @DisplayName("POST /api/v1/utils/jobs/{jobId}/heartbeat - should return 200 with the renewed snapshot")
    void shouldReturn200WhenHeartbeatRenewsLease() throws Exception {
        Instant createdAt = Instant.parse("2026-11-06T10:00:00Z");
        Instant renewedLease = Instant.parse("2026-11-06T10:01:00Z");
        BatchHashJobResponse renewed = new BatchHashJobResponse("job-running-1", "controller-heartbeat-key",
                JobStatus.RUNNING, 2, null, null, createdAt, createdAt, null, 1, 3,
                List.of(new JobAttempt(1, JobStatus.RUNNING, createdAt, null, null)),
                renewedLease, createdAt.plusSeconds(30));
        doReturn(renewed).when(jobService).heartbeat("job-running-1");

        // No content type and no body: the endpoint takes only the path variable (REQ-01).
        mockMvc.perform(post("/api/v1/utils/jobs/job-running-1/heartbeat"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.message").value("Execution lease renewed"))
                .andExpect(jsonPath("$.data.jobId").value("job-running-1"))
                .andExpect(jsonPath("$.data.status").value("RUNNING"))
                .andExpect(jsonPath("$.data.attempt").value(1))
                .andExpect(jsonPath("$.data.executionLeaseExpiresAt").value("2026-11-06T10:01:00Z"))
                .andExpect(jsonPath("$.data.lastHeartbeatAt").value("2026-11-06T10:00:30Z"))
                .andExpect(jsonPath("$.data.completedAt").doesNotExist())
                .andExpect(jsonPath("$.data.results").doesNotExist());

        verify(jobService).heartbeat("job-running-1");
    }

    /** DOD-02 / REQ-02: an unknown job id is 404 JOB_NOT_FOUND (real service, no stubbing). */
    @Test
    @DisplayName("POST /api/v1/utils/jobs/{jobId}/heartbeat - should return 404 JOB_NOT_FOUND for an unknown job id")
    void shouldReturn404WhenHeartbeatOnUnknownJob() throws Exception {
        mockMvc.perform(post("/api/v1/utils/jobs/does-not-exist/heartbeat"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("JOB_NOT_FOUND"))
                .andExpect(jsonPath("$.message", org.hamcrest.Matchers.containsString("does-not-exist")));
    }

    /** DOD-02 / REQ-02: a non-RUNNING job is 409 JOB_RETRY_CONFLICT. */
    @Test
    @DisplayName("POST /api/v1/utils/jobs/{jobId}/heartbeat - should map a non-RUNNING job to 409 JOB_RETRY_CONFLICT")
    void shouldReturn409WhenHeartbeatOnNonRunningJob() throws Exception {
        doThrow(new JobRetryConflictException("job-completed-1", JobStatus.COMPLETED, 1, 3))
                .when(jobService).heartbeat("job-completed-1");

        mockMvc.perform(post("/api/v1/utils/jobs/job-completed-1/heartbeat"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("JOB_RETRY_CONFLICT"))
                .andExpect(jsonPath("$.details.jobId").value("job-completed-1"))
                .andExpect(jsonPath("$.details.status").value("COMPLETED"));
    }

    /** DOD-02 / REQ-02: an already-expired lease is 400 BAD_REQUEST, not a silent renewal. */
    @Test
    @DisplayName("POST /api/v1/utils/jobs/{jobId}/heartbeat - should map an expired lease to 400 BAD_REQUEST")
    void shouldReturn400WhenHeartbeatLeaseExpired() throws Exception {
        doThrow(new IllegalArgumentException(
                "Execution lease for job job-running-1 expired at 2026-11-06T10:00:10Z; the reaper owns it now"))
                .when(jobService).heartbeat("job-running-1");

        mockMvc.perform(post("/api/v1/utils/jobs/job-running-1/heartbeat"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.message",
                        org.hamcrest.Matchers.containsString("expired at 2026-11-06T10:00:10Z")));
    }

    /** DOD-02: the four heartbeat outcomes answer 200 / 404 / 409 / 400 on one route snapshot. */
    @Test
    @DisplayName("POST /api/v1/utils/jobs/{jobId}/heartbeat - 200, 404, 409 and 400 answer in one run")
    void shouldReturn200Then404Then409Then400ForHeartbeats() throws Exception {
        Instant createdAt = Instant.parse("2026-11-06T10:00:00Z");
        doReturn(new BatchHashJobResponse("job-running-2", null, JobStatus.RUNNING, 1, null, null,
                createdAt, createdAt, null, 1, 3,
                List.of(new JobAttempt(1, JobStatus.RUNNING, createdAt, null, null)),
                createdAt.plusSeconds(60), createdAt.plusSeconds(20)))
                .when(jobService).heartbeat("job-running-2");
        doThrow(new JobRetryConflictException("job-queued-2", JobStatus.QUEUED, 1, 3))
                .when(jobService).heartbeat("job-queued-2");
        doThrow(new IllegalArgumentException("Execution lease for job job-running-3 expired at 2026-11-06T10:00:05Z"))
                .when(jobService).heartbeat("job-running-3");

        mockMvc.perform(post("/api/v1/utils/jobs/job-running-2/heartbeat"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("RUNNING"));
        mockMvc.perform(post("/api/v1/utils/jobs/never-submitted/heartbeat"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("JOB_NOT_FOUND"));
        mockMvc.perform(post("/api/v1/utils/jobs/job-queued-2/heartbeat"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("JOB_RETRY_CONFLICT"))
                .andExpect(jsonPath("$.details.status").value("QUEUED"));
        mockMvc.perform(post("/api/v1/utils/jobs/job-running-3/heartbeat"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"));
    }

    /** DOD-13 / REQ-01: deadlineSeconds is validated to 1..3600 at the HTTP boundary. */
    @ParameterizedTest(name = "deadlineSeconds={0} is rejected")
    @ValueSource(ints = {0, -5, 3601})
    @DisplayName("POST /api/v1/utils/jobs/hash - should reject an out-of-range deadlineSeconds with 400")
    void shouldReturn400WhenDeadlineSecondsOutOfRange(int deadlineSeconds) throws Exception {
        String body = """
                {
                    "algorithm": "SHA-256",
                    "items": ["alpha"],
                    "deadlineSeconds": %d
                }
                """.formatted(deadlineSeconds);

        mockMvc.perform(post("/api/v1/utils/jobs/hash")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details").isArray())
                .andExpect(jsonPath("$.details", org.hamcrest.Matchers.hasItem(
                        org.hamcrest.Matchers.containsString("deadlineSeconds"))));
    }

    /** DOD-14 / REQ-02: deadlineAt is exposed on both the single-job and the list read paths. */
    @Test
    @DisplayName("GET /api/v1/utils/jobs/{jobId} - should expose deadlineAt for a live job")
    void shouldExposeDeadlineAtOnJobStatus() throws Exception {
        String body = """
                {
                    "algorithm": "SHA-256",
                    "items": ["alpha", "beta"],
                    "deadlineSeconds": 60
                }
                """;

        MvcResult accepted = mockMvc.perform(post("/api/v1/utils/jobs/hash")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.deadlineAt").isNotEmpty())
                .andExpect(jsonPath("$.data.deadlineAt", org.hamcrest.Matchers.matchesPattern(
                        "\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(\\.\\d+)?Z")))
                .andReturn();
        String jobId = com.jayway.jsonpath.JsonPath.read(accepted.getResponse().getContentAsString(),
                "$.data.jobId");

        mockMvc.perform(get("/api/v1/utils/jobs/" + jobId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.jobId").value(jobId))
                .andExpect(jsonPath("$.data.deadlineAt").isNotEmpty())
                .andExpect(jsonPath("$.data.deadlineAt", org.hamcrest.Matchers.matchesPattern(
                        "\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(\\.\\d+)?Z")));

        mockMvc.perform(get("/api/v1/utils/jobs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].jobId").value(jobId))
                .andExpect(jsonPath("$.data[0].deadlineAt").isNotEmpty());
    }
    // ---------------------------------------------------------------------------------------------
    // Auto-failover budget on the polling payload (REQ-07, DOD-06)
    // ---------------------------------------------------------------------------------------------

    private static final long AUTO_FAILOVER_LEASE_SECONDS = 30L;
    private static final long AUTO_FAILOVER_AWAIT_SECONDS = 10L;
    private static final String REDRIVEN_JOB_ID = "job-redriven-1";
    private static final String RESTARTED_JOB_ID = "job-restarted-1";
    private static final String PRE_FEATURE_JOB_ID = "job-pre-feature-1";

    /**
     * DOD-06 / REQ-07: {@code autoFailovers} is additive on the polling payload - the redriven job
     * reports it next to the unchanged projections (checkpoint, deadline, results, attempts), a
     * response built through the pre-feature 18-component constructor still reports {@code 0}, and
     * {@link BatchHashJobService#retry(String)} neither increments nor resets the counter that a
     * lease-expiry failover consumed.
     *
     * <p>The snapshots come from a real service instance (a one-worker service blocked inside the gate
     * of {@link GatedCryptoService}) that the spy bean delegates to, so the JSON asserted below is the
     * production projection of a genuinely redriven job rather than a hand-built response.</p>
     */
    @Test
    @DisplayName("GET /api/v1/utils/jobs/{jobId} - should expose autoFailovers additively without changing retry semantics")
    void shouldExposeAutoFailoversAdditivelyOnJobResponse() throws Exception {
        GatedCryptoService crypto = new GatedCryptoService("stalled", "resumed");
        TestClock clock = new TestClock(Instant.parse("2026-11-11T03:00:00Z"));
        BatchHashJobService local = new BatchHashJobService(crypto, 1, 4, 300, 3,
                AUTO_FAILOVER_LEASE_SECONDS, 5000L, 0L,
                BatchHashJobService.DEFAULT_MAX_ACTIVE_JOBS_PER_CLIENT, 0L, 1, clock);
        try {
            // A response built the pre-feature way: no autoFailovers component reachable, so the
            // additive field must serialise as 0 without disturbing any existing projection.
            BatchHashJobResponse preFeature = new BatchHashJobResponse(PRE_FEATURE_JOB_ID, null,
                    JobStatus.QUEUED, 2, null, null, Instant.parse("2026-11-11T03:00:00Z"), null, null,
                    2, 3, List.of(), null, null, 0, Instant.parse("2026-11-11T03:30:00Z"),
                    List.of(), List.of());
            doAnswer(invocation -> {
                String jobId = invocation.getArgument(0);
                return PRE_FEATURE_JOB_ID.equals(jobId) ? preFeature : local.getJob(jobId);
            }).when(jobService).getJob(anyString());
            doAnswer(invocation -> local.retry(invocation.getArgument(0)))
                    .when(jobService).retry(anyString());

            String jobId = local
                    .submit(new BatchHashRequest("SHA-256", List.of("stalled", "resumed"), null, null),
                            "198.51.100.42")
                    .jobId();
            assertThat(crypto.awaitEntered("stalled"))
                    .as("attempt 1 must block inside the service gate")
                    .isTrue();
            awaitStatus(local, jobId, JobStatus.RUNNING);

            // 1) Lease expiry with the failover budget available: the job is redriven to QUEUED/attempt 2
            // and the only worker is still stuck in attempt 1, so the row stays observable as QUEUED.
            clock.advanceSeconds(AUTO_FAILOVER_LEASE_SECONDS);
            assertThat(local.reapExpiredExecutions(clock.instant())).isEqualTo(1);
            BatchHashJobResponse redriven = local.getJob(jobId);
            assertThat(redriven.status()).isEqualTo(JobStatus.QUEUED);
            assertThat(redriven.attempt()).isEqualTo(2);
            assertThat(redriven.autoFailovers()).isEqualTo(1);

            mockMvc.perform(get("/api/v1/utils/jobs/" + jobId))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.jobId").value(jobId))
                    .andExpect(jsonPath("$.data.status").value("QUEUED"))
                    .andExpect(jsonPath("$.data.attempt").value(2))
                    .andExpect(jsonPath("$.data.autoFailovers").value(1))
                    .andExpect(jsonPath("$.data.completedItems").value(0))
                    .andExpect(jsonPath("$.data.itemCount").value(2))
                    .andExpect(jsonPath("$.data.maxAttempts").value(3))
                    .andExpect(jsonPath("$.data.results").doesNotExist())
                    .andExpect(jsonPath("$.data.deadlineAt").doesNotExist())
                    .andExpect(jsonPath("$.data.executionLeaseExpiresAt").doesNotExist())
                    .andExpect(jsonPath("$.data.lastHeartbeatAt").doesNotExist())
                    .andExpect(jsonPath("$.data.error").doesNotExist())
                    .andExpect(jsonPath("$.data.attempts[0].status").value("FAILED"))
                    .andExpect(jsonPath("$.data.attempts[0].error").value(BatchHashJobService.EXECUTION_LEASE_EXPIRED));

            // Additive, not a re-typed payload: the pre-feature constructor shape reports 0.
            mockMvc.perform(get("/api/v1/utils/jobs/" + PRE_FEATURE_JOB_ID))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.autoFailovers").value(0))
                    .andExpect(jsonPath("$.data.status").value("QUEUED"))
                    .andExpect(jsonPath("$.data.attempt").value(2))
                    .andExpect(jsonPath("$.data.maxAttempts").value(3))
                    .andExpect(jsonPath("$.data.completedItems").value(0))
                    .andExpect(jsonPath("$.data.deadlineAt").isNotEmpty())
                    .andExpect(jsonPath("$.data.results").doesNotExist());

            // 2) Budget spent (maxAutoFailovers = 1): the next lapsed lease is terminal again.
            crypto.release("stalled");
            assertThat(crypto.awaitEntered("resumed"))
                    .as("attempt 2 must resume from the checkpoint and block on the next item")
                    .isTrue();
            awaitStatus(local, jobId, JobStatus.RUNNING);
            clock.advanceSeconds(AUTO_FAILOVER_LEASE_SECONDS);
            assertThat(local.reapExpiredExecutions(clock.instant())).isEqualTo(1);
            BatchHashJobResponse exhausted = local.getJob(jobId);
            assertThat(exhausted.status()).isEqualTo(JobStatus.FAILED);
            assertThat(exhausted.error()).isEqualTo(BatchHashJobService.EXECUTION_LEASE_EXPIRED);
            assertThat(exhausted.attempt()).isEqualTo(2);
            assertThat(exhausted.autoFailovers()).isEqualTo(1);

            // 3) Manual retry must neither increment nor reset the consumed failover budget.
            mockMvc.perform(post("/api/v1/utils/jobs/" + jobId + "/retry"))
                    .andExpect(status().isAccepted())
                    .andExpect(jsonPath("$.data.status").value("QUEUED"))
                    .andExpect(jsonPath("$.data.attempt").value(3))
                    .andExpect(jsonPath("$.data.autoFailovers").value(1));
            mockMvc.perform(get("/api/v1/utils/jobs/" + jobId))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.attempt").value(3))
                    .andExpect(jsonPath("$.data.autoFailovers").value(1));
        } finally {
            crypto.release("resumed");
            local.shutdown();
        }
    }

    /**
     * DOD-10 / REQ-02: 400 for a missing or non-positive fence, 404 for an unknown id, 409 for a stale
     * fence on a live row, 202 for an accepted redrive and 429 for a refused admission - every code the
     * route owns. The 404/409 cases drive the real service (no stubbing), so the mapping is proven
     * against the shipped predicates.
     */
    @Test
    @DisplayName("POST /api/v1/utils/jobs/{jobId}/redrive - should map the accepted redrive and every refusal")
    void shouldRedriveExhaustedJobAndMapEveryRefusal() throws Exception {
        // 400: the fence is required and 1-based; neither body reaches the service.
        mockMvc.perform(post("/api/v1/utils/jobs/job-redrive-1/redrive")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));
        mockMvc.perform(post("/api/v1/utils/jobs/job-redrive-1/redrive")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"expectedAttempt": 0}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));

        // 404: an unknown id is the pre-existing JOB_NOT_FOUND, raised by the real service.
        mockMvc.perform(post("/api/v1/utils/jobs/does-not-exist/redrive")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"expectedAttempt": 1}
                                """))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("JOB_NOT_FOUND"));

        // 409: a real COMPLETED row is neither FAILED nor exhausted, so the fence is refused.
        String jobId = com.jayway.jsonpath.JsonPath.read(mockMvc.perform(post("/api/v1/utils/jobs/hash")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"algorithm": "SHA-256", "items": ["redrive-me"]}
                                """))
                .andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString(), "$.data.jobId");
        awaitStatus(jobService, jobId, JobStatus.COMPLETED);
        String snapshotBefore = com.jayway.jsonpath.JsonPath.read(
                mockMvc.perform(get("/api/v1/utils/jobs/{jobId}", jobId))
                        .andExpect(status().isOk())
                        .andReturn().getResponse().getContentAsString(), "$.data").toString();

        mockMvc.perform(post("/api/v1/utils/jobs/{jobId}/redrive", jobId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"expectedAttempt": 1}
                                """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("JOB_RETRY_CONFLICT"));

        // The refusal wrote nothing: the polled projection is identical and no record was appended.
        assertThat(com.jayway.jsonpath.JsonPath.read(
                mockMvc.perform(get("/api/v1/utils/jobs/{jobId}", jobId))
                        .andExpect(status().isOk())
                        .andReturn().getResponse().getContentAsString(), "$.data").toString())
                .isEqualTo(snapshotBefore);
        mockMvc.perform(get("/api/v1/utils/jobs/redrives"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").isEmpty());

    }

    /**
     * DOD-10 / REQ-02 (202): the accepted transition is proven against the real service, so the body
     * is the persisted row - QUEUED, attempt+1, maxAttempts+1, redrives+1, preserved completedItems,
     * cleared error - and polling that row reaches COMPLETED.
     */
    @Test
    @DisplayName("POST /api/v1/utils/jobs/{jobId}/redrive - should persist the accepted transition through the real service")
    void shouldPersistTheAcceptedRedriveThroughTheRealService() throws Exception {
        RedriveCryptoService crypto = new RedriveCryptoService().failing("flaky", 1);
        BatchHashJobService local = redriveService(crypto, 1, 3, 1, 10);
        try {
            BatchHashJobResponse submitted = local.submit(new BatchHashRequest(
                    "SHA-256", List.of("stable", "flaky"), null, "controller-redrive-key"));
            awaitStatus(local, submitted.jobId(), JobStatus.FAILED);
            BatchHashJobResponse failed = local.getJob(submitted.jobId());
            assertThat(failed.attempt()).isEqualTo(1);
            assertThat(failed.maxAttempts()).isEqualTo(1);
            assertThat(failed.redrives()).isZero();
            assertThat(failed.completedItems()).isEqualTo(1);
            assertThat(failed.failedItems()).isNotEmpty();
            assertThat(failed.error()).isNotNull();

            MockMvc http = standaloneMockMvc(local);
            http.perform(post("/api/v1/utils/jobs/{jobId}/redrive", failed.jobId())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"expectedAttempt": 1}
                                    """))
                    .andExpect(status().isAccepted())
                    .andExpect(jsonPath("$.success").value(true))
                    .andExpect(jsonPath("$.message").value("Job redriven"))
                    .andExpect(jsonPath("$.data.jobId").value(failed.jobId()))
                    .andExpect(jsonPath("$.data.idempotencyKey").value("controller-redrive-key"))
                    .andExpect(jsonPath("$.data.status").value("QUEUED"))
                    .andExpect(jsonPath("$.data.attempt").value(2))
                    .andExpect(jsonPath("$.data.maxAttempts").value(2))
                    .andExpect(jsonPath("$.data.redrives").value(1))
                    .andExpect(jsonPath("$.data.maxRedrives").value(3))
                    .andExpect(jsonPath("$.data.completedItems").value(1))
                    .andExpect(jsonPath("$.data.failedItems").isEmpty())
                    .andExpect(jsonPath("$.data.error").doesNotExist());

            // The persisted row, not the response body, is what the caller polls to COMPLETED.
            awaitStatus(local, failed.jobId(), JobStatus.COMPLETED);
            BatchHashJobResponse completed = local.getJob(failed.jobId());
            assertThat(completed.attempt()).isEqualTo(2);
            assertThat(completed.redrives()).isEqualTo(1);
            assertThat(completed.completedItems()).isEqualTo(2);

            // The accepted record is served by the same standalone route, payload-free.
            http.perform(get("/api/v1/utils/jobs/redrives"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.length()").value(1))
                    .andExpect(jsonPath("$.data[0].jobId").value(failed.jobId()))
                    .andExpect(jsonPath("$.data[0].previousAttempt").value(1))
                    .andExpect(jsonPath("$.data[0].newAttempt").value(2))
                    .andExpect(jsonPath("$.data[0].previousMaxAttempts").value(1))
                    .andExpect(jsonPath("$.data[0].newMaxAttempts").value(2))
                    .andExpect(jsonPath("$.data[0].redrives").value(1))
                    .andExpect(jsonPath("$.data[0].redrivenAt").isNotEmpty())
                    .andExpect(jsonPath("$.data.items").doesNotExist())
                    .andExpect(jsonPath("$.data.request").doesNotExist());
        } finally {
            local.shutdown();
        }
    }

    /**
     * DOD-17 / REQ-02: both new routes are proven end to end against a real service - the accepted
     * 202 bodies (PAUSING, then QUEUED at the same attempt with {@code pausedAt} cleared), every 400
     * VALIDATION_ERROR shape, 404 JOB_NOT_FOUND, 409 JOB_PAUSE_CONFLICT, 409 JOB_ADMISSION_SUSPENDED
     * and a 429 QUEUE_FULL that succeeds once the reserved-capacity bound is freed again.
     */
    @Test
    @DisplayName("POST /api/v1/utils/jobs/{jobId}/pause and /resume - should serve both routes with every contract")
    void pauseAndResumeRouteContracts() throws Exception {
        GatedCryptoService crypto = new GatedCryptoService("pause-a", "pause-b", "pause-c");
        TestClock clock = new TestClock(Instant.parse("2026-11-11T03:00:00Z"));
        // One worker plus one queue slot: the reserved-capacity bound is two admitted jobs.
        BatchHashJobService local = new BatchHashJobService(crypto, 1, 1, 300, 3, 30, 5000, 10,
                1000, 3600L, 1000, 0, 0, clock);
        doAnswer(invocation -> local.pause(invocation.getArgument(0), invocation.getArgument(1),
                        invocation.getArgument(2)))
                .when(jobService).pause(anyString(), anyInt(), anyString());
        doAnswer(invocation -> local.resume(invocation.getArgument(0), invocation.getArgument(1),
                        invocation.getArgument(2)))
                .when(jobService).resume(anyString(), anyInt(), anyString());
        try {
            // 400: the record is validated before the service; none of these bodies reaches it.
            for (String body : new String[] {
                    "{}",
                    """
                            {"expectedAttempt": 0, "reason": "operator hold"}
                            """,
                    """
                            {"expectedAttempt": 1, "reason": ""}
                            """,
                    """
                            {"expectedAttempt": 1}
                            """,
                    "{\"expectedAttempt\": 1, \"reason\": \"" + "r".repeat(201) + "\"}",
                    "{\"expectedAttempt\": 1, \"reason\": \"bad\\u0001char\"}"
            }) {
                mockMvc.perform(post("/api/v1/utils/jobs/{jobId}/pause", "job-pause-contract")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(body))
                        .andExpect(status().isBadRequest())
                        .andExpect(jsonPath("$.success").value(false))
                        .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));
                mockMvc.perform(post("/api/v1/utils/jobs/{jobId}/resume", "job-resume-contract")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(body))
                        .andExpect(status().isBadRequest())
                        .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));
            }

            // 404: an unknown id is the pre-existing JOB_NOT_FOUND, raised by the real service.
            for (String route : new String[] {"pause", "resume"}) {
                mockMvc.perform(post("/api/v1/utils/jobs/{jobId}/" + route, "does-not-exist")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                        {"expectedAttempt": 1, "reason": "operator hold"}
                                        """))
                        .andExpect(status().isNotFound())
                        .andExpect(jsonPath("$.success").value(false))
                        .andExpect(jsonPath("$.error").value("JOB_NOT_FOUND"));
            }

            // Accepted pause: a real RUNNING job parked inside the gate stops at the item boundary.
            String jobId = local.submit(new BatchHashRequest("SHA-256",
                            List.of("pause-a", "pause-b"), null, "contract-pause-key"),
                    "198.51.100.9").jobId();
            assertThat(crypto.awaitEntered("pause-a"))
                    .as("the worker must park inside the gated first item")
                    .isTrue();
            awaitStatus(local, jobId, JobStatus.RUNNING);

            mockMvc.perform(post("/api/v1/utils/jobs/{jobId}/pause", jobId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"expectedAttempt": 1, "reason": "operator hold"}
                                    """))
                    .andExpect(status().isAccepted())
                    .andExpect(jsonPath("$.success").value(true))
                    .andExpect(jsonPath("$.message").value("Job pause accepted"))
                    .andExpect(jsonPath("$.data.jobId").value(jobId))
                    .andExpect(jsonPath("$.data.status").value("PAUSING"))
                    .andExpect(jsonPath("$.data.pausedAt").isNotEmpty());

            crypto.release("pause-a");
            awaitStatus(local, jobId, JobStatus.PAUSED);
            // A positive paused duration so the later resume shifts deadlineAt measurably.
            clock.advanceSeconds(30);

            // 409 JOB_PAUSE_CONFLICT: PAUSED is an illegal pause source, and a stale fence loses too.
            for (String body : new String[] {
                    """
                            {"expectedAttempt": 1, "reason": "again"}
                            """,
                    """
                            {"expectedAttempt": 2, "reason": "again"}
                            """
            }) {
                mockMvc.perform(post("/api/v1/utils/jobs/{jobId}/pause", jobId)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(body))
                        .andExpect(status().isConflict())
                        .andExpect(jsonPath("$.success").value(false))
                        .andExpect(jsonPath("$.error").value("JOB_PAUSE_CONFLICT"));
            }

            // 409 JOB_ADMISSION_SUSPENDED: the global gate is closed while the job is PAUSED.
            JobAdmissionGateResponse gate = local.suspendAdmission("maintenance window");
            mockMvc.perform(post("/api/v1/utils/jobs/{jobId}/resume", jobId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"expectedAttempt": 1, "reason": "operator go"}
                                    """))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.success").value(false))
                    .andExpect(jsonPath("$.error").value("JOB_ADMISSION_SUSPENDED"));
            local.resumeAdmission(gate.suspensionId());

            // 429 QUEUE_FULL: one RUNNING and one QUEUED job fill the two-unit capacity bound.
            String runningId = local.submit(new BatchHashRequest("SHA-256",
                    List.of("pause-c", "pause-c-tail"), null, null), "198.51.100.10").jobId();
            assertThat(crypto.awaitEntered("pause-c"))
                    .as("the second admitted job must hold the worker")
                    .isTrue();
            String queuedId = local.submit(new BatchHashRequest("SHA-256", List.of("c-only"),
                    null, null), "198.51.100.11").jobId();
            BatchHashJobResponse beforeRefusal = local.getJob(jobId);

            mockMvc.perform(post("/api/v1/utils/jobs/{jobId}/resume", jobId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"expectedAttempt": 1, "reason": "operator go"}
                                    """))
                    .andExpect(status().isTooManyRequests())
                    .andExpect(jsonPath("$.success").value(false))
                    .andExpect(jsonPath("$.error").value("QUEUE_FULL"));

            // The refusal leaves the job PAUSED with its paused markers intact.
            BatchHashJobResponse afterRefusal = local.getJob(jobId);
            assertThat(afterRefusal.status()).isEqualTo(JobStatus.PAUSED);
            assertThat(afterRefusal.pausedAt()).isEqualTo(beforeRefusal.pausedAt());
            assertThat(afterRefusal.deadlineAt()).isEqualTo(beforeRefusal.deadlineAt());
            assertThat(afterRefusal.completedItems()).isEqualTo(beforeRefusal.completedItems());

            // Once the bound is free, the same admission succeeds: QUEUED at the same attempt,
            // pausedAt cleared, deadline shifted by the paused duration.
            crypto.release("pause-c");
            awaitStatus(local, runningId, JobStatus.COMPLETED);
            awaitStatus(local, queuedId, JobStatus.COMPLETED);
            Instant resumedDeadline = local.getJob(jobId).deadlineAt();
            mockMvc.perform(post("/api/v1/utils/jobs/{jobId}/resume", jobId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"expectedAttempt": 1, "reason": "operator go"}
                                    """))
                    .andExpect(status().isAccepted())
                    .andExpect(jsonPath("$.success").value(true))
                    .andExpect(jsonPath("$.message").value("Job resume accepted"))
                    .andExpect(jsonPath("$.data.jobId").value(jobId))
                    .andExpect(jsonPath("$.data.status").value("QUEUED"))
                    .andExpect(jsonPath("$.data.attempt").value(1))
                    .andExpect(jsonPath("$.data.pausedAt").doesNotExist());
            assertThat(local.getJob(jobId).deadlineAt()).isAfter(resumedDeadline);
        } finally {
            local.shutdown();
        }
    }

    /**
     * DOD-10 / REQ-03 (429): a queue-full refusal is answered by the real service, so the rolled-back
     * FAILED snapshot - attempt, maxAttempts, redrives, failedItems, checkpoint, lease, deadline,
     * error and completedAt - is the persisted one, and no redrive record was appended.
     */
    @Test
    @DisplayName("POST /api/v1/utils/jobs/{jobId}/redrive - should roll back through the real service on queue-full")
    void shouldRollBackTheFailedSnapshotThroughTheRealServiceOnQueueFull() throws Exception {
        RedriveCryptoService crypto = new RedriveCryptoService()
                .failing("boom", Integer.MAX_VALUE)
                .gated("blocked");
        BatchHashJobService local = redriveService(crypto, 1, 3, 1, 1);
        try {
            BatchHashJobResponse submitted = local.submit(
                    new BatchHashRequest("SHA-256", List.of("boom"), null, null));
            awaitStatus(local, submitted.jobId(), JobStatus.FAILED);
            BatchHashJobResponse before = local.getJob(submitted.jobId());
            assertThat(before.status()).isEqualTo(JobStatus.FAILED);
            assertThat(before.attempt()).isEqualTo(before.maxAttempts());
            assertThat(before.redrives()).isZero();
            assertThat(before.failedItems()).isNotEmpty();

            // Occupy the only worker and the only queue slot, so the redrive's enqueue must be refused.
            local.submit(new BatchHashRequest("SHA-256", List.of("blocked"), null, null));
            assertThat(crypto.awaitEntered("blocked"))
                    .as("the single worker must be parked inside the gated hash")
                    .isTrue();
            local.submit(new BatchHashRequest("SHA-256", List.of("filler"), null, null));

            standaloneMockMvc(local)
                    .perform(post("/api/v1/utils/jobs/{jobId}/redrive", before.jobId())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"expectedAttempt": 1}
                                    """))
                    .andExpect(status().isTooManyRequests())
                    .andExpect(jsonPath("$.success").value(false))
                    .andExpect(jsonPath("$.error").value("QUEUE_FULL"));

            // The persisted row is byte-identical: no attempt and no redrive were consumed.
            assertThat(local.getJob(before.jobId())).isEqualTo(before);
            assertThat(local.redriveLog(100)).isEmpty();
        } finally {
            crypto.release("blocked");
            local.shutdown();
        }
    }


    /**
     * DOD-11 / REQ-04: the listing route wins over {@code GET /{jobId}} for the literal id
     * {@code redrives}, clamps {@code limit} to 1..100, and carries no job-snapshot key.
     */
    @Test
    @DisplayName("GET /api/v1/utils/jobs/redrives - should list records without being shadowed by the {jobId} route")
    void shouldListRedriveRecordsWithoutBeingShadowedByJobIdRoute() throws Exception {
        // GET /{jobId} for the unknown id "redrives" would answer 404; the listing route answers 200.
        mockMvc.perform(get("/api/v1/utils/jobs/redrives"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.message").value("Job redrives retrieved"))
                .andExpect(jsonPath("$.data").isArray())
                .andExpect(jsonPath("$.data").isEmpty())
                .andExpect(jsonPath("$.data.jobId").doesNotExist())
                .andExpect(jsonPath("$.data.items").doesNotExist());

        // The 1..100 clamp is applied by the service, so out-of-range windows are answered, never rejected.
        for (String limit : List.of("0", "1", "100", "500")) {
            mockMvc.perform(get("/api/v1/utils/jobs/redrives").param("limit", limit))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data").isArray());
        }

        // A real accepted redrive is projected field for field by the listing route.
        Instant redrivenAt = Instant.parse("2026-12-08T10:00:00Z");
        doReturn(List.of(new JobRedriveRecord(REDRIVEN_JOB_ID, 1, 2, 1, 2, 1, redrivenAt)))
                .when(jobService).redriveLog(20);
        mockMvc.perform(get("/api/v1/utils/jobs/redrives"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].jobId").value(REDRIVEN_JOB_ID))
                .andExpect(jsonPath("$.data[0].previousAttempt").value(1))
                .andExpect(jsonPath("$.data[0].newAttempt").value(2))
                .andExpect(jsonPath("$.data[0].previousMaxAttempts").value(1))
                .andExpect(jsonPath("$.data[0].newMaxAttempts").value(2))
                .andExpect(jsonPath("$.data[0].redrives").value(1))
                .andExpect(jsonPath("$.data[0].redrivenAt").exists())
                // payload-free: no item, secret, fingerprint or request body reaches the operator
                .andExpect(jsonPath("$.data[0].items").doesNotExist())
                .andExpect(jsonPath("$.data[0].secretKey").doesNotExist())
                .andExpect(jsonPath("$.data[0].fingerprint").doesNotExist())
                .andExpect(jsonPath("$.data[0].error").doesNotExist())
                .andExpect(jsonPath("$.data[0].results").doesNotExist());
    }

    /**
     * DOD-05 / REQ-01, REQ-05: the force-cancel route answers 400 for every invalid body, 404
     * {@code JOB_NOT_FOUND} for an unknown id, 409 {@code JOB_CANCELLATION_CONFLICT} for a stale fence
     * or a non-{@code CANCELLING} row, and 200 with the persisted {@code CANCELLED} snapshot for the
     * stuck job - plus 200 on the idempotent retry, which writes no second record.
     */
    @Test
    @DisplayName("POST /api/v1/utils/jobs/{jobId}/force-cancel - should map the winning finalization and every refusal")
    void shouldForceCancelAndMapEveryRefusal() throws Exception {
        // 400: the fence is required and 1-based, the reason is 1..200 printable characters.
        for (String body : List.of("{}", "{\"reason\": \"no fence\"}",
                "{\"expectedAttempt\": 0, \"reason\": \"zero fence\"}",
                "{\"expectedAttempt\": null, \"reason\": \"null fence\"}",
                "{\"expectedAttempt\": 1}",
                "{\"expectedAttempt\": 1, \"reason\": \"   \"}",
                "{\"expectedAttempt\": 1, \"reason\": \"" + "a".repeat(201) + "\"}",
                "{\"expectedAttempt\": 1, \"reason\": \"line\\nbreak\"}",
                "{\"expectedAttempt\": 1, \"reason\": \"tab\\tseparated\"}")) {
            mockMvc.perform(post("/api/v1/utils/jobs/job-force-cancel-1/force-cancel")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(body))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.success").value(false))
                    .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));
        }

        // 404: an unknown id is the pre-existing JOB_NOT_FOUND, raised by the real service.
        mockMvc.perform(post("/api/v1/utils/jobs/does-not-exist/force-cancel")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"expectedAttempt": 1, "reason": "unknown job"}
                                """))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("JOB_NOT_FOUND"));

        // 409: a real COMPLETED row cannot be force-cancelled - only CANCELLING is this route's edge.
        String jobId = com.jayway.jsonpath.JsonPath.read(mockMvc.perform(post("/api/v1/utils/jobs/hash")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"algorithm": "SHA-256", "items": ["force-cancel-me"]}
                                """))
                .andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString(), "$.data.jobId");
        awaitStatus(jobService, jobId, JobStatus.COMPLETED);
        String snapshotBefore = com.jayway.jsonpath.JsonPath.read(
                mockMvc.perform(get("/api/v1/utils/jobs/{jobId}", jobId))
                        .andExpect(status().isOk())
                        .andReturn().getResponse().getContentAsString(), "$.data").toString();

        mockMvc.perform(post("/api/v1/utils/jobs/{jobId}/force-cancel", jobId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"expectedAttempt": 1, "reason": "already completed"}
                                """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("JOB_CANCELLATION_CONFLICT"));
        assertThat(com.jayway.jsonpath.JsonPath.read(
                mockMvc.perform(get("/api/v1/utils/jobs/{jobId}", jobId))
                        .andExpect(status().isOk())
                        .andReturn().getResponse().getContentAsString(), "$.data").toString())
                .isEqualTo(snapshotBefore);
        mockMvc.perform(get("/api/v1/utils/jobs/force-cancels"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").isEmpty());

        // 200 against the real service: a worker wedged inside a gated hash keeps the job CANCELLING
        // with its lease live, so only the operator fence can finalize it.
        RedriveCryptoService crypto = new RedriveCryptoService().gated("wedge");
        BatchHashJobService local = forceCancelService(crypto, 1, 1, 10);
        MockMvc http = standaloneMockMvc(local);
        try {
            BatchHashJobResponse accepted = local.submit(new BatchHashRequest(
                    "SHA-256", List.of("wedge", "tail"), null, null), "controller-force-cancel");
            assertThat(crypto.awaitEntered("wedge")).isTrue();
            awaitStatus(local, accepted.jobId(), JobStatus.RUNNING);
            http.perform(delete("/api/v1/utils/jobs/{jobId}", accepted.jobId()))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.status").value("CANCELLING"));

            // 409 for a stale generation fence on the CANCELLING row, and nothing is written.
            http.perform(post("/api/v1/utils/jobs/{jobId}/force-cancel", accepted.jobId())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"expectedAttempt": 2, "reason": "stale operator view"}
                                    """))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.error").value("JOB_CANCELLATION_CONFLICT"));
            assertThat(local.getJob(accepted.jobId()).status()).isEqualTo(JobStatus.CANCELLING);
            assertThat(local.forceCancelLog(100)).isEmpty();

            // 200 with the persisted CANCELLED snapshot.
            String forced = http.perform(post("/api/v1/utils/jobs/{jobId}/force-cancel", accepted.jobId())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"expectedAttempt": 1, "reason": "worker wedged behind a stalled hash"}
                                    """))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.success").value(true))
                    .andExpect(jsonPath("$.message").value("Job force-cancelled"))
                    .andExpect(jsonPath("$.data.jobId").value(accepted.jobId()))
                    .andExpect(jsonPath("$.data.status").value("CANCELLED"))
                    .andExpect(jsonPath("$.data.attempt").value(1))
                    .andExpect(jsonPath("$.data.completedAt").isNotEmpty())
                    // the withdrawal publishes no digest list and leaves no live lease behind
                    .andExpect(jsonPath("$.data.results").doesNotExist())
                    .andExpect(jsonPath("$.data.executionLeaseExpiresAt").doesNotExist())
                    .andReturn().getResponse().getContentAsString();
            String forcedData = com.jayway.jsonpath.JsonPath.read(forced, "$.data").toString();
            assertThat(local.getJob(accepted.jobId()).status()).isEqualTo(JobStatus.CANCELLED);

            // 200 idempotent retry: the same snapshot, and still exactly one operator record.
            String retried = http.perform(post("/api/v1/utils/jobs/{jobId}/force-cancel", accepted.jobId())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"expectedAttempt": 1, "reason": "operator retried the same fence"}
                                    """))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.status").value("CANCELLED"))
                    .andReturn().getResponse().getContentAsString();
            assertThat(com.jayway.jsonpath.JsonPath.read(retried, "$.data").toString())
                    .isEqualTo(forcedData);
            http.perform(get("/api/v1/utils/jobs/force-cancels"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.length()").value(1))
                    .andExpect(jsonPath("$.data[0].jobId").value(accepted.jobId()))
                    .andExpect(jsonPath("$.data[0].previousStatus").value("CANCELLING"))
                    .andExpect(jsonPath("$.data[0].status").value("CANCELLED"))
                    .andExpect(jsonPath("$.data[0].attempt").value(1))
                    // the winning reason is kept: the retry appended no second record
                    .andExpect(jsonPath("$.data[0].reason")
                            .value("worker wedged behind a stalled hash"));

            crypto.release("wedge");
            Thread.sleep(20L); // let the fenced worker return before teardown
        } finally {
            crypto.release("wedge");
            local.shutdown();
        }
    }

    /**
     * DOD-04 / REQ-01: every status of POST /{jobId}/restart - 400 VALIDATION_ERROR on an invalid
     * fence or reason, 404 JOB_NOT_FOUND on an unknown id, 409 JOB_RESTART_CONFLICT with a
     * byte-identical snapshot on a non-CANCELLED row, 202 with the requeued attempt+1 snapshot on a
     * real CANCELLED row, and 429 QUEUE_FULL with the CANCELLED snapshot restored when the
     * worker and queue are both occupied.
     */
    @Test
    @DisplayName("POST /api/v1/utils/jobs/{jobId}/restart - should map the accepted restart and every refusal")
    void shouldRestartCancelledJobAndMapEveryRefusal() throws Exception {
        // 400: the fence is required and 1-based; the reason is 1..200 printable characters.
        for (String body : List.of("{}",
                "{\"expectedAttempt\": 0, \"reason\": \"zero fence\"}",
                "{\"expectedAttempt\": null, \"reason\": \"null fence\"}",
                "{\"expectedAttempt\": 1}",
                "{\"expectedAttempt\": 1, \"reason\": \"   \"}",
                "{\"expectedAttempt\": 1, \"reason\": \"" + "a".repeat(201) + "\"}",
                "{\"expectedAttempt\": 1, \"reason\": \"line\\nbreak\"}",
                "{\"expectedAttempt\": 1, \"reason\": \"tab\\tseparated\"}")) {
            mockMvc.perform(post("/api/v1/utils/jobs/job-restart-1/restart")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(body))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.success").value(false))
                    .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));
        }

        // 404: an unknown id is the pre-existing JOB_NOT_FOUND, raised by the real service.
        mockMvc.perform(post("/api/v1/utils/jobs/does-not-exist/restart")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"expectedAttempt": 1, "reason": "unknown job"}
                                """))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("JOB_NOT_FOUND"));

        // 409: a real COMPLETED row is not CANCELLED, so the edge refuses without any drift.
        String jobId = com.jayway.jsonpath.JsonPath.read(mockMvc.perform(post("/api/v1/utils/jobs/hash")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"algorithm": "SHA-256", "items": ["restart-409-me"]}
                                """))
                .andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString(), "$.data.jobId");
        awaitStatus(jobService, jobId, JobStatus.COMPLETED);
        String snapshotBefore = com.jayway.jsonpath.JsonPath.read(
                mockMvc.perform(get("/api/v1/utils/jobs/{jobId}", jobId))
                        .andExpect(status().isOk())
                        .andReturn().getResponse().getContentAsString(), "$.data").toString();
        mockMvc.perform(post("/api/v1/utils/jobs/{jobId}/restart", jobId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"expectedAttempt": 1, "reason": "not a cancelled job"}
                                """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("JOB_RESTART_CONFLICT"));
        assertThat(com.jayway.jsonpath.JsonPath.read(
                mockMvc.perform(get("/api/v1/utils/jobs/{jobId}", jobId))
                        .andExpect(status().isOk())
                        .andReturn().getResponse().getContentAsString(), "$.data").toString())
                .isEqualTo(snapshotBefore);
        mockMvc.perform(get("/api/v1/utils/jobs/restarts"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").isEmpty());

        // 202: a worker wedged inside a gated hash is finalized to CANCELLED through the operator's
        // fence, and the restart requeues the same row as attempt + 1.
        RedriveCryptoService crypto = new RedriveCryptoService().gated("wedge");
        BatchHashJobService local = redriveService(crypto, 1, 3, 1, 10);
        MockMvc http = standaloneMockMvc(local);
        try {
            BatchHashJobResponse accepted = local.submit(new BatchHashRequest(
                    "SHA-256", List.of("wedge", "tail"), null, null), "controller-restart");
            assertThat(crypto.awaitEntered("wedge")).isTrue();
            awaitStatus(local, accepted.jobId(), JobStatus.RUNNING);
            http.perform(delete("/api/v1/utils/jobs/{jobId}", accepted.jobId()))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.status").value("CANCELLING"));
            http.perform(post("/api/v1/utils/jobs/{jobId}/force-cancel", accepted.jobId())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"expectedAttempt\": 1, \"reason\": \"worker wedged\"}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.status").value("CANCELLED"));

            String restarted = http.perform(post("/api/v1/utils/jobs/{jobId}/restart", accepted.jobId())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"expectedAttempt\": 1, \"reason\": \"accidental cancellation\"}"))
                    .andExpect(status().isAccepted())
                    .andExpect(jsonPath("$.success").value(true))
                    .andExpect(jsonPath("$.data.jobId").value(accepted.jobId()))
                    .andExpect(jsonPath("$.data.status").value("QUEUED"))
                    .andExpect(jsonPath("$.data.attempt").value(2))
                    .andExpect(jsonPath("$.data.maxAttempts").value(2))
                    .andExpect(jsonPath("$.data.restarts").value(1))
                    .andExpect(jsonPath("$.data.maxRestarts").value(3))
                    .andExpect(jsonPath("$.data.results").doesNotExist())
                    .andExpect(jsonPath("$.data.executionLeaseExpiresAt").doesNotExist())
                    .andReturn().getResponse().getContentAsString();
            assertThat(com.jayway.jsonpath.JsonPath.read(restarted, "$.data").toString())
                    .isEqualTo(com.jayway.jsonpath.JsonPath.read(
                            http.perform(get("/api/v1/utils/jobs/{jobId}", accepted.jobId()))
                                    .andExpect(status().isOk())
                                    .andReturn().getResponse().getContentAsString(), "$.data").toString());

            // A restart from the old generation is a stale fence: 409, no second record.
            http.perform(post("/api/v1/utils/jobs/{jobId}/restart", accepted.jobId())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"expectedAttempt\": 1, \"reason\": \"stale fence\"}"))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.error").value("JOB_RESTART_CONFLICT"));
            http.perform(get("/api/v1/utils/jobs/restarts"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.length()").value(1))
                    .andExpect(jsonPath("$.data[0].jobId").value(accepted.jobId()))
                    .andExpect(jsonPath("$.data[0].previousAttempt").value(1))
                    .andExpect(jsonPath("$.data[0].newAttempt").value(2));
        } finally {
            crypto.release("wedge");
            local.shutdown();
        }

        // 429: the only worker and the only queue slot are occupied, so the restart's enqueue is
        // refused and the CANCELLED snapshot is restored exactly, with no restart consumed.
        RedriveCryptoService crypto2 = new RedriveCryptoService().gated("blocked");
        BatchHashJobService full = redriveService(crypto2, 1, 3, 1, 1);
        MockMvc httpFull = standaloneMockMvc(full);
        try {
            full.submit(new BatchHashRequest("SHA-256", List.of("blocked"), null, null),
                    "controller-restart-full");
            assertThat(crypto2.awaitEntered("blocked")).isTrue();
            BatchHashJobResponse target = full.submit(
                    new BatchHashRequest("SHA-256", List.of("victim"), null, null), "controller-restart-full");
            assertThat(full.cancel(target.jobId()).status()).isEqualTo(JobStatus.CANCELLED);
            // Occupy the only queue slot after the target is CANCELLED, so the restart's
            // enqueue must be refused by the saturated executor.
            full.submit(new BatchHashRequest("SHA-256", List.of("filler"), null, null),
                    "controller-restart-full");
            BatchHashJobResponse before = full.getJob(target.jobId());
            httpFull.perform(post("/api/v1/utils/jobs/{jobId}/restart", target.jobId())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"expectedAttempt\": 1, \"reason\": \"queue is full\"}"))
                    .andExpect(status().isTooManyRequests())
                    .andExpect(jsonPath("$.success").value(false))
                    .andExpect(jsonPath("$.error").value("QUEUE_FULL"));
            assertThat(full.getJob(target.jobId())).isEqualTo(before);
            assertThat(full.restartLog(100)).isEmpty();
        } finally {
            crypto2.release("blocked");
            full.shutdown();
        }
    }

    /**
     * DOD-04 / REQ-01: an invalid restart body is answered by the 400 path before the service runs -
     * even against a live CANCELLED row - so every refusal leaves the row byte-identical and
     * consumes neither a restart budget nor a log record.
     */
    @Test
    @DisplayName("POST /api/v1/utils/jobs/{jobId}/restart - should validate the body before lookup")
    void shouldValidateRestartBodyBeforeLookup() throws Exception {
        RedriveCryptoService crypto = new RedriveCryptoService().gated("wedge");
        BatchHashJobService local = redriveService(crypto, 1, 3, 1, 10);
        MockMvc http = standaloneMockMvc(local);
        try {
            BatchHashJobResponse accepted = local.submit(new BatchHashRequest(
                    "SHA-256", List.of("wedge"), null, null), "controller-restart-validation");
            assertThat(crypto.awaitEntered("wedge")).isTrue();
            awaitStatus(local, accepted.jobId(), JobStatus.RUNNING);
            http.perform(delete("/api/v1/utils/jobs/{jobId}", accepted.jobId()))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.status").value("CANCELLING"));
            http.perform(post("/api/v1/utils/jobs/{jobId}/force-cancel", accepted.jobId())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"expectedAttempt\": 1, \"reason\": \"operator fence\"}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.status").value("CANCELLED"));
            BatchHashJobResponse before = local.getJob(accepted.jobId());

            for (String body : List.of("{}",
                    "{\"reason\": \"no fence\"}",
                    "{\"expectedAttempt\": 0, \"reason\": \"zero fence\"}",
                    "{\"expectedAttempt\": 1}",
                    "{\"expectedAttempt\": 1, \"reason\": \"tab\\tseparated\"}")) {
                http.perform(post("/api/v1/utils/jobs/{jobId}/restart", accepted.jobId())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(body))
                        .andExpect(status().isBadRequest())
                        .andExpect(jsonPath("$.success").value(false))
                        .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));
            }

            // None of the refusals touched the row or the budget.
            assertThat(local.getJob(accepted.jobId())).isEqualTo(before);
            assertThat(local.restartLog(100)).isEmpty();
        } finally {
            crypto.release("wedge");
            local.shutdown();
        }
    }

    /**
     * DOD-05 / REQ-04: the restarts list route answers 200 with an empty payload - the
     * {@code /restarts} mapping is alive on its own and does not shadow the {@code {jobId}}
     * route. The clamped limit is read through, and a stubbed winning record is inspected field by
     * field: it is payload-free.
     */
    @Test
    @DisplayName("GET /api/v1/utils/jobs/restarts - should list records without being shadowed by the {jobId} route")
    void shouldListRestartRecordsWithoutBeingShadowedByJobIdRoute() throws Exception {
        // GET /{jobId} on the unknown id "restarts" would answer 404; the list route answers 200.
        mockMvc.perform(get("/api/v1/utils/jobs/restarts"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.message").value("Job restarts retrieved"))
                .andExpect(jsonPath("$.data").isArray())
                .andExpect(jsonPath("$.data").isEmpty())
                .andExpect(jsonPath("$.data.jobId").doesNotExist())
                .andExpect(jsonPath("$.data.items").doesNotExist());

        for (String limit : List.of("0", "1", "100", "500")) {
            mockMvc.perform(get("/api/v1/utils/jobs/restarts").param("limit", limit))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data").isArray());
        }
        verify(jobService).restartLog(500);

        // Newest first with the payload-free record, field by field.
        Instant restartedAt = Instant.parse("2027-01-02T10:00:00Z");
        doReturn(List.of(new JobRestartRecord(RESTARTED_JOB_ID, 1, 2, 1, 2, 1, "operator restart", restartedAt)))
                .when(jobService).restartLog(20);
        mockMvc.perform(get("/api/v1/utils/jobs/restarts"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].jobId").value(RESTARTED_JOB_ID))
                .andExpect(jsonPath("$.data[0].previousAttempt").value(1))
                .andExpect(jsonPath("$.data[0].newAttempt").value(2))
                .andExpect(jsonPath("$.data[0].previousMaxAttempts").value(1))
                .andExpect(jsonPath("$.data[0].newMaxAttempts").value(2))
                .andExpect(jsonPath("$.data[0].restarts").value(1))
                .andExpect(jsonPath("$.data[0].reason").value("operator restart"))
                .andExpect(jsonPath("$.data[0].restartedAt").exists())
                // payload-free: eight scalars only, no item text, digest list or identity
                .andExpect(jsonPath("$.data[0].items").doesNotExist())
                .andExpect(jsonPath("$.data[0].results").doesNotExist())
                .andExpect(jsonPath("$.data[0].secretKey").doesNotExist())
                .andExpect(jsonPath("$.data[0].fingerprint").doesNotExist())
                .andExpect(jsonPath("$.data[0].error").doesNotExist());
    }

    /**
     * DOD-06 / REQ-04: the listing literal wins over {@code GET /{jobId}}, reads newest-first, clamps
     * {@code limit} to 1..100 through the service, answers an empty list when unpopulated and carries
     * no job-snapshot key.
     */
    @Test
    @DisplayName("GET /api/v1/utils/jobs/force-cancels - should list records without being shadowed by the {jobId} route")
    void shouldListForceCancelRecordsWithoutBeingShadowedByJobIdRoute() throws Exception {
        // GET /{jobId} for the unknown id "force-cancels" would answer 404; the listing route answers 200.
        mockMvc.perform(get("/api/v1/utils/jobs/force-cancels"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.message").value("Job force-cancels retrieved"))
                .andExpect(jsonPath("$.data").isArray())
                .andExpect(jsonPath("$.data").isEmpty())
                .andExpect(jsonPath("$.data.jobId").doesNotExist())
                .andExpect(jsonPath("$.data.items").doesNotExist());

        // The 1..100 clamp is applied by the service, so out-of-range windows are answered, never rejected.
        for (String limit : List.of("0", "1", "100", "500")) {
            mockMvc.perform(get("/api/v1/utils/jobs/force-cancels").param("limit", limit))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data").isArray());
        }
        verify(jobService).forceCancelLog(500); // the raw window is handed to the clamping read

        // Newest first: the service's order is the response's order, field for field.
        Instant newest = Instant.parse("2026-12-08T10:00:05Z");
        Instant older = Instant.parse("2026-12-08T10:00:00Z");
        doReturn(List.of(
                new JobForceCancelRecord("job-forced-2", 2, JobStatus.CANCELLING, JobStatus.CANCELLED, 1, 0,
                        "newer", newest),
                new JobForceCancelRecord("job-forced-1", 1, JobStatus.CANCELLING, JobStatus.CANCELLED, 0, 1,
                        "older", older)))
                .when(jobService).forceCancelLog(20);
        mockMvc.perform(get("/api/v1/utils/jobs/force-cancels"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.data[0].jobId").value("job-forced-2"))
                .andExpect(jsonPath("$.data[0].attempt").value(2))
                .andExpect(jsonPath("$.data[0].previousStatus").value("CANCELLING"))
                .andExpect(jsonPath("$.data[0].status").value("CANCELLED"))
                .andExpect(jsonPath("$.data[0].redrives").value(1))
                .andExpect(jsonPath("$.data[0].autoFailovers").value(0))
                .andExpect(jsonPath("$.data[0].reason").value("newer"))
                .andExpect(jsonPath("$.data[0].forcedAt").exists())
                .andExpect(jsonPath("$.data[1].jobId").value("job-forced-1"))
                // payload-free: eight scalars only, no item, digest, dedup key, algorithm or identity
                .andExpect(jsonPath("$.data[0].items").doesNotExist())
                .andExpect(jsonPath("$.data[0].results").doesNotExist())
                .andExpect(jsonPath("$.data[0].idempotencyKey").doesNotExist())
                .andExpect(jsonPath("$.data[0].algorithm").doesNotExist())
                .andExpect(jsonPath("$.data[0].secretKey").doesNotExist())
                .andExpect(jsonPath("$.data[0].clientKey").doesNotExist())
                .andExpect(jsonPath("$.data[0].fingerprint").doesNotExist());
    }

    private static void awaitStatus(BatchHashJobService service, String jobId, JobStatus expected)
            throws InterruptedException {
        Instant deadline = Instant.now().plusSeconds(AUTO_FAILOVER_AWAIT_SECONDS);
        JobStatus seen = null;
        while (Instant.now().isBefore(deadline)) {
            seen = service.getJob(jobId).status();
            if (seen == expected) {
                return;
            }
            Thread.sleep(5L);
        }
        assertThat(seen).as("job %s never reached %s", jobId, expected).isEqualTo(expected);
    }

    /** Test clock the service derives its lease, heartbeat and reap instants from. */
    private static final class TestClock extends Clock {

        private final AtomicReference<Instant> now;

        private TestClock(Instant start) {
            this.now = new AtomicReference<>(start);
        }

        private void advanceSeconds(long seconds) {
            now.updateAndGet(current -> current.plusSeconds(seconds));
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now.get();
        }
    }

    /** {@link CryptoService} whose listed items block inside {@code hash} until released. */
    private static final class GatedCryptoService extends CryptoService {

        private final Map<String, Gate> gates = new ConcurrentHashMap<>();

        private GatedCryptoService(String... gatedItems) {
            for (String item : gatedItems) {
                gates.put(item, new Gate());
            }
        }

        private boolean awaitEntered(String item) throws InterruptedException {
            Gate gate = gates.get(item);
            return gate != null && gate.entered.await(AUTO_FAILOVER_AWAIT_SECONDS, TimeUnit.SECONDS);
        }

        private void release(String item) {
            Gate gate = gates.get(item);
            if (gate != null) {
                gate.released.countDown();
            }
        }

        @Override
        public HashResponse hash(HashRequest request) {
            Gate gate = gates.get(request.content());
            if (gate != null) {
                gate.entered.countDown();
                try {
                    gate.released.await(AUTO_FAILOVER_AWAIT_SECONDS, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return super.hash(request);
        }

        private static final class Gate {
            private final CountDownLatch entered = new CountDownLatch(1);
            private final CountDownLatch released = new CountDownLatch(1);
        }
    }


    /** Standalone MVC over one controller and a real service, so the route is proven end to end. */
    private static MockMvc standaloneMockMvc(BatchHashJobService service) {
        return MockMvcBuilders.standaloneSetup(new BatchJobController(service))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    /** Redrive fixture: explicit budgets, one client slot unless overridden, no clock games. */
    private static BatchHashJobService redriveService(CryptoService crypto, int maxAttempts,
            int maxRedrives, int workerCount, int queueCapacity) {
        return new BatchHashJobService(crypto, workerCount, queueCapacity, 300, maxAttempts, 30, 5000, 10,
                1000, 0L, 1000, 0, maxRedrives, Clock.systemUTC());
    }

    /** Force-cancel fixture: explicit lease and client floor, no journal, no clock games. */
    private static BatchHashJobService forceCancelService(CryptoService crypto, int workerCount,
            int queueCapacity, int maxActiveJobsPerClient) {
        return new BatchHashJobService(crypto, workerCount, queueCapacity, 300, 3, 30, 5000,
                maxActiveJobsPerClient, Clock.systemUTC(), null);
    }

    /**
     * {@link CryptoService} that fails a designated item on its first {@code failures} hashes (an item
     * failure, not a whole-attempt fault) and can park the worker inside a gated item.
     */
    private static final class RedriveCryptoService extends CryptoService {

        private final Map<String, AtomicInteger> remainingFailures = new ConcurrentHashMap<>();
        private final Map<String, Gate> gates = new ConcurrentHashMap<>();

        private RedriveCryptoService failing(String item, int failures) {
            remainingFailures.put(item, new AtomicInteger(failures));
            return this;
        }

        private RedriveCryptoService gated(String item) {
            gates.put(item, new Gate());
            return this;
        }

        private boolean awaitEntered(String item) throws InterruptedException {
            Gate gate = gates.get(item);
            return gate != null && gate.entered.await(AUTO_FAILOVER_AWAIT_SECONDS, TimeUnit.SECONDS);
        }

        private void release(String item) {
            Gate gate = gates.get(item);
            if (gate != null) {
                gate.released.countDown();
            }
        }

        @Override
        public HashResponse hash(HashRequest request) {
            AtomicInteger remaining = remainingFailures.get(request.content());
            if (remaining != null && remaining.getAndUpdate(n -> n > 0 ? n - 1 : 0) > 0) {
                throw new IllegalStateException("transient hashing failure for " + request.content());
            }
            Gate gate = gates.get(request.content());
            if (gate != null) {
                gate.entered.countDown();
                try {
                    gate.released.await(AUTO_FAILOVER_AWAIT_SECONDS, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return super.hash(request);
        }

        private static final class Gate {
            private final CountDownLatch entered = new CountDownLatch(1);
            private final CountDownLatch released = new CountDownLatch(1);
        }
    }
}
