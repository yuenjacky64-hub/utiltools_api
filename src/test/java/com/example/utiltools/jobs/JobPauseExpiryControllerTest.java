package com.example.utiltools.jobs;

import com.example.utiltools.crypto.dto.HashRequest;
import com.example.utiltools.crypto.dto.HashResponse;
import com.example.utiltools.crypto.service.CryptoService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * DOD-10 / REQ-05: the observable pause-expiry lifecycle over the real routes - {@code GET}
 * reports {@code FAILED} with {@code error=JOB_PAUSE_EXPIRED} and no {@code pausedAt},
 * {@code POST .../resume} and a later {@code DELETE} answer their existing 409 conflicts, and
 * {@code POST .../retry} restarts the expired attempt (when it is otherwise eligible) from the
 * retained checkpoint instead of rehashing the durably hashed prefix.
 *
 * <p>The property is exercised through the real {@code utiltools.jobs.max-pause-seconds=60}
 * binding, so the bound is the one the managed {@link BatchHashJobService} bean was constructed
 * with, and expiry is driven through that bean's public
 * {@link BatchHashJobService#reapExpiredExecutions(Instant)} - the body of the
 * {@code JOBS_REAP_EXPIRED_EXECUTIONS} pass.</p>
 *
 * <p>Two context tweaks keep the sweep deterministic. A {@code @Primary} mutable {@link Clock}
 * makes the pause boundary exact (the whole app reads it, including the service's
 * {@code Instant.now(clock)}), and every {@code @Scheduled} maintenance cadence is pushed far
 * beyond the test window: the app resolves the {@code @Scheduled} binder against its single
 * {@code taskScheduler} bean by name ({@code MaintenanceSchedulingConfig}), so that bean cannot be
 * swapped for a no-op scheduler here without disabling bean-definition overriding. A
 * {@code @Primary} counting {@link CryptoService} gates one item so the job can be caught
 * mid-flight and paused from {@code RUNNING} rather than from a racy sample of a fast batch.</p>
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "utiltools.jobs.max-pause-seconds=60",
        // No maintenance pass may fire on its own inside the test window: the pause bound, the
        // lease reaper, retention and every other sweep stay silent until the test drives one.
        "utiltools.jobs.execution-reaper-interval-ms=3600000",
        "utiltools.jobs.cleanup-interval-ms=3600000",
        "utiltools.audit.cleanup-interval-ms=3600000",
        "utiltools.ratelimit.cleanup-interval-ms=3600000",
        "utiltools.resilience.probe-reaper-interval-ms=3600000",
        "utiltools.resilience.fallback-cache-sweep-interval-ms=3600000",
        "utiltools.contact.reaper-interval-ms=3600000",
        "utiltools.contact.retry-scan-interval-ms=3600000"
})
class JobPauseExpiryControllerTest {

    private static final String JOBS = "/api/v1/utils/jobs";
    private static final String GATED_ITEM = "bravo";
    private static final Instant START = Instant.parse("2026-03-01T09:00:00Z");

    /** The one clock the whole context reads (see the class comment). */
    private static final ControllerClock CLOCK = new ControllerClock(START);

    /** The one {@link CryptoService} the context hashes with, so one item can be held in flight. */
    private static final GatedCrypto CTRL_CRYPTO = new GatedCrypto(GATED_ITEM);

    @TestConfiguration
    static class PauseExpiryTestConfig {

        @Bean
        @Primary
        Clock mutableJobClock() {
            return CLOCK;
        }

        @Bean
        @Primary
        CryptoService gatedCryptoService() {
            return CTRL_CRYPTO;
        }
    }

    /** A clock the test moves by hand, so the pause boundary is exact rather than sampled. */
    static final class ControllerClock extends Clock {

        private volatile Instant now;

        ControllerClock(Instant start) {
            this.now = start;
        }

        void advanceSeconds(long seconds) {
            this.now = this.now.plusSeconds(seconds);
        }

