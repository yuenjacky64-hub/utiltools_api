package com.example.utiltools.jobs;

import com.example.utiltools.crypto.dto.HashRequest;
import com.example.utiltools.crypto.dto.HashResponse;
import com.example.utiltools.crypto.service.CryptoService;
import com.example.utiltools.ratelimit.ClientKeyResolver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * UTILTOOLS-244 (REQ-01..REQ-05): idempotency identity in {@link BatchHashJobService} is qualified by
 * the normalized caller identity, so two clients reusing one raw {@code idempotencyKey} can neither
 * replay nor poison each other's namespace, while every same-client behaviour (dedup, conflict,
 * accounting, rollback, eviction) is unchanged.
 *
 * <p>Each test drives the service through its public API only and reads the registries through
 * reflection solely to observe the composite mapping that the change introduces.</p>
 */
class JobIdempotencyClientScopeTest {

    private static final long TIMEOUT_SECONDS = 10;
    private static final Instant START = Instant.parse("2026-01-01T00:00:00Z");
    private static final String UNKNOWN = ClientKeyResolver.UNKNOWN_CLIENT;

    private BatchHashJobService service;
    private MutableClock clock = new MutableClock(START);

    @AfterEach
    void tearDown() {
        if (service != null) {
            service.shutdown();
        }
    }

    /**
     * DOD-01: the same raw key with the same payload from two clients creates two independent jobs,
     * each charged to its own client's quota.
     */
    @Test
    @DisplayName("DOD-01: the same raw key and payload from two clients yields two independent jobs")
    void crossClientSameKeyAndPayloadCreatesDistinctJobs() throws Exception {
        BlockingCryptoService crypto = new BlockingCryptoService();
        service = newService(crypto, 2, 8, 4, 1000);
        BatchHashRequest shared = request("shared-payload", "shared-key");

        BatchHashJobResponse fromA = service.submit(shared, "client-a");
        BatchHashJobResponse fromB = service.submit(shared, "client-b");

        assertThat(fromA.status()).isEqualTo(JobStatus.QUEUED);
        assertThat(fromB.status()).isEqualTo(JobStatus.QUEUED);
        assertThat(fromB.jobId()).isNotEqualTo(fromA.jobId());
        assertThat(fromA.idempotencyKey()).isEqualTo("shared-key");
        assertThat(fromB.idempotencyKey()).isEqualTo("shared-key");

        // Each client holds its own quota unit, so neither submission charged the other client.
        assertThat(service.activeJobsForClient("client-a")).isEqualTo(1);
        assertThat(service.activeJobsForClient("client-b")).isEqualTo(1);
        assertThat(service.reservedCapacityForTests()).isEqualTo(2);
        assertThat(idempotencyIndex()).containsOnlyKeys(
                new BatchHashJobService.ClientScopedKey("client-a", "shared-key"),
                new BatchHashJobService.ClientScopedKey("client-b", "shared-key"));

        crypto.releaseAll();
        awaitStatus(fromA.jobId(), JobStatus.COMPLETED);
        awaitStatus(fromB.jobId(), JobStatus.COMPLETED);

        // Both jobs executed their own hash: one invocation per job for the same payload item.
        assertThat(crypto.count("shared-payload")).isEqualTo(2);
        assertThat(service.getJob(fromA.jobId()).results()).hasSize(1);
        assertThat(service.getJob(fromB.jobId()).results()).hasSize(1);
        awaitQuotaReleased("client-a", "client-b");
        assertThat(service.activeJobsForClient("client-a")).isZero();
        assertThat(service.activeJobsForClient("client-b")).isZero();
    }

