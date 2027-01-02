package com.example.utiltools.contact;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;

import java.lang.annotation.Annotation;
import java.lang.reflect.Constructor;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Configuration contract of the per-client delivery quarantine
 * ({@code utiltools.contact.delivery-quarantine-threshold} /
 * {@code -cooldown-ms} / {@code -max-tracked-clients}) — REQ-01 / DOD-01.
 *
 * <p>The documented defaults must bind through the {@code @Value} wiring, {@code threshold 0} must
 * disable the feature completely (nothing tracked, nothing refused), the closed bounds
 * ({@code 1}/{@code 100}, {@code 0}/{@code 3600000}, {@code 1}/{@code 100000}) must be accepted and
 * every out-of-range value must fail startup naming the exact offending property.</p>
 */
class ContactDeliveryQuarantineConfigTest {

    private static final String THRESHOLD_KEY =
            "utiltools.contact.delivery-quarantine-threshold";
    private static final String COOLDOWN_KEY =
            "utiltools.contact.delivery-quarantine-cooldown-ms";
    private static final String MAX_TRACKED_KEY =
            "utiltools.contact.delivery-quarantine-max-tracked-clients";

    private final MutableClock clock = new MutableClock();
    private final List<ContactSubmissionService> services = new ArrayList<>();

    @AfterEach
    void tearDown() {
        for (ContactSubmissionService started : services) {
            started.shutdown();
        }
        services.clear();
    }

    // ── DOD-01: documented defaults bind ────────────────────────────────────────

    @Test
    @DisplayName("DOD-01: the documented defaults bind through @Value and report threshold 0")
    void documentedDefaultsBind() {
        assertThat(ContactSubmissionService.DEFAULT_DELIVERY_QUARANTINE_THRESHOLD).isZero();
        assertThat(ContactSubmissionService.DEFAULT_DELIVERY_QUARANTINE_COOLDOWN_MS)
                .isEqualTo(30_000L);
        assertThat(ContactSubmissionService.DEFAULT_DELIVERY_QUARANTINE_MAX_TRACKED_CLIENTS)
                .isEqualTo(1024);

        // The production constructor is the one Spring wires: its @Value defaults are the
        // documented defaults, so an unconfigured deployment binds them verbatim.
        List<String> expressions = productionValueExpressions();
        assertThat(expressions).contains(
                "${" + THRESHOLD_KEY + ":0}",
                "${" + COOLDOWN_KEY + ":30000}",
                "${" + MAX_TRACKED_KEY + ":1024}");

        ContactSubmissionService service = start(ContactSubmissionService
                .DEFAULT_DELIVERY_QUARANTINE_THRESHOLD,
                ContactSubmissionService.DEFAULT_DELIVERY_QUARANTINE_COOLDOWN_MS,
                ContactSubmissionService.DEFAULT_DELIVERY_QUARANTINE_MAX_TRACKED_CLIENTS);
        ContactDeliveryQuarantineStatusResponse status = service.deliveryQuarantineStatus();
        assertThat(status.threshold()).isZero();
        assertThat(status.cooldownMs()).isEqualTo(30_000L);
        assertThat(status.maxTrackedClients()).isEqualTo(1024);
        assertThat(status.trackedCount()).isZero();
        assertThat(status.entries()).isEmpty();
    }

    // ── DOD-01: threshold 0 disables the feature ───────────────────────────────

    @Test
    @DisplayName("DOD-01: threshold 0 disables the feature — nothing tracked, nothing refused")
    void thresholdZeroDisablesTheFeature() {
        ContactSubmissionService service = start(0, 30_000L, 1024);

        for (int i = 0; i < 3; i++) {
            String id = service.submit(request("dq-off-" + i, "disabled feature"), "client-a").id();
            awaitTerminal(service, id);
            assertThat(service.get(id).status()).isEqualTo(ContactStatus.DEAD_LETTERED);
        }

        ContactDeliveryQuarantineStatusResponse status = service.deliveryQuarantineStatus();
        assertThat(status.threshold()).isZero();
        assertThat(status.trackedCount()).isZero();
        assertThat(status.openCount()).isZero();
        assertThat(status.halfOpenCount()).isZero();
        assertThat(status.probeInFlightCount()).isZero();
        assertThat(status.capacityRefusalCount()).isZero();
        assertThat(status.entries()).isEmpty();

        // No refusal: the client's next admission is admitted exactly as before the feature.
        ContactSubmissionResponse admitted =
                service.submit(request("dq-off-next", "still admitted"), "client-a");
        assertThat(admitted.status()).isEqualTo(ContactStatus.DISPATCHING);

        // No id can name a quarantine while nothing is tracked.
        assertThatThrownBy(() -> service.resetDeliveryQuarantine("any-id", "operator reset"))
                .isInstanceOf(ContactDeliveryQuarantineNotFoundException.class);
        assertThat(service.deliveryQuarantineStatus().entries()).isEmpty();
    }

    // ── DOD-01: boundary values are accepted ───────────────────────────────────

