package com.example.utiltools.contact;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.utiltools.audit.service.AuditJournalService;
import com.example.utiltools.common.GlobalExceptionHandler;
import com.example.utiltools.ratelimit.RateLimitProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/**
 * MockMvc surface for the per-client delivery quarantine routes (REQ-06 / DOD-05):
 * {@code GET /api/v1/utils/contact/submissions/delivery-quarantine} and
 * {@code POST /api/v1/utils/contact/submissions/delivery-quarantine/reset}, plus the
 * {@code 429 CONTACT_DELIVERY_QUARANTINED} envelope on the gated admission paths.
 *
 * <p>The real {@link ContactSubmissionService} sits behind a standalone MockMvc with the real
 * {@link ContactController} and {@link GlobalExceptionHandler}, so every assertion is proven on
 * live state: the literal route resolves ahead of {@code GET /{id}}, a malformed reset body is
 * {@code 400 VALIDATION_ERROR} before any lookup, the two conflict kinds are distinguishable only
 * by {@code details.kind}, the refusal never mutates the row or the journal, and neither the status
 * projection nor the reset answer nor a refusal ever carries the raw client key or a submission
 * payload.</p>
 */
class ContactDeliveryQuarantineControllerTest {

    private static final String SUBMISSIONS = "/api/v1/utils/contact/submissions";
    private static final String QUARANTINE = SUBMISSIONS + "/delivery-quarantine";
    private static final String RESET = QUARANTINE + "/reset";

    /** The resolved client key for these MockMvc requests is the remote address. */
    private static final String CLIENT_A = "203.0.113.7";
    private static final String CLIENT_B = "198.51.100.9";

    private static final int THRESHOLD = 2;
    private static final long COOLDOWN_MS = 5_000L;