        @Override
        public ZoneId getZone() {
            return java.time.ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private BatchHashJobService service;

    @AfterEach
    void tearDown() {
        // Never leave a worker parked inside the gate: the context outlives this class and its
        // @PreDestroy drain must be able to finish.
        CTRL_CRYPTO.release(GATED_ITEM);
    }

    @Test
    @DisplayName("DOD-10: an expired pause is FAILED/JOB_PAUSE_EXPIRED on GET, refuses resume and "
            + "DELETE, and retries from the retained checkpoint")
    void expiredPauseShowsFailedOnGetAndRetryResumesFromCheckpoint() throws Exception {
        // -- Submit: the worker hashes "alpha", then parks inside the gate on "bravo", so the job
        //    is caught in flight and can be paused from RUNNING (PAUSING until that worker reaches
        //    the item boundary).
        MvcResult submitted = mockMvc.perform(post(JOBS + "/hash")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"algorithm\":\"SHA-256\",\"items\":[\"alpha\",\"bravo\",\"charlie\"]}"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.status").value(org.hamcrest.Matchers.anyOf(
                        org.hamcrest.Matchers.is("QUEUED"), org.hamcrest.Matchers.is("RUNNING"))))
                .andExpect(jsonPath("$.data.attempt").value(1))
                .andReturn();
        String jobId = jsonText(submitted, "jobId");
        assertThat(jobId).isNotBlank();
        assertThat(CTRL_CRYPTO.awaitEntered(GATED_ITEM)).isTrue();