    /**
     * DOD-03: a different client reusing a key with a different payload is admitted (no conflict from
     * the other client's row), while a client reusing its own key with a different payload still gets
     * the conflict naming its own job.
     */
    @Test
    @DisplayName("DOD-03: cross-client key reuse with a different payload raises no conflict")
    void crossClientReusedKeyWithDifferentPayloadDoesNotConflict() throws Exception {
        BlockingCryptoService crypto = new BlockingCryptoService();
        crypto.releaseAll(); // this test never needs the workers parked
        service = newService(crypto, 2, 8, 4, 1000);

        BatchHashJobResponse fromA = service.submit(request("payload-a", "reuse-key"), "client-a");

        assertThatThrownBy(() -> service.submit(request("payload-drift", "reuse-key"), "client-a"))
                .isInstanceOf(IdempotencyConflictException.class)
                .satisfies(ex -> assertThat(((IdempotencyConflictException) ex).existingJobId())
                        .isEqualTo(fromA.jobId()));

        // The same raw key from another client carries a different payload and is not a conflict.
        BatchHashJobResponse fromB = service.submit(request("payload-b", "reuse-key"), "client-b");
        assertThat(fromB.jobId()).isNotEqualTo(fromA.jobId());

        awaitStatus(fromA.jobId(), JobStatus.COMPLETED);
        awaitStatus(fromB.jobId(), JobStatus.COMPLETED);
        assertThat(crypto.count("payload-a")).isEqualTo(1);
        assertThat(crypto.count("payload-b")).isEqualTo(1);
        awaitQuotaReleased("client-a", "client-b");
        assertThat(service.activeJobsForClient("client-a")).isZero();
        assertThat(service.activeJobsForClient("client-b")).isZero();
    }

    /**
     * DOD-05: same-client regression — a duplicate submission returns the original job id with no
     * second execution and no extra quota or capacity charge.
     */
    @Test
    @DisplayName("DOD-05: a same-client duplicate returns the original job with no second execution")
    void sameClientDuplicateReturnsOriginalJobWithoutSecondExecutionOrCharge() throws Exception {
        BlockingCryptoService crypto = new BlockingCryptoService();
        service = newService(crypto, 1, 8, 4, 1000);
        BatchHashRequest duplicateRequest = request("dup-item", "dup-key");

        BatchHashJobResponse first = service.submit(duplicateRequest, "client-a");
        assertThat(crypto.awaitEntered()).isTrue(); // the single worker is inside the hash

        BatchHashJobResponse duplicate = service.submit(duplicateRequest, "client-a");
        assertThat(duplicate.jobId()).isEqualTo(first.jobId());
        assertThat(service.activeJobsForClient("client-a")).isEqualTo(1);
        assertThat(service.reservedCapacityForTests()).isEqualTo(1);
        assertThat(idempotencyIndex()).containsOnlyKeys(
                new BatchHashJobService.ClientScopedKey("client-a", "dup-key"));

        crypto.releaseAll();
        awaitStatus(first.jobId(), JobStatus.COMPLETED);
        assertThat(crypto.count("dup-item")).isEqualTo(1); // exactly one execution
        assertThat(service.getJob(first.jobId()).idempotencyKey()).isEqualTo("dup-key");
    }