    @Test
    @DisplayName("DOD-01: the boundary values 1/100, 0/3600000 and 1/100000 are accepted")
    void boundaryValuesAreAccepted() {
        // Lower bounds: one failure already opens the quarantine, an explicit cooldown of 0 is
        // legal and the registry is bounded at exactly one tracked delivery identity.
        ContactSubmissionService lower = start(1, 0L, 1);
        ContactDeliveryQuarantineStatusResponse lowerStatus = lower.deliveryQuarantineStatus();
        assertThat(lowerStatus.threshold()).isEqualTo(1);
        assertThat(lowerStatus.cooldownMs()).isZero();
        assertThat(lowerStatus.maxTrackedClients()).isEqualTo(1);

        String opened = lower.submit(request("dq-low-1", "opens at one"), "client-a").id();
        awaitTerminal(lower, opened);
        ContactDeliveryQuarantineStatusResponse afterOne = lower.deliveryQuarantineStatus();
        assertThat(afterOne.openCount()).isEqualTo(1);
        assertThat(afterOne.entries()).hasSize(1);
        assertThat(afterOne.entries().get(0).state()).isEqualTo("OPEN");
        // cooldown 0: the first admission after opening is immediately probe-eligible, so the
        // refusal is bounded by the one-probe invariant rather than an unbounded lockout.
        assertThat(afterOne.entries().get(0).nextProbeAt())
                .isEqualTo(afterOne.entries().get(0).openedAt());

        // Upper bounds: 100 failures are needed to open, a one-hour cooldown and 100000 tracked
        // identities are accepted verbatim.
        ContactSubmissionService upper = start(100, 3_600_000L, 100_000);
        ContactDeliveryQuarantineStatusResponse upperStatus = upper.deliveryQuarantineStatus();
        assertThat(upperStatus.threshold()).isEqualTo(100);
        assertThat(upperStatus.cooldownMs()).isEqualTo(3_600_000L);
        assertThat(upperStatus.maxTrackedClients()).isEqualTo(100_000);

        String first = upper.submit(request("dq-up-1", "one of a hundred"), "client-b").id();
        awaitTerminal(upper, first);
        ContactDeliveryQuarantineStatusResponse afterSingle =
                upper.deliveryQuarantineStatus();
        assertThat(afterSingle.openCount()).isZero();
        assertThat(afterSingle.trackedCount()).isEqualTo(1);
        assertThat(afterSingle.entries()).hasSize(1);
        assertThat(afterSingle.entries().get(0).state()).isEqualTo("CLOSED");
        assertThat(afterSingle.entries().get(0).consecutiveFailures()).isEqualTo(1);
    }

    // ── DOD-01: out-of-range values fail startup ───────────────────────────────

    @Test
    @DisplayName("DOD-01: out-of-range values fail startup naming the exact offending property")
    void outOfRangeValuesFailStartupNamingTheProperty() {
        assertInvalid(-1, 30_000L, 1024, THRESHOLD_KEY);
        assertInvalid(101, 30_000L, 1024, THRESHOLD_KEY);
        assertInvalid(1, -1L, 1024, COOLDOWN_KEY);
        assertInvalid(1, 3_600_001L, 1024, COOLDOWN_KEY);
        assertInvalid(1, 30_000L, 0, MAX_TRACKED_KEY);
        assertInvalid(1, 30_000L, 100_001, MAX_TRACKED_KEY);
    }

    // ── Helpers ────────────────────────────────────────────────────────────────

    private void assertInvalid(int threshold, long cooldownMs, int maxTracked, String expectedKey) {
        assertThatThrownBy(() -> start(threshold, cooldownMs, maxTracked))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("invalid contact delivery quarantine configuration")
                .hasMessageContaining(expectedKey)
                .hasMessageContaining(expectedKey + "=");
        assertThat(services).isEmpty();
    }

    /**
     * A service whose dispatcher always fails, so a submission reaches its terminal failure
     * without a park or a release: {@code maxAttempts == 1} makes it DEAD_LETTERED at once.
     */
    private ContactSubmissionService start(int threshold, long cooldownMs, int maxTracked) {
        ContactSubmissionService started = new ContactSubmissionService(
                (submissionId, generation) -> {
                    throw new IllegalStateException("dispatcher failure for " + submissionId);
                },
                1, 8, 3600L, 1, 30L, 200, 0, clock, 1000, 60_000, 1000, 3, 20, 100, 0, 20, 0, 5, 0,
                threshold, cooldownMs, maxTracked);
        services.add(started);
        return started;
    }

    private static ContactSubmissionRequest request(String key, String message) {
        return new ContactSubmissionRequest("Ada", "ada@example.com", message, key);
    }

    private static void awaitTerminal(ContactSubmissionService service, String id) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            ContactStatus status = service.get(id).status();
            if (status == ContactStatus.DELIVERED || status == ContactStatus.DEAD_LETTERED) {
                return;
            }
            try {
                Thread.sleep(5);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
        throw new AssertionError("submission " + id + " never reached a terminal state");
    }

    private static List<String> productionValueExpressions() {
        for (Constructor<?> constructor : ContactSubmissionService.class.getDeclaredConstructors()) {
            if (!constructor.isAnnotationPresent(Autowired.class)) {
                continue;
            }
            List<String> expressions = new ArrayList<>();
            for (Annotation[] parameterAnnotations : constructor.getParameterAnnotations()) {
                for (Annotation annotation : parameterAnnotations) {
                    if (annotation instanceof Value value) {
                        expressions.add(value.value());
                    }
                }
            }
            return expressions;
        }
        throw new AssertionError("no @Autowired constructor on ContactSubmissionService");
    }

    /** Mutable clock: the service stamps every lease, deadline and quarantine instant from it. */
    private static final class MutableClock extends Clock {

        private final AtomicLong epochNanos = new AtomicLong(
                Instant.parse("2026-01-01T00:00:00Z").toEpochMilli() * 1_000_000L);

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
