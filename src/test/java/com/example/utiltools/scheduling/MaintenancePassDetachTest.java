package com.example.utiltools.scheduling;

import com.example.utiltools.common.GlobalExceptionHandler;
import com.example.utiltools.resilience.CircuitState;
import com.example.utiltools.resilience.PassResetConflictException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * DOD-01 / DOD-02 / DOD-03 / DOD-06: the operator-fenced detach of a wedged maintenance attempt
 * (REQ-01..REQ-06).
 *
 * <p>A latch-controlled body ignores interruption, so it stays published as the pass's abandoned
 * attempt with a stable {@code abandonedAttemptId}. The tests prove that detaching with that exact
 * token releases the attempt slot exactly once, admits a fresh body while the detached thread is
 * still alive, survives the detached thread's late exit without drifting
 * {@code liveAttemptThreads} or clearing a newer abandoned flag, refuses every non-matching request
 * without mutating the pass row or the guard's audit trail, and that
 * {@code GET /maintenance/passes} stays strictly read-only.</p>
 */
@DisplayName("Operator detach of a wedged maintenance attempt (MaintenancePassDetachTest)")
final class MaintenancePassDetachTest {

    private static final Instant START = Instant.parse("2026-01-01T00:00:00Z");
    private static final long TIMEOUT_MS = 120L;
    private static final MaintenancePass PASS = MaintenancePass.CONTACT_REAP_SCHEDULED;
    private static final String DETACH_PATH =
            "/api/v1/utils/maintenance/passes/" + PASS.name() + "/detach";

    private final MutableClock clock = new MutableClock(START);
    /** Every latch is released by {@link #tearDown()} so a failing assertion cannot leak a thread. */
    private final List<CountDownLatch> latches = new CopyOnWriteArrayList<>();