    /**
     * DOD-07: every release path (refused admission rollback, retention eviction, retained-row-cap
     * eviction) drops only the owning client's composite mapping, so after A's row is gone A's raw key
     * is reusable and B's mapping for the same raw key still resolves to B's untouched row.
     */
    @Test
    @DisplayName("DOD-07: rollback, retention and cap eviction drop only the owning client's mapping")
    void releasePathsRemoveOnlyTheOwningClientMapping() throws Exception {
        // --- refused admission (queue capacity) leaves no composite mapping behind ---------------
        BlockingCryptoService blocked = new BlockingCryptoService();
        service = newService(blocked, 1, 1, 4, 1000); // one worker, one queue slot

        BatchHashJobResponse held = service.submit(request("held-item", null), "client-a");
        assertThat(blocked.awaitEntered()).isTrue();
        BatchHashJobResponse queued = service.submit(request("queued-item", "union-key"), "client-b");

        assertThatThrownBy(() -> service.submit(request("refused-item", "union-key"), "client-a"))
                .isInstanceOf(JobQueueFullException.class);

        assertThat(idempotencyIndex()).containsOnlyKeys(
                new BatchHashJobService.ClientScopedKey("client-b", "union-key"));
        assertThat(idempotencyIndex().get(new BatchHashJobService.ClientScopedKey("client-b", "union-key")))
                .isEqualTo(queued.jobId());
        assertThat(idempotencyIndex().get(new BatchHashJobService.ClientScopedKey("client-a", "union-key")))
                .isNull();
        assertThat(service.activeJobsForClient("client-a")).isEqualTo(1);
        assertThat(service.activeJobsForClient("client-b")).isEqualTo(1);

        blocked.releaseAll();
        awaitStatus(held.jobId(), JobStatus.COMPLETED);
        awaitStatus(queued.jobId(), JobStatus.COMPLETED);

        // A's refused key was never registered, so it is accepted now and never resolves to B's row.
        BatchHashJobResponse reusedAfterRefusal =
                service.submit(request("refused-item", "union-key"), "client-a");
        assertThat(reusedAfterRefusal.jobId()).isNotEqualTo(queued.jobId());
        awaitStatus(reusedAfterRefusal.jobId(), JobStatus.COMPLETED);

        // --- retention eviction ------------------------------------------------------------------
        service.shutdown();
        clock = new MutableClock(START);
        BlockingCryptoService fast = new BlockingCryptoService();
        fast.releaseAll();
        service = newService(fast, 2, 8, 4, 1000);

        BatchHashJobResponse retainedA = service.submit(request("ret-a", "ret-key"), "client-a");
        awaitStatus(retainedA.jobId(), JobStatus.COMPLETED);
        clock.advanceSeconds(400);
        BatchHashJobResponse retainedB = service.submit(request("ret-b", "ret-key"), "client-b");
        awaitStatus(retainedB.jobId(), JobStatus.COMPLETED);

        // The cutoff sits between the two completion stamps: only A's row is past retention.
        assertThat(service.evictExpiredJobs(clock.instant().minusSeconds(100))).isEqualTo(1);
        assertThatThrownBy(() -> service.getJob(retainedA.jobId()))
                .isInstanceOf(JobNotFoundException.class);
        assertThat(idempotencyIndex()).containsOnlyKeys(
                new BatchHashJobService.ClientScopedKey("client-b", "ret-key"));

        // B's mapping still resolves to B's untouched row (no new job, no second execution).
        assertThat(service.submit(request("ret-b", "ret-key"), "client-b").jobId())
                .isEqualTo(retainedB.jobId());
        // A's raw key is reusable: it starts a new job instead of resolving to the evicted row.
        BatchHashJobResponse aAfterEviction = service.submit(request("ret-a", "ret-key"), "client-a");
        assertThat(aAfterEviction.jobId()).isNotEqualTo(retainedA.jobId());
        awaitStatus(aAfterEviction.jobId(), JobStatus.COMPLETED);

        // --- retained-row-cap eviction -----------------------------------------------------------
        service.shutdown();
        clock = new MutableClock(START);
        service = newService(fast, 2, 8, 4, 1); // retained-row cap of one

        BatchHashJobResponse cappedA = service.submit(request("cap-a", "cap-key"), "client-a");
        awaitStatus(cappedA.jobId(), JobStatus.COMPLETED);
        clock.advanceSeconds(1);
        BatchHashJobResponse cappedB = service.submit(request("cap-b", "cap-key"), "client-b");
        awaitStatus(cappedB.jobId(), JobStatus.COMPLETED);

        // The cap pass drops the oldest terminal row — A's — and only A's mapping with it.
        awaitCondition(() -> idempotencyIndex().size() == 1);
        assertThat(idempotencyIndex()).containsOnlyKeys(
                new BatchHashJobService.ClientScopedKey("client-b", "cap-key"));
        assertThat(service.submit(request("cap-b", "cap-key"), "client-b").jobId())
                .isEqualTo(cappedB.jobId());

        // Strictly later completion stamp, so the cap pass has an unambiguous oldest terminal row.
        clock.advanceSeconds(1);
        BatchHashJobResponse aAfterCap = service.submit(request("cap-a", "cap-key"), "client-a");
        assertThat(aAfterCap.jobId()).isNotEqualTo(cappedA.jobId());
        awaitStatus(aAfterCap.jobId(), JobStatus.COMPLETED);
        awaitCondition(() -> aAfterCap.jobId().equals(idempotencyIndex()
                .get(new BatchHashJobService.ClientScopedKey("client-a", "cap-key"))));
    }