        mockMvc.perform(post(JOBS + "/{jobId}/pause", jobId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedAttempt\":1,\"reason\":\"operator hold\"}"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.jobId").value(jobId))
                .andExpect(jsonPath("$.data.status").value("PAUSING"))
                .andExpect(jsonPath("$.data.pausedAt").isNotEmpty());

        // The worker reaches its boundary and settles the pause: still attempt 1, checkpoint kept.
        CTRL_CRYPTO.release(GATED_ITEM);
        BatchHashJobResponse paused = awaitStatus(jobId, JobStatus.PAUSED);
        assertThat(paused.attempt()).isEqualTo(1);
        assertThat(paused.completedItems()).isEqualTo(2);
        Instant pausedAt = paused.pausedAt();
        assertThat(pausedAt).isNotNull();

        // -- Before the boundary nothing moves, even though the bound is armed.
        assertThat(service.reapExpiredExecutions(pausedAt.plusSeconds(59))).isZero();
        mockMvc.perform(get(JOBS + "/{jobId}", jobId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("PAUSED"))
                .andExpect(jsonPath("$.data.pausedAt").isNotEmpty());

        // -- At the inclusive boundary pausedAt + 60 <= now the sweep expires the pause.
        CLOCK.advanceSeconds(60);
        Instant boundary = CLOCK.instant();
        assertThat(service.reapExpiredExecutions(boundary)
                + service.reapExpiredExecutions(boundary)).isEqualTo(1);

        // -- The observable lifecycle: FAILED with the bounded error, no pause projection, the
        //    checkpoint and attempt number retained, results still unpublished.
        mockMvc.perform(get(JOBS + "/{jobId}", jobId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.jobId").value(jobId))
                .andExpect(jsonPath("$.data.status").value("FAILED"))
                .andExpect(jsonPath("$.data.error").value(BatchHashJobService.JOB_PAUSE_EXPIRED))
                .andExpect(jsonPath("$.data.pausedAt").doesNotExist())
                .andExpect(jsonPath("$.data.executionLeaseExpiresAt").doesNotExist())
                .andExpect(jsonPath("$.data.lastHeartbeatAt").doesNotExist())
                .andExpect(jsonPath("$.data.results").doesNotExist())
                .andExpect(jsonPath("$.data.attempt").value(1))
                .andExpect(jsonPath("$.data.completedItems").value(2))
                .andExpect(jsonPath("$.data.succeededItems.length()").value(2))
                .andExpect(jsonPath("$.data.attempts.length()").value(1))
                .andExpect(jsonPath("$.data.attempts[0].attempt").value(1))
                .andExpect(jsonPath("$.data.attempts[0].status").value("FAILED"))
                .andExpect(jsonPath("$.data.attempts[0].error")
                        .value(BatchHashJobService.JOB_PAUSE_EXPIRED))
                .andExpect(jsonPath("$.data.attempts[0].completedAt").isNotEmpty());

        // The list filter reports the new status, with no new route and no new field.
        mockMvc.perform(get(JOBS).param("status", "FAILED"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].jobId").value(jobId))
                .andExpect(jsonPath("$.data[0].error").value(BatchHashJobService.JOB_PAUSE_EXPIRED));
        mockMvc.perform(get(JOBS).param("status", "PAUSED"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(0));

        // -- Resume refuses the expired job with its existing 409, and a later DELETE does too:
        //    FAILED is not cancellable, so the expiry's terminal write is never overwritten.
        mockMvc.perform(post(JOBS + "/{jobId}/resume", jobId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedAttempt\":1,\"reason\":\"too late\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("JOB_PAUSE_CONFLICT"));
        mockMvc.perform(delete(JOBS + "/{jobId}", jobId))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("JOB_CANCELLATION_CONFLICT"));
        mockMvc.perform(get(JOBS + "/{jobId}", jobId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("FAILED"))
                .andExpect(jsonPath("$.data.error").value(BatchHashJobService.JOB_PAUSE_EXPIRED))
                .andExpect(jsonPath("$.data.attempt").value(1));

        // -- Retry: the expired attempt 1 is FAILED and inside the attempt budget, so the existing
        //    retry accepts it and restarts at attempt 2 from the retained checkpoint.
        assertThat(CTRL_CRYPTO.count("alpha")).isEqualTo(1);
        assertThat(CTRL_CRYPTO.count(GATED_ITEM)).isEqualTo(1);
        assertThat(CTRL_CRYPTO.count("charlie")).isZero();

        mockMvc.perform(post(JOBS + "/{jobId}/retry", jobId))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.status").value("QUEUED"))
                .andExpect(jsonPath("$.data.attempt").value(2))
                .andExpect(jsonPath("$.data.error").doesNotExist())
                .andExpect(jsonPath("$.data.completedItems").value(2))
                .andExpect(jsonPath("$.data.results").doesNotExist());

        BatchHashJobResponse completed = awaitStatus(jobId, JobStatus.COMPLETED);
        assertThat(completed.attempt()).isEqualTo(2);
        assertThat(completed.results()).hasSize(3);
        assertThat(completed.attempts()).hasSize(2);
        assertThat(completed.attempts().get(0).status()).isEqualTo(JobStatus.FAILED);
        assertThat(completed.attempts().get(0).error())
                .isEqualTo(BatchHashJobService.JOB_PAUSE_EXPIRED);
        assertThat(completed.attempts().get(1).status()).isEqualTo(JobStatus.COMPLETED);
        // The checkpoint was honoured: only the item the pause never reached was hashed again.
        assertThat(CTRL_CRYPTO.count("alpha")).isEqualTo(1);
        assertThat(CTRL_CRYPTO.count(GATED_ITEM)).isEqualTo(1);
        assertThat(CTRL_CRYPTO.count("charlie")).isEqualTo(1);

        mockMvc.perform(get(JOBS + "/{jobId}", jobId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("COMPLETED"))
                .andExpect(jsonPath("$.data.error").doesNotExist())
                .andExpect(jsonPath("$.data.pausedAt").doesNotExist())
                .andExpect(jsonPath("$.data.results.length()").value(3));
    }

    // ------------------------------------------------------------------ helpers

    private BatchHashJobResponse awaitStatus(String jobId, JobStatus expected) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        BatchHashJobResponse snapshot = service.getJob(jobId);
        while (snapshot.status() != expected && System.nanoTime() < deadline) {
            Thread.sleep(10L);
            snapshot = service.getJob(jobId);
        }
        assertThat(snapshot.status()).isEqualTo(expected);
        return snapshot;
    }

    private static String jsonText(MvcResult result, String field) throws Exception {
        return com.jayway.jsonpath.JsonPath.read(
                result.getResponse().getContentAsString(), "$.data." + field);
    }

    // ------------------------------------------------------------------ test doubles

    /**
     * A {@link CryptoService} that counts per-item hash invocations and can hold one item inside
     * {@code hash}, so the job under test can be paused while it is genuinely {@code RUNNING}.
     */
    static final class GatedCrypto extends CryptoService {

        private final ConcurrentHashMap<String, AtomicInteger> hashes = new ConcurrentHashMap<>();
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private final String gatedItem;

        GatedCrypto(String gatedItem) {
            this.gatedItem = gatedItem;
        }

        boolean awaitEntered(String item) {
            assertThat(item).isEqualTo(gatedItem);
            try {
                return entered.await(20, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("interrupted waiting for " + item, e);
            }
        }

        void release(String item) {
            if (item.equals(gatedItem)) {
                release.countDown();
            }
        }

        int count(String item) {
            AtomicInteger counter = hashes.get(item);
            return counter == null ? 0 : counter.get();
        }

        @Override
        public HashResponse hash(HashRequest request) {
            String content = request.content();
            hashes.computeIfAbsent(content, key -> new AtomicInteger()).incrementAndGet();
            if (content.equals(gatedItem)) {
                entered.countDown();
                try {
                    if (!release.await(30, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("gate for " + content + " was never released");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("interrupted inside hash(" + content + ")", e);
                }
            }
            return super.hash(request);
        }
    }
}