    private MaintenanceTaskScheduler taskScheduler;
    private MaintenancePassGuard guard;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        MaintenanceSchedulingProperties properties = new MaintenanceSchedulingProperties(
                8, "maintenance-", 5, 5, 1, 60_000L, 10_000L, TIMEOUT_MS);
        taskScheduler = new MaintenanceTaskScheduler(properties);
        taskScheduler.initialize();
        guard = new MaintenancePassGuard(properties, clock);
        mockMvc = buildMockMvc(new SchedulerStatusController(taskScheduler, properties, guard));
    }

    @AfterEach
    void tearDown() throws Exception {
        for (CountDownLatch latch : latches) {
            latch.countDown();
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (guard != null && guard.liveAttemptThreads() > 0 && System.nanoTime() < deadline) {
            Thread.sleep(20L);
        }
        if (taskScheduler != null) {
            taskScheduler.shutdown();
            taskScheduler = null;
        }
    }

    @Test
    @DisplayName("detaching the exact abandoned attempt clears the slot once and leaves the breaker untouched")
    void shouldDetachAbandonedAttemptOnceAndClearTheSlot() throws Exception {
        CountDownLatch stuck = latch();
        AtomicReference<Thread> attemptThread = new AtomicReference<>();
        MaintenancePassGuard.PassSnapshot abandoned = abandon(stuck, attemptThread);

        String token = abandoned.abandonedAttemptId();
        assertThat(abandoned.overrunning()).isTrue();
        assertThat(token)
                .as("the abandoned attempt carries a bounded, stable attemptId")
                .isNotNull()
                .startsWith(PASS.name() + "-")
                .hasSizeLessThanOrEqualTo(MaintenancePassGuard.MAX_ATTEMPT_ID_LENGTH);
        assertThat(abandoned.state()).isEqualTo(CircuitState.CLOSED);
        assertThat(abandoned.consecutiveFailures()).isEqualTo(1);
        assertThat(abandoned.timeouts()).isEqualTo(1);
        assertThat(abandoned.detaches()).isZero();
        assertThat(abandoned.lastDetachAt()).isNull();
        int auditBefore = guard.auditSize();

        mockMvc.perform(post(DETACH_PATH).contentType(MediaType.APPLICATION_JSON)
                        .content(detachBody(token, "operator detached a wedged attempt")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.pass").value(PASS.name()))
                .andExpect(jsonPath("$.data.overrunning").value(false))
                .andExpect(jsonPath("$.data.abandonedAttemptId").value(nullValue()))
                .andExpect(jsonPath("$.data.detaches").value(1))
                .andExpect(jsonPath("$.data.lastDetachAt").value(START.toString()))
                .andExpect(jsonPath("$.data.state").value(CircuitState.CLOSED.name()))
                .andExpect(jsonPath("$.data.consecutiveFailures").value(1))
                .andExpect(jsonPath("$.data.timeouts").value(1))
                .andExpect(jsonPath("$.data.failed").value(1));

        MaintenancePassGuard.PassSnapshot detached = row(guard, PASS);
        assertThat(detached.overrunning()).isFalse();
        assertThat(detached.abandonedAttemptId()).isNull();
        assertThat(detached.detaches()).isEqualTo(1L);
        assertThat(detached.lastDetachAt()).isEqualTo(START);
        assertThat(detached.state())
                .as("detach is not a circuit transition").isEqualTo(CircuitState.CLOSED);
        assertThat(detached.failed()).isEqualTo(abandoned.failed());
        assertThat(detached.timeouts()).isEqualTo(abandoned.timeouts());
        assertThat(detached.consecutiveFailures()).isEqualTo(abandoned.consecutiveFailures());
        assertThat(guard.auditSize())
                .as("detach never writes to the guard's bounded AuditTrail")
                .isEqualTo(auditBefore);
        assertThat(guard.liveAttemptThreads())
                .as("the released slot is freed while the detached thread is still alive").isZero();
        assertThat(attemptThread.get()).isNotNull();
        assertThat(attemptThread.get().isAlive())
                .as("the physical thread is un-reclaimable; only its slot was released").isTrue();

        // the same (now stale) token is refused, and so is a second detach
        mockMvc.perform(post(DETACH_PATH).contentType(MediaType.APPLICATION_JSON)
                        .content(detachBody(token, "replayed token")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("PASS_RESET_CONFLICT"))
                .andExpect(jsonPath("$.details.reason").value("NO_ABANDONED_ATTEMPT"));
        assertThat(row(guard, PASS)).isEqualTo(detached);
        assertThat(guard.auditSize()).isEqualTo(auditBefore);
    }

    @Test
    @DisplayName("a fresh body is admitted while the detached thread lives and its late exit drifts nothing")
    void shouldAdmitFreshAttemptWhileDetachedBodyStillLives() throws Exception {
        int baseline = guard.liveAttemptThreads();

        CountDownLatch oldLatch = latch();
        AtomicReference<Thread> oldThread = new AtomicReference<>();
        String oldToken = abandon(oldLatch, oldThread).abandonedAttemptId();
        guard.detachAbandoned(PASS, oldToken, "detach the first wedged attempt");
        assertThat(guard.liveAttemptThreads()).isEqualTo(baseline);

        AtomicInteger freshCalls = new AtomicInteger();
        guard.run(PASS, freshCalls::incrementAndGet);
        assertThat(freshCalls.get()).as("a fresh body runs for the same pass").isOne();
        MaintenancePassGuard.PassSnapshot afterFresh = row(guard, PASS);
        assertThat(afterFresh.succeeded()).isEqualTo(1L);
        assertThat(afterFresh.overrunning()).isFalse();
        assertThat(afterFresh.detaches()).isEqualTo(1L);
        assertThat(oldThread.get().isAlive())
                .as("the proof matters only while the detached body is still blocked").isTrue();

        // a third tick wedges as well: it becomes the pass's new abandoned attempt
        CountDownLatch newLatch = latch();
        AtomicReference<Thread> newThread = new AtomicReference<>();
        MaintenancePassGuard.PassSnapshot reAbandoned = abandon(newLatch, newThread);
        String newToken = reAbandoned.abandonedAttemptId();
        assertThat(newToken)
                .as("every attempt carries its own token").isNotEqualTo(oldToken);
        assertThat(guard.liveAttemptThreads()).isEqualTo(baseline + 1);

        // the detached thread exits: exactly one slot was released, the new attempt is untouched
        oldLatch.countDown();
        awaitTrue(() -> !oldThread.get().isAlive(),
                "the detached attempt thread exited");
        awaitTrue(() -> guard.liveAttemptThreads() == baseline + 1,
                "the detached thread's exit did not decrement a second slot");
        MaintenancePassGuard.PassSnapshot afterOldExit = row(guard, PASS);
        assertThat(afterOldExit.abandonedAttemptId())
                .as("the late exit does not clear the newer abandoned flag").isEqualTo(newToken);
        assertThat(afterOldExit.overrunning()).isTrue();
        assertThat(afterOldExit).isEqualTo(reAbandoned);

        // a reset is still refused while the new attempt lives, then the new detach frees it
        assertThatThrownBy(() -> guard.reset(PASS, CircuitState.CLOSED, 1))
                .isInstanceOf(PassResetConflictException.class)
                .extracting(thrown -> ((PassResetConflictException) thrown).reason())
                .isEqualTo(PassResetConflictException.Reason.ATTEMPT_ALIVE);
        assertThat(row(guard, PASS)).isEqualTo(afterOldExit);
        guard.detachAbandoned(PASS, newToken, "detach the second wedged attempt");
        assertThat(row(guard, PASS).detaches()).isEqualTo(2L);
        assertThat(guard.liveAttemptThreads()).isEqualTo(baseline);

        newLatch.countDown();
        awaitTrue(() -> !newThread.get().isAlive(), "the second attempt thread exited");
        awaitTrue(() -> guard.liveAttemptThreads() == baseline,
                "no slot was decremented twice and none went negative");
        assertThat(row(guard, PASS).overrunning()).isFalse();
        assertThat(row(guard, PASS).abandonedAttemptId()).isNull();
    }

    @Test
    @DisplayName("every non-matching detach is refused and leaves the row, audit trail and counters identical")
    void shouldRefuseEveryNonMatchingDetachWithoutMutatingState() throws Exception {
        // a pass with no abandoned attempt at all
        MaintenancePassGuard.PassSnapshot clean = row(guard, PASS);
        mockMvc.perform(post(DETACH_PATH).contentType(MediaType.APPLICATION_JSON)
                        .content(detachBody(PASS.name() + "-1", "nothing to detach")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("PASS_RESET_CONFLICT"))
                .andExpect(jsonPath("$.details.reason").value("NO_ABANDONED_ATTEMPT"))
                .andExpect(jsonPath("$.details.pass").value(PASS.name()));
        assertThat(row(guard, PASS)).isEqualTo(clean);
        assertThat(guard.auditSize()).isZero();

        CountDownLatch stuck = latch();
        MaintenancePassGuard.PassSnapshot abandoned = abandon(stuck, new AtomicReference<>());
        String token = abandoned.abandonedAttemptId();
        int auditBefore = guard.auditSize();

        // a stale token, an unknown pass and every malformed body are refused
        mockMvc.perform(post(DETACH_PATH).contentType(MediaType.APPLICATION_JSON)
                        .content(detachBody(PASS.name() + "-9999", "stale token")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("PASS_RESET_CONFLICT"))
                .andExpect(jsonPath("$.details.reason").value("ATTEMPT_ID_MISMATCH"));
        assertThat(row(guard, PASS)).isEqualTo(abandoned);

        mockMvc.perform(post("/api/v1/utils/maintenance/passes/NOT_A_PASS/detach")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(detachBody(token, "unknown pass")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"));

        for (String malformed : List.of(
                "{\"reason\":\"missing token\"}",
                "{\"expectedAttemptId\":\"\",\"reason\":\"blank token\"}",
                "{\"expectedAttemptId\":\"   \",\"reason\":\"blank token\"}",
                "{\"expectedAttemptId\":\"" + "x".repeat(65) + "\",\"reason\":\"oversized token\"}",
                "{\"expectedAttemptId\":\"" + token + "\",\"reason\":\"\"}",
                "{\"expectedAttemptId\":\"" + token + "\",\"reason\":\"" + "y".repeat(201) + "\"}",
                "{not json")) {
            mockMvc.perform(post(DETACH_PATH).contentType(MediaType.APPLICATION_JSON)
                            .content(malformed))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.success").value(false));
        }

        // the guard defends the same contract for direct callers, without mutating anything
        for (String rejected : new String[] {null, "", "   ", "x".repeat(65)}) {
            assertThatThrownBy(() -> guard.detachAbandoned(PASS, rejected, "direct caller"))
                    .isInstanceOf(PassResetConflictException.class)
                    .extracting(thrown -> ((PassResetConflictException) thrown).reason())
                    .isEqualTo(PassResetConflictException.Reason.ATTEMPT_ID_MISMATCH);
            // IllegalArgumentException is a subclass-free sibling: assert the token guard only
        }
        assertThat(row(guard, PASS)).isEqualTo(abandoned);
        assertThat(guard.auditSize()).isEqualTo(auditBefore);

        // the bounded 409 message never carries the caller's token or reason text
        assertThatThrownBy(() -> guard.detachAbandoned(PASS, "secret-token-text", "secret-reason-text"))
                .isInstanceOf(PassResetConflictException.class)
                .hasMessageNotContaining("secret-token-text")
                .hasMessageNotContaining("secret-reason-text")
                .satisfies(thrown -> assertThat(((PassResetConflictException) thrown).getMessage().length())
                        .isLessThanOrEqualTo(PassResetConflictException.MAX_MESSAGE_LENGTH));
        assertThat(row(guard, PASS)).isEqualTo(abandoned);
    }

    @Test
    @DisplayName("GET /maintenance/passes stays read-only and a detach appends no audit row")
    void shouldKeepGetPassesReadOnlyAndStayOffTheGuardAuditTrail() throws Exception {
        MaintenancePass second = MaintenancePass.values()[1];
        CountDownLatch stuck = latch();
        abandon(stuck, new AtomicReference<>());

        CountDownLatch secondLatch = latch();
        AtomicInteger secondCalls = new AtomicInteger();
        AtomicReference<Thread> secondThread = new AtomicReference<>();
        assertThatThrownBy(() -> guard.run(second, stubbornBody(secondCalls, secondThread, secondLatch)))
                .isInstanceOf(PassTimeoutException.class);
        String secondToken = row(guard, second).abandonedAttemptId();
        assertThat(secondToken).isNotNull();
        MaintenancePassGuard.PassSnapshot secondAbandoned = row(guard, second);
        int auditBefore = guard.auditSize();

        guard.detachAbandoned(second, secondToken, "detach so one pass is detached and one is not");
        assertThat(guard.auditSize()).isEqualTo(auditBefore);
        MaintenancePassGuard.PassSnapshot secondDetached = row(guard, second);
        assertThat(secondDetached.failed()).isEqualTo(secondAbandoned.failed());
        assertThat(secondDetached.timeouts()).isEqualTo(secondAbandoned.timeouts());
        assertThat(secondDetached.state()).isEqualTo(secondAbandoned.state());
        assertThat(row(guard, PASS).overrunning())
                .as("the other pass keeps its abandoned attempt").isTrue();

        // three reads: identical data projections, no counter and no audit drift
        String first = mockMvc.perform(get("/api/v1/utils/maintenance/passes"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.passes[" + PASS.ordinal() + "].abandonedAttemptId")
                        .isNotEmpty())
                .andExpect(jsonPath("$.data.passes[" + second.ordinal() + "].abandonedAttemptId")
                        .value(nullValue()))
                .andExpect(jsonPath("$.data.passes[" + second.ordinal() + "].detaches").value(1))
                .andExpect(jsonPath("$.data.passes[" + second.ordinal() + "].lastDetachAt")
                        .value(START.toString()))
                .andReturn().getResponse().getContentAsString();
        List<MaintenancePassGuard.PassSnapshot> before = guard.snapshot();
        ObjectMapper projectionReader = JsonMapper.builder().addModule(new JavaTimeModule()).build();
        String firstData = projectionReader.readTree(first).get("data").toString();
        for (int read = 0; read < 2; read++) {
            String repeated = mockMvc.perform(get("/api/v1/utils/maintenance/passes"))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString();
            assertThat(projectionReader.readTree(repeated).get("data").toString())
                    .as("a read is a pure projection: no detach, no reset, no cooldown, no counter")
                    .isEqualTo(firstData);
        }
        assertThat(guard.snapshot()).isEqualTo(before);
        assertThat(guard.auditSize()).isEqualTo(auditBefore);
        assertThat(row(guard, PASS).detaches()).isZero();
        assertThat(row(guard, PASS).lastDetachAt()).isNull();
        assertThat(row(guard, PASS).overrunning()).isTrue();
        assertThat(guard.liveAttemptThreads()).isEqualTo(1);
    }

    /** Runs one stubborn tick for {@link #PASS} and returns the abandoned pass row. */
    private MaintenancePassGuard.PassSnapshot abandon(CountDownLatch stuck,
            AtomicReference<Thread> attemptThread) {
        assertThatThrownBy(() -> guard.run(PASS, stubbornBody(new AtomicInteger(), attemptThread, stuck)))
                .isInstanceOf(PassTimeoutException.class);
        MaintenancePassGuard.PassSnapshot row = row(guard, PASS);
        assertThat(row.overrunning()).isTrue();
        return row;
    }

    private CountDownLatch latch() {
        CountDownLatch latch = new CountDownLatch(1);
        latches.add(latch);
        return latch;
    }

    /** A body that records its thread and then ignores interruption until {@code release}. */
    private static Runnable stubbornBody(AtomicInteger calls, AtomicReference<Thread> attemptThread,
            CountDownLatch release) {
        return () -> {
            calls.incrementAndGet();
            attemptThread.set(Thread.currentThread());
            while (true) {
                try {
                    release.await();
                    return;
                } catch (InterruptedException ignored) {
                    // deliberately stubborn: this is the "wedged body" under test
                }
            }
        };
    }

    private static String detachBody(String expectedAttemptId, String reason) {
        return "{\"expectedAttemptId\":\"" + expectedAttemptId + "\",\"reason\":\"" + reason + "\"}";
    }

    private static MaintenancePassGuard.PassSnapshot row(MaintenancePassGuard target,
            MaintenancePass pass) {
        return target.snapshot().stream()
                .filter(snapshot -> snapshot.pass() == pass)
                .findFirst()
                .orElseThrow();
    }

    private static void awaitTrue(BooleanSupplier condition, String description)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(20L);
        }
        throw new AssertionError("timed out waiting until " + description);
    }

    private MockMvc buildMockMvc(SchedulerStatusController controller) {
        ObjectMapper mapper = JsonMapper.builder()
                .addModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                .build();
        return MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper))
                .build();
    }

    /** Deterministic clock shared with the guard under test. */
    private static final class MutableClock extends Clock {

        private final Instant now;

        private MutableClock(Instant start) {
            this.now = start;
        }

        @Override
        public Instant instant() {
            return now;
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