    /**
     * DOD-09: concurrency — cross-client submissions with one raw key produce two rows, while
     * same-client submissions with the same key and fingerprint produce exactly one row, one charge
     * and one execution.
     */
    @Test
    @DisplayName("DOD-09: concurrent same-key submissions are single-winner per client")
    void concurrentSameKeyIsSingleWinnerPerClientOnly() throws Exception {
        // --- two clients, one raw key, at the same instant --------------------------------------
        BlockingCryptoService fast = new BlockingCryptoService();
        fast.releaseAll();
        service = newService(fast, 4, 16, 100, 1000);
        BatchHashRequest shared = request("race-item", "race-key");

        CyclicBarrier start = new CyclicBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<BatchHashJobResponse>> futures = new ArrayList<>();
            futures.add(pool.submit(() -> {
                start.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                return service.submit(shared, "client-a");
            }));
            futures.add(pool.submit(() -> {
                start.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                return service.submit(shared, "client-b");
            }));
            Set<String> jobIds = new HashSet<>();
            for (Future<BatchHashJobResponse> future : futures) {
                jobIds.add(future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS).jobId());
            }
            assertThat(jobIds).hasSize(2); // no cross-client dedup
            for (String jobId : jobIds) {
                awaitStatus(jobId, JobStatus.COMPLETED);
            }
            assertThat(fast.count("race-item")).isEqualTo(2);
            assertThat(idempotencyIndex()).containsOnlyKeys(
                    new BatchHashJobService.ClientScopedKey("client-a", "race-key"),
                    new BatchHashJobService.ClientScopedKey("client-b", "race-key"));
        } finally {
            pool.shutdownNow();
        }

        // --- one client, one key, eight concurrent requests --------------------------------------
        int threads = 8;
        ExecutorService sameClientPool = Executors.newFixedThreadPool(threads);
        try {
            CyclicBarrier barrier = new CyclicBarrier(threads);
            List<Future<BatchHashJobResponse>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(sameClientPool.submit(() -> {
                    barrier.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                    return service.submit(request("same-client-item", "same-client-key"), "client-c");
                }));
            }
            Set<String> jobIds = new HashSet<>();
            for (Future<BatchHashJobResponse> future : futures) {
                jobIds.add(future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS).jobId());
            }
            assertThat(jobIds).hasSize(1); // exactly one winner for that client

            String winner = jobIds.iterator().next();
            awaitStatus(winner, JobStatus.COMPLETED);
            assertThat(fast.count("same-client-item")).isEqualTo(1); // one execution, one charge
            awaitQuotaReleased("client-c");
            assertThat(service.activeJobsForClient("client-c")).isZero();
            assertThat(idempotencyIndex())
                    .containsEntry(new BatchHashJobService.ClientScopedKey("client-c", "same-client-key"),
                            winner);
        } finally {
            sameClientPool.shutdownNow();
        }
    }

    /**
     * DOD-10: the composite's client component equals the quota bucket key for every accepted row,
     * including the {@code null}/blank cases that both fold into the {@code unknown} bucket.
     */
    @Test
    @DisplayName("DOD-10: the composite client component equals the quota bucket key")
    void compositeClientComponentMatchesQuotaBucket() throws Exception {
        BlockingCryptoService crypto = new BlockingCryptoService();
        service = newService(crypto, 2, 8, 100, 1000);

        service.submit(request("null-client-item", "null-client-key"), null);
        service.submit(request("blank-client-item", "blank-client-key"), "   ");
        service.submit(request("named-client-item", "named-client-key"), "client-a");

        Map<String, Integer> buckets = activeJobsByClient();
        assertThat(buckets).containsOnlyKeys(UNKNOWN, "client-a");
        assertThat(buckets.get(UNKNOWN)).isEqualTo(2); // null and blank share the unknown bucket
        assertThat(buckets.get("client-a")).isEqualTo(1);

        Map<BatchHashJobService.ClientScopedKey, String> index = idempotencyIndex();
        assertThat(index).containsOnlyKeys(
                new BatchHashJobService.ClientScopedKey(UNKNOWN, "null-client-key"),
                new BatchHashJobService.ClientScopedKey(UNKNOWN, "blank-client-key"),
                new BatchHashJobService.ClientScopedKey("client-a", "named-client-key"));

        // Every composite's client component is a quota bucket this service actually charges.
        Set<String> compositeClients = new HashSet<>();
        for (BatchHashJobService.ClientScopedKey scoped : index.keySet()) {
            compositeClients.add(scoped.clientKey());
        }
        assertThat(compositeClients).isEqualTo(buckets.keySet());
        assertThat(service.activeJobsForClient(null)).isEqualTo(2);
        assertThat(service.activeJobsForClient("  ")).isEqualTo(2);

        crypto.releaseAll();
        for (String jobId : index.values()) {
            awaitStatus(jobId, JobStatus.COMPLETED);
        }
        awaitCondition(() -> service.activeJobsForClient("client-a") == 0
                && service.activeJobsForClient(UNKNOWN) == 0);
    }

    // -------------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------------

    private BatchHashJobService newService(CryptoService cryptoService, int workerCount, int queueCapacity,
            int maxActiveJobsPerClient, int maxRetainedJobs) {
        return new BatchHashJobService(cryptoService, workerCount, queueCapacity, 300, 3, 30, 5000, 0,
                maxActiveJobsPerClient, maxRetainedJobs, clock, null);
    }

    private static BatchHashRequest request(String item, String idempotencyKey) {
        return new BatchHashRequest("SHA-256", List.of(item), null, idempotencyKey);
    }

    private Map<BatchHashJobService.ClientScopedKey, String> idempotencyIndex() {
        try {
            Field field = BatchHashJobService.class.getDeclaredField("idempotencyIndex");
            field.setAccessible(true);
            @SuppressWarnings("unchecked")
            Map<BatchHashJobService.ClientScopedKey, String> index =
                    (Map<BatchHashJobService.ClientScopedKey, String>) field.get(service);
            return Map.copyOf(index);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Cannot read BatchHashJobService.idempotencyIndex", e);
        }
    }

    private Map<String, Integer> activeJobsByClient() {
        try {
            Field field = BatchHashJobService.class.getDeclaredField("activeJobsByClient");
            field.setAccessible(true);
            @SuppressWarnings("unchecked")
            Map<String, Integer> buckets = (Map<String, Integer>) field.get(service);
            return Map.copyOf(buckets);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Cannot read BatchHashJobService.activeJobsByClient", e);
        }
    }

    private void awaitStatus(String jobId, JobStatus expected) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
        JobStatus observed = null;
        while (System.nanoTime() < deadline) {
            observed = service.getJob(jobId).status();
            if (observed == expected) {
                return;
            }
            sleepMillis(10);
        }
        throw new AssertionError("job " + jobId + " never reached " + expected + " (last=" + observed + ")");
    }

    private void awaitCondition(java.util.function.BooleanSupplier condition) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            sleepMillis(10);
        }
        throw new AssertionError("condition never became true within " + TIMEOUT_SECONDS + "s");
    }

    /**
     * Awaits the release of the per-client quota slots held by an already-completed job.
     *
     * <p>{@code BatchHashJobService} publishes the terminal {@code COMPLETED} status inside the job
     * monitor and returns the reservation ({@code releaseReservation(...)}) <em>after</em> that
     * monitor block, because {@code registryLock} may never be acquired while a job monitor is held
     * (see {@code claimReservation}/{@code releaseReservation}). A terminal status is therefore
     * observable a few instructions before the quota counter drops, so the zero-quota assertion must
     * settle first - the same pattern {@link #awaitCondition} already uses elsewhere in this class.
     * The assertions themselves are unchanged.</p>
     */
    private void awaitQuotaReleased(String... clientKeys) {
        awaitCondition(() -> {
            for (String clientKey : clientKeys) {
                if (service.activeJobsForClient(clientKey) != 0) {
                    return false;
                }
            }
            return true;
        });
    }

    private static void sleepMillis(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted while awaiting the registry", e);
        }
    }

    /** Counts hash invocations per content and, when blocking, parks every worker inside hash(). */
    private static final class BlockingCryptoService extends CryptoService {

        private final Map<String, AtomicInteger> invocations = new ConcurrentHashMap<>();
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);

        @Override
        public HashResponse hash(HashRequest request) {
            invocations.computeIfAbsent(request.content(), key -> new AtomicInteger()).incrementAndGet();
            entered.countDown();
            try {
                release.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return super.hash(request);
        }

        private int count(String item) {
            AtomicInteger counter = invocations.get(item);
            return counter == null ? 0 : counter.get();
        }

        private boolean awaitEntered() throws InterruptedException {
            return entered.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        }

        private void releaseAll() {
            release.countDown();
        }
    }

    private static final class MutableClock extends Clock {

        private Instant instant;
        private final ZoneId zone = ZoneOffset.UTC;

        private MutableClock(Instant start) {
            this.instant = start;
        }

        private synchronized void advanceSeconds(long seconds) {
            instant = instant.plusSeconds(seconds);
        }

        @Override
        public ZoneId getZone() {
            return zone;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public synchronized Instant instant() {
            return instant;
        }
    }
}