    private final MutableClock clock = new MutableClock(Instant.parse("2027-01-02T00:00:00Z"));
    private final ObjectMapper objectMapper = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    private HoldingDispatcher dispatcher;
    private AuditJournalService journal;
    private ContactSubmissionService service;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        dispatcher = new HoldingDispatcher();
        journal = new AuditJournalService(objectMapper, 5_000, 10_000_000, 60L);
        service = new ContactSubmissionService(dispatcher, 1, 16, 0L, 3, 30, 1000, 0, clock,
                1000, 60_000, 1000, 3, 10,
                ContactSubmissionService.DEFAULT_PURGE_TOMBSTONE_CAPACITY, 0,
                ContactSubmissionService.DEFAULT_MAX_CLIENT_DISPATCH_GATES,
                ContactSubmissionService.DEFAULT_MAX_DISPATCHING_PER_CLIENT, 1, 0,
                THRESHOLD, COOLDOWN_MS, 8);
        service.setAuditJournal(journal);
        mockMvc = MockMvcBuilders.standaloneSetup(new ContactController(service,
                        new RateLimitProperties(true, 1000, 60_000L, 30_000L, 1000, false)))
                .setControllerAdvice(new GlobalExceptionHandler())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(objectMapper))
                .build();
    }

    @AfterEach
    void tearDown() {
        dispatcher.releaseAll();
        service.shutdown();
    }

    @Test
    @DisplayName("REQ-06/DOD-05: the status route reports the effective config, is a pure read and is payload-free")
    void statusRouteReportsEffectiveConfigAndIsPayloadFree() throws Exception {
        // -- An empty registry answers 200 with zero counts (never 404) and no journal entry.
        mockMvc.perform(get(QUARANTINE))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.threshold").value(THRESHOLD))
                .andExpect(jsonPath("$.data.cooldownMs").value(COOLDOWN_MS))
                .andExpect(jsonPath("$.data.maxTrackedClients").value(8))
                .andExpect(jsonPath("$.data.trackedCount").value(0))
                .andExpect(jsonPath("$.data.openCount").value(0))
                .andExpect(jsonPath("$.data.halfOpenCount").value(0))
                .andExpect(jsonPath("$.data.probeInFlightCount").value(0))
                .andExpect(jsonPath("$.data.capacityRefusalCount").value(0))
                .andExpect(jsonPath("$.data.entries").isArray())
                .andExpect(jsonPath("$.data.entries").isEmpty());
        assertThat(journal.size()).isZero();

        // -- Two consecutive failures open client A's quarantine.
        assertThat(failOnce(CLIENT_A, "a-1", "first failure").status())
                .isEqualTo(ContactStatus.FAILED);
        assertThat(failOnce(CLIENT_A, "a-2", "second failure").status())
                .isEqualTo(ContactStatus.FAILED);

        int journalBefore = journal.size();
        MvcResult status = mockMvc.perform(get(QUARANTINE))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.trackedCount").value(1))
                .andExpect(jsonPath("$.data.openCount").value(1))
                .andExpect(jsonPath("$.data.halfOpenCount").value(0))
                .andExpect(jsonPath("$.data.probeInFlightCount").value(0))
                .andExpect(jsonPath("$.data.entries[0].state").value("OPEN"))
                .andExpect(jsonPath("$.data.entries[0].consecutiveFailures").value(THRESHOLD))
                .andExpect(jsonPath("$.data.entries[0].halfOpen").value(false))
                .andExpect(jsonPath("$.data.entries[0].probeInFlight").value(false))
                .andExpect(jsonPath("$.data.entries[0].operatorResetCount").value(0))
                .andExpect(jsonPath("$.data.entries[0].openedAt").exists())
                .andExpect(jsonPath("$.data.entries[0].nextProbeAt").exists())
                .andExpect(jsonPath("$.data.entries[0].quarantineId").isNotEmpty())
                .andReturn();

        // The projection is a pure read: no new journal entry, no counter moved.
        assertThat(journal.size()).isEqualTo(journalBefore);

        // ... and it is payload-free: no client key, name, email or message anywhere in the body.
        String body = status.getResponse().getContentAsString();
        assertThat(body).doesNotContain(CLIENT_A);
        assertThat(body).doesNotContain("Ada Lovelace");
        assertThat(body).doesNotContain("ada@example.com");
        assertThat(body).doesNotContain("first failure");
        assertThat(body).doesNotContain("second failure");
        assertThat(entryOf(0, status).path("quarantineId").asText())
                .isNotEqualTo(CLIENT_A)
                .isNotBlank();
        assertThat(status.getResponse().getContentAsString()).contains("\"quarantineId\"");
    }

    @Test
    @DisplayName("REQ-06/DOD-05: the literal delivery-quarantine route resolves ahead of GET /{id}")
    void literalRouteResolvesAheadOfIdRoute() throws Exception {
        // The literal segment wins over the {id} template: a status projection, not a submission.
        MvcResult status = mockMvc.perform(get(QUARANTINE))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.threshold").value(THRESHOLD))
                .andExpect(jsonPath("$.data.entries").isArray())
                .andReturn();
        JsonNode data = objectMapper.readTree(status.getResponse().getContentAsString())
                .path("data");
        assertThat(data.has("threshold")).isTrue();
        assertThat(data.has("id")).isFalse();
        assertThat(data.has("status")).isFalse();

        // The {id} route still serves real ids and still 404s unknown ones.
        String id = submit(CLIENT_B, "b-1", "healthy submission");
        awaitTerminal(id);
        mockMvc.perform(get(SUBMISSIONS + "/" + id))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(id));

        mockMvc.perform(get(SUBMISSIONS + "/no-such-submission"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("CONTACT_SUBMISSION_NOT_FOUND"));
    }

    @Test
    @DisplayName("REQ-06/DOD-05: the reset route validates the body before any lookup")
    void resetRouteValidatesBodyBeforeAnyLookup() throws Exception {
        openQuarantine(CLIENT_A);
        String quarantineId = statusEntry(0).path("quarantineId").asText();

        // Malformed bodies are 400 VALIDATION_ERROR whether or not the id exists.
        for (String body : List.of(
                "{}",
                "{\"reason\":\"venue re-opened\"}",
                "{\"quarantineId\":\"   \",\"reason\":\"venue re-opened\"}",
                "{\"quarantineId\":\"" + quarantineId + "\",\"reason\":\"   \"}",
                "{\"quarantineId\":\"" + quarantineId + "\"}",
                "{\"quarantineId\":\"line\\nbreak\",\"reason\":\"venue re-opened\"}",
                "{\"quarantineId\":\"" + "q".repeat(65) + "\",\"reason\":\"venue re-opened\"}",
                "{\"quarantineId\":\"" + quarantineId + "\",\"reason\":\"tab\\there\"}",
                "{\"quarantineId\":\"" + quarantineId + "\",\"reason\":\"" + "r".repeat(201)
                        + "\"}")) {
            mockMvc.perform(post(RESET).contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.success").value(false))
                    .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                    .andExpect(jsonPath("$.details").isArray());
        }

        // None of those malformed bodies reached the lookup: the live entry is untouched.
        String entriesAfterMalformed = entriesJson();
        assertThat(entriesAfterMalformed).contains(quarantineId);
        assertThat(statusEntry(0).path("operatorResetCount").asInt()).isZero();
        assertThat(statusEntry(0).path("state").asText()).isEqualTo("OPEN");

        // A well-formed body naming an id that is not tracked is the single 404 shape.
        MvcResult notFound = mockMvc.perform(post(RESET)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"quarantineId\":\"not-a-tracked-id\",\"reason\":\"cleanup\"}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("CONTACT_DELIVERY_QUARANTINE_NOT_FOUND"))
                .andExpect(jsonPath("$.details").doesNotExist())
                .andReturn();
        assertThat(notFound.getResponse().getContentAsString()).doesNotContain(CLIENT_A);

        // The same 404 shape for a valid id that is simply unknown — never an existence oracle.
        mockMvc.perform(post(RESET).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"quarantineId\":\"zzzzzzzz\",\"reason\":\"cleanup\"}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("CONTACT_DELIVERY_QUARANTINE_NOT_FOUND"))
                .andExpect(jsonPath("$.details").doesNotExist());

        assertThat(entriesJson()).isEqualTo(entriesAfterMalformed);
    }

    @Test
    @DisplayName("REQ-06/DOD-05: the reset route maps both conflict kinds, closes an OPEN entry and is payload-free")
    void resetRouteMapsConflictKindsAndClosesOpenEntry() throws Exception {
        // -- Client B carries a streak but is CLOSED: 409 NOT_QUARANTINED, entry byte-identical.
        failOnce(CLIENT_B, "b-1", "one failure");
        String bId = statusEntry(0).path("quarantineId").asText();
        String bBefore = entryJson(bId);

        MvcResult notQuarantined = mockMvc.perform(post(RESET)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(resetBody(bId, "venue re-opened")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("CONTACT_DELIVERY_QUARANTINE_CONFLICT"))
                .andExpect(jsonPath("$.details.kind").value("NOT_QUARANTINED"))
                .andExpect(jsonPath("$.details.quarantineId").value(bId))
                .andReturn();
        assertThat(notQuarantined.getResponse().getContentAsString())
                .doesNotContain(CLIENT_B)
                .doesNotContain("one failure");
        assertThat(entryJson(bId)).isEqualTo(bBefore);

        // -- Client A is OPEN: the reset closes it, zeroes the streak and counts the reset.
        openQuarantine(CLIENT_A);
        String aId = entryIdFor("OPEN");
        MvcResult reset = mockMvc.perform(post(RESET)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(resetBody(aId, "venue re-opened")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.quarantineId").value(aId))
                .andExpect(jsonPath("$.data.state").value("CLOSED"))
                .andExpect(jsonPath("$.data.consecutiveFailures").value(0))
                .andExpect(jsonPath("$.data.halfOpen").value(false))
                .andExpect(jsonPath("$.data.probeInFlight").value(false))
                .andExpect(jsonPath("$.data.operatorResetCount").value(1))
                .andExpect(jsonPath("$.data.openedAt").doesNotExist())
                .andExpect(jsonPath("$.data.nextProbeAt").doesNotExist())
                .andReturn();
        assertThat(reset.getResponse().getContentAsString())
                .doesNotContain(CLIENT_A)
                .doesNotContain("Ada Lovelace")
                .doesNotContain("ada@example.com");

        // -- Re-open client A and admit the single HALF_OPEN probe, which parks in the dispatcher.
        failOnce(CLIENT_A, "a-3", "third failure");
        failOnce(CLIENT_A, "a-4", "fourth failure");
        String reopenedId = entryIdFor("OPEN");
        assertThat(reopenedId).isNotEqualTo(aId);

        clock.advance(COOLDOWN_MS / 1000L);
        dispatcher.hold();
        String probeId = submit(CLIENT_A, "a-probe", "the single probe");
        awaitParked(1);

        JsonNode inFlight = statusEntryByQuarantineId(reopenedId);
        assertThat(inFlight.path("state").asText()).isEqualTo("HALF_OPEN");
        assertThat(inFlight.path("halfOpen").asBoolean()).isTrue();
        assertThat(inFlight.path("probeInFlight").asBoolean()).isTrue();

        MvcResult probeInFlight = mockMvc.perform(post(RESET)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(resetBody(reopenedId, "venue re-opened")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("CONTACT_DELIVERY_QUARANTINE_CONFLICT"))
                .andExpect(jsonPath("$.details.kind").value("PROBE_IN_FLIGHT"))
                .andExpect(jsonPath("$.details.quarantineId").value(reopenedId))
                .andReturn();
        assertThat(probeInFlight.getResponse().getContentAsString()).doesNotContain(CLIENT_A);
        // The refused reset left the in-flight probe owning the entry, untouched.
        assertThat(statusEntryByQuarantineId(reopenedId)).isEqualTo(inFlight);

        // The probe succeeds: the entry closes and the reset count survives, never cleared by it.
        dispatcher.releaseAll();
        assertThat(awaitTerminal(probeId).status()).isEqualTo(ContactStatus.DELIVERED);
        JsonNode closed = statusEntryByQuarantineId(reopenedId);
        assertThat(closed.path("state").asText()).isEqualTo("CLOSED");
        assertThat(closed.path("consecutiveFailures").asInt()).isZero();
        assertThat(closed.path("probeInFlight").asBoolean()).isFalse();
        assertThat(closed.path("operatorResetCount").asInt()).isEqualTo(1);
    }

    @Test
    @DisplayName("REQ-03/DOD-05: a quarantined admission is 429 CONTACT_DELIVERY_QUARANTINED with Retry-After and bounded details")
    void quarantinedAdmissionsAnswer429WithRetryAfterEnvelope() throws Exception {
        String retryId = openQuarantine(CLIENT_A);
        JsonNode entry = statusEntryByQuarantineId(entryIdFor("OPEN"));
        String quarantineId = entry.path("quarantineId").asText();
        int journalAfterOpen = journal.size();

        // -- Path 1: a new submission from the quarantined client.
        String submitBody = objectMapper.writeValueAsString(new ContactSubmissionRequest(
                "Ada Lovelace", "ada@example.com", "refused payload", "a-refused", null));
        MvcResult refusedSubmit = mockMvc.perform(post(SUBMISSIONS).with(as(CLIENT_A))
                        .contentType(MediaType.APPLICATION_JSON).content(submitBody))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string("Retry-After", "5"))
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("CONTACT_DELIVERY_QUARANTINED"))
                .andExpect(jsonPath("$.details.quarantineId").value(quarantineId))
                .andExpect(jsonPath("$.details.retryAfterSeconds").value(5))
                .andExpect(jsonPath("$.details.threshold").value(THRESHOLD))
                .andReturn();
        String refusedBody = refusedSubmit.getResponse().getContentAsString();
        assertThat(refusedBody)
                .doesNotContain(CLIENT_A)
                .doesNotContain("Ada Lovelace")
                .doesNotContain("ada@example.com")
                .doesNotContain("refused payload")
                .doesNotContain("a-refused");

        // The refusal was side-effect free: no row, no journal entry, no counter moved.
        assertThat(journal.size()).isEqualTo(journalAfterOpen);
        assertThat(service.deliveryQuarantineStatus().entries()).hasSize(1);
        assertThat(statusEntryByQuarantineId(quarantineId)).isEqualTo(entry);
        assertThat(service.list(null)).hasSize(2);

        // -- Path 2: a manual retry of the quarantined client's own FAILED row.
        ContactSubmissionResponse beforeRetry = service.get(retryId);
        int journalBeforeRetry = journal.size();
        MvcResult refusedRetry = mockMvc.perform(
                        post(SUBMISSIONS + "/" + retryId + "/retry").with(as(CLIENT_A)))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string("Retry-After", "5"))
                .andExpect(jsonPath("$.error").value("CONTACT_DELIVERY_QUARANTINED"))
                .andExpect(jsonPath("$.details.quarantineId").value(quarantineId))
                .andExpect(jsonPath("$.details.retryAfterSeconds").value(5))
                .andExpect(jsonPath("$.details.threshold").value(THRESHOLD))
                .andReturn();
        assertThat(refusedRetry.getResponse().getContentAsString()).doesNotContain(CLIENT_A);

        // Row, journal and quarantine entry are byte-identical after the refused retry.
        assertThat(service.get(retryId)).isEqualTo(beforeRetry);
        assertThat(service.get(retryId).status()).isEqualTo(ContactStatus.FAILED);
        assertThat(journal.size()).isEqualTo(journalBeforeRetry);
        assertThat(statusEntryByQuarantineId(quarantineId)).isEqualTo(entry);

        // -- The other client is untouched: it still delivers and its retry is admitted.
        String bId = failOnce(CLIENT_B, "b-1", "healthy client").id();
        assertThat(bId).isNotBlank();
        mockMvc.perform(post(SUBMISSIONS + "/" + bId + "/retry").with(as(CLIENT_B)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("DISPATCHING"));
        assertThat(awaitTerminal(bId).status()).isEqualTo(ContactStatus.DELIVERED);
    }

    // ── helpers ─────────────────────────────────────────────────────────────────

    /** Opens {@code client}'s quarantine and returns the id of its last (FAILED) submission. */
    private String openQuarantine(String client) throws Exception {
        failOnce(client, "open-1", "first failure");
        return failOnce(client, "open-2", "second failure").id();
    }

    private ContactSubmissionResponse failOnce(String client, String idempotencyKey, String message)
            throws Exception {
        dispatcher.failNext();
        String id = submit(client, idempotencyKey, message);
        return awaitTerminal(id);
    }

    private String submit(String client, String idempotencyKey, String message)
            throws Exception {
        String body = objectMapper.writeValueAsString(new ContactSubmissionRequest(
                "Ada Lovelace", "ada@example.com", message, idempotencyKey, null));
        MvcResult result = mockMvc.perform(post(SUBMISSIONS).with(as(client))
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isAccepted())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data").path("id").asText();
    }

    private static String resetBody(String quarantineId, String reason) throws Exception {
        return new ObjectMapper().writeValueAsString(
                new ContactDeliveryQuarantineResetRequest(quarantineId, reason));
    }

    private MvcResult statusResult() throws Exception {
        return mockMvc.perform(get(QUARANTINE)).andExpect(status().isOk()).andReturn();
    }

    private JsonNode statusData() throws Exception {
        return objectMapper.readTree(statusResult().getResponse().getContentAsString())
                .path("data");
    }

    private JsonNode statusEntry(int index) throws Exception {
        return statusData().path("entries").get(index);
    }

    private String entriesJson() throws Exception {
        return statusData().path("entries").toString();
    }

    private static JsonNode entryOf(int index, MvcResult result) throws Exception {
        return new ObjectMapper().readTree(result.getResponse().getContentAsString())
                .path("data").path("entries").get(index);
    }

    private JsonNode statusEntryByQuarantineId(String quarantineId) throws Exception {
        for (JsonNode entry : statusData().path("entries")) {
            if (quarantineId.equals(entry.path("quarantineId").asText())) {
                return entry;
            }
        }
        throw new AssertionError("no quarantine entry " + quarantineId);
    }

    private String entryJson(String quarantineId) throws Exception {
        return statusEntryByQuarantineId(quarantineId).toString();
    }

    private String entryIdFor(String state) throws Exception {
        for (JsonNode entry : statusData().path("entries")) {
            if (state.equals(entry.path("state").asText())) {
                return entry.path("quarantineId").asText();
            }
        }
        throw new AssertionError("no " + state + " quarantine entry");
    }

    private static RequestPostProcessor as(String client) {
        return request -> {
            request.setRemoteAddr(client);
            return request;
        };
    }

    private ContactSubmissionResponse awaitTerminal(String id) {
        awaitCondition(() -> {
            ContactStatus status = service.get(id).status();
            return status == ContactStatus.DELIVERED || status == ContactStatus.FAILED
                    || status == ContactStatus.DEAD_LETTERED || status == ContactStatus.CANCELLED;
        });
        return service.get(id);
    }

    private void awaitParked(int expected) {
        awaitCondition(() -> dispatcher.parkedCount() == expected);
    }

    private static void awaitCondition(BooleanSupplier condition) {
        long deadline = System.nanoTime() + 10_000_000_000L;
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(10L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("interrupted while waiting for the contact worker", e);
            }
        }
        throw new AssertionError("condition not reached within 10s");
    }

    private static final class MutableClock extends Clock {

        private final AtomicLong millis;

        MutableClock(Instant start) {
            this.millis = new AtomicLong(start.toEpochMilli());
        }

        void advance(long seconds) {
            millis.addAndGet(seconds * 1000L);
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
            return Instant.ofEpochMilli(millis.get());
        }
    }

    /** Worker double: scripted failures plus a controllable parking lot for in-flight attempts. */
    private static final class HoldingDispatcher implements ContactDispatcher {

        private final Object monitor = new Object();

        private final Queue<Boolean> script = new ConcurrentLinkedQueue<>();

        private final List<String> calls = Collections.synchronizedList(new ArrayList<>());

        private final Set<String> parked = ConcurrentHashMap.newKeySet();

        private volatile boolean holdAll;

        @Override
        public void dispatch(String submissionId, int generation) throws Exception {
            calls.add(submissionId + "@" + generation);
            synchronized (monitor) {
                if (holdAll || parked.contains(submissionId)) {
                    parked.add(submissionId);
                    monitor.notifyAll();
                    while (parked.contains(submissionId)) {
                        monitor.wait(50L);
                    }
                }
            }
            if (Boolean.TRUE.equals(script.poll())) {
                throw new IllegalStateException("scripted dispatch failure for " + submissionId);
            }
        }

        void failNext() {
            script.add(Boolean.TRUE);
        }

        void hold() {
            synchronized (monitor) {
                holdAll = true;
            }
        }

        void releaseAll() {
            synchronized (monitor) {
                holdAll = false;
                parked.clear();
                monitor.notifyAll();
            }
        }

        int parkedCount() {
            synchronized (monitor) {
                return parked.size();
            }
        }
    }
}
