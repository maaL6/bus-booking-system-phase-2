package com.example.busbooking.cache;

import com.example.busbooking.api.dto.common.PageResponse;
import com.example.busbooking.api.dto.location.LocationResponse;
import com.example.busbooking.api.dto.trip.TripResponse;
import com.example.busbooking.domain.enums.RoleName;
import com.example.busbooking.domain.enums.TripStatus;
import com.example.busbooking.security.AuthenticatedPrincipal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.core.RedisOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RedisAppCacheClientTest {

    private final ObjectMapper objectMapper = JsonMapper.builder().build();

    @AfterEach
    void clearTxSync() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void cachesTripsLocationsAndPrincipalsAndInvalidatesAfterCommit() {
        InMemoryRedis backing = new InMemoryRedis();
        RedisAppCacheClient client = new RedisAppCacheClient(backing.template(), objectMapper, defaultProps());

        AtomicInteger locationLoads = new AtomicInteger();
        List<LocationResponse> loc1 = client.getLocations("Ha Noi", () -> {
            locationLoads.incrementAndGet();
            return List.of(new LocationResponse(1L, "Ben xe My Dinh", "Ha Noi", "20 Pham Hung"));
        });
        List<LocationResponse> loc2 = client.getLocations("  Ha   Noi ", () -> {
            locationLoads.incrementAndGet();
            return List.of();
        });
        assertThat(locationLoads.get()).isEqualTo(1);
        assertThat(loc2).isEqualTo(loc1);

        AtomicInteger tripLoads = new AtomicInteger();
        TripResponse tripV1 = sampleTrip(10L, 4);
        assertThat(client.getTripById(10L, () -> {
            tripLoads.incrementAndGet();
            return tripV1;
        })).isEqualTo(tripV1);
        assertThat(client.getTripById(10L, () -> {
            tripLoads.incrementAndGet();
            return sampleTrip(10L, 99);
        })).isEqualTo(tripV1);
        assertThat(tripLoads.get()).isEqualTo(1);

        // Simulate transaction rollback: invalidation must NOT run when tx rolls back.
        TransactionSynchronizationManager.initSynchronization();
        client.afterCommitInvalidateTrip(10L);
        List<TransactionSynchronization> syncs = TransactionSynchronizationManager.getSynchronizations();
        for (TransactionSynchronization sync : syncs) {
            sync.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);
        }
        TransactionSynchronizationManager.clearSynchronization();
        assertThat(client.getTripById(10L, () -> {
            tripLoads.incrementAndGet();
            return sampleTrip(10L, 99);
        }).availableSeats()).isEqualTo(4);
        assertThat(tripLoads.get()).isEqualTo(1);

        // Simulate committed transaction: next read must hit DB and refresh seats.
        TransactionSynchronizationManager.initSynchronization();
        client.afterCommitInvalidateTrip(10L);
        for (TransactionSynchronization sync : TransactionSynchronizationManager.getSynchronizations()) {
            sync.afterCommit();
        }
        TransactionSynchronizationManager.clearSynchronization();
        TripResponse tripV2 = sampleTrip(10L, 3);
        assertThat(client.getTripById(10L, () -> {
            tripLoads.incrementAndGet();
            return tripV2;
        }).availableSeats()).isEqualTo(3);
        assertThat(tripLoads.get()).isEqualTo(2);

        // Search page caching & catalog invalidation.
        AtomicInteger searchLoads = new AtomicInteger();
        LocalDate date = LocalDate.of(2026, 12, 10);
        PageResponse<TripResponse> page1 = new PageResponse<>(List.of(tripV2), 0, 20, 1, 1, false);
        assertThat(client.searchTrips(1L, 2L, date, 0, 20, () -> {
            searchLoads.incrementAndGet();
            return page1;
        })).isEqualTo(page1);
        assertThat(client.searchTrips(1L, 2L, date, 0, 20, () -> {
            searchLoads.incrementAndGet();
            return page1;
        })).isEqualTo(page1);
        assertThat(searchLoads.get()).isEqualTo(1);

        client.afterCommitInvalidateCatalog();
        assertThat(client.searchTrips(1L, 2L, date, 0, 20, () -> {
            searchLoads.incrementAndGet();
            return page1;
        })).isEqualTo(page1);
        assertThat(searchLoads.get()).isEqualTo(2);

        // Principal caching & invalidation.
        AtomicInteger userLoads = new AtomicInteger();
        AuthenticatedPrincipal userV1 = new AuthenticatedPrincipal(7L, "u@example.com", RoleName.USER);
        assertThat(client.loadPrincipal(7L, () -> {
            userLoads.incrementAndGet();
            return userV1;
        })).isEqualTo(userV1);
        assertThat(client.loadPrincipal(7L, () -> {
            userLoads.incrementAndGet();
            return new AuthenticatedPrincipal(7L, "u@example.com", RoleName.ADMIN);
        })).isEqualTo(userV1);
        assertThat(userLoads.get()).isEqualTo(1);

        client.afterCommitInvalidatePrincipal(7L);
        AuthenticatedPrincipal userV2 = new AuthenticatedPrincipal(7L, "u@example.com", RoleName.ADMIN);
        assertThat(client.loadPrincipal(7L, () -> {
            userLoads.incrementAndGet();
            return userV2;
        })).isEqualTo(userV2);
        assertThat(userLoads.get()).isEqualTo(2);
    }

    @Test
    @SuppressWarnings("unchecked")
    void failsOpenToDatabaseWhenRedisReadsTimeOut() {
        StringRedisTemplate brokenRedis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> brokenOps = mock(ValueOperations.class);
        when(brokenRedis.opsForValue()).thenReturn(brokenOps);
        when(brokenOps.multiGet(anyList())).thenThrow(new QueryTimeoutException("Redis timed out"));

        RedisAppCacheClient client = new RedisAppCacheClient(brokenRedis, objectMapper, defaultProps());

        AtomicInteger dbCalls = new AtomicInteger();
        TripResponse trip = sampleTrip(5L, 8);
        assertThat(client.getTripById(5L, () -> {
            dbCalls.incrementAndGet();
            return trip;
        })).isEqualTo(trip);
        assertThat(client.getTripById(5L, () -> {
            dbCalls.incrementAndGet();
            return trip;
        })).isEqualTo(trip);
        assertThat(dbCalls.get()).isEqualTo(2);
    }

    @Test
    @SuppressWarnings("unchecked")
    void invalidationIsOneScriptCallAndNeverAPipeline() {
        // A pipeline (or MULTI) makes Spring Data Redis open a dedicated connection for every call when no
        // pool is configured: one TCP connect and AUTH handshake per booking. A script runs on the shared one.
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        RedisAppCacheClient client = new RedisAppCacheClient(
                redis, objectMapper, defaultProps(), newBreaker(), new QueuedExecutor());

        client.afterCommitInvalidateTripSeats(5L);

        verify(redis, times(1)).execute(any(RedisScript.class), anyList(), any(Object[].class));
        verify(redis, never()).executePipelined(any(org.springframework.data.redis.core.SessionCallback.class));
        verify(redis, never()).executePipelined(any(org.springframework.data.redis.core.RedisCallback.class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void invalidationFailuresNeverPropagateAndEveryInvalidationReachesRedis() {
        // No read ever happens here, so the breaker is only touched by the invalidations themselves.
        StringRedisTemplate brokenRedis = mock(StringRedisTemplate.class);
        when(brokenRedis.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                .thenThrow(new QueryTimeoutException("Redis timed out"));
        AppCacheCircuitBreaker breaker = newBreaker();
        QueuedExecutor background = new QueuedExecutor();
        RedisAppCacheClient client = new RedisAppCacheClient(
                brokenRedis, objectMapper, defaultProps(), breaker, background);

        // Must never propagate Redis failures, and (threshold is 2) must keep attempting after the
        // breaker has opened: each of the five calls has to reach the pipeline.
        client.afterCommitInvalidateTrip(5L);
        client.afterCommitInvalidateTripSeats(5L);
        client.afterCommitInvalidateLocations();
        client.afterCommitInvalidateCatalog();
        client.afterCommitInvalidatePrincipal(99L);

        // The first two ran on the caller while CLOSED and opened the breaker; the other three were
        // handed to the background executor instead of making the caller wait.
        verify(brokenRedis, times(2)).execute(any(RedisScript.class), anyList(), any(Object[].class));
        assertThat(breaker.state()).isEqualTo(AppCacheCircuitBreaker.State.OPEN);
        assertThat(background.tasks).hasSize(3);

        background.runAll();
        verify(brokenRedis, times(5)).execute(any(RedisScript.class), anyList(), any(Object[].class));
        assertThat(breaker.state()).isEqualTo(AppCacheCircuitBreaker.State.OPEN);
    }

    @Test
    void invalidationRunsOnTheCallerWhileTheBreakerIsClosed() {
        InMemoryRedis backing = new InMemoryRedis();
        Executor mustNotBeUsed = task -> {
            throw new AssertionError("a CLOSED breaker must not defer invalidations");
        };
        RedisAppCacheClient client = new RedisAppCacheClient(
                backing.template(), objectMapper, defaultProps(), newBreaker(), mustNotBeUsed);

        client.afterCommitInvalidatePrincipal(7L);

        // Done before the call returned: the writer's next request reads its own write.
        assertThat(backing.store).containsEntry(RedisAppCacheClient.principalVerKey(7L), "1");
    }

    @Test
    void invalidationIsAttemptedInTheBackgroundWhileBreakerIsOpen() {
        InMemoryRedis backing = new InMemoryRedis();
        AppCacheCircuitBreaker breaker = newBreaker();
        openBreaker(breaker);
        assertThat(breaker.state()).isEqualTo(AppCacheCircuitBreaker.State.OPEN);
        QueuedExecutor background = new QueuedExecutor();
        RedisAppCacheClient client = new RedisAppCacheClient(
                backing.template(), objectMapper, defaultProps(), breaker, background);

        client.afterCommitInvalidatePrincipal(7L);

        assertThat(backing.ops).as("nothing ran on the calling thread").isEmpty();
        assertThat(background.tasks).hasSize(1);

        background.runAll();
        assertThat(backing.store).containsEntry(RedisAppCacheClient.principalVerKey(7L), "1");
        assertThat(backing.ops).contains("INCR " + RedisAppCacheClient.principalVerKey(7L));
        // A successful invalidation does not close the breaker: only the half-open probe decides that.
        assertThat(breaker.state()).isEqualTo(AppCacheCircuitBreaker.State.OPEN);
    }

    @Test
    @SuppressWarnings("unchecked")
    void backgroundInvalidationFailureDoesNotPropagateAndIsReportedToTheBreaker() {
        StringRedisTemplate brokenRedis = mock(StringRedisTemplate.class);
        when(brokenRedis.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                .thenThrow(new QueryTimeoutException("Redis timed out"));
        AtomicLong nowNanos = new AtomicLong(1_000_000_000L);
        List<String> warns = new ArrayList<>();
        AppCacheCircuitBreaker breaker = new AppCacheCircuitBreaker(
                2, Duration.ofSeconds(10), Duration.ofSeconds(10), nowNanos::get, warns::add, msg -> { });
        openBreaker(breaker);
        QueuedExecutor background = new QueuedExecutor();
        RedisAppCacheClient client = new RedisAppCacheClient(
                brokenRedis, objectMapper, defaultProps(), breaker, background);

        client.afterCommitInvalidatePrincipal(7L);
        verify(brokenRedis, never()).execute(any(RedisScript.class), anyList(), any(Object[].class));

        nowNanos.addAndGet(Duration.ofSeconds(11).toNanos()); // past the WARN rate limit
        background.runAll();

        verify(brokenRedis, times(1)).execute(any(RedisScript.class), anyList(), any(Object[].class));
        assertThat(breaker.state()).isEqualTo(AppCacheCircuitBreaker.State.OPEN);
        assertThat(warns.getLast()).contains("op=principal.invalidate").contains("state=OPEN");
    }

    @Test
    void backgroundInvalidationSuccessIsReportedToTheBreakerOnceItHasClosed() {
        InMemoryRedis backing = new InMemoryRedis();
        AtomicLong nowNanos = new AtomicLong(1_000_000_000L);
        AppCacheCircuitBreaker breaker = newBreaker(nowNanos);
        openBreaker(breaker);
        QueuedExecutor background = new QueuedExecutor();
        RedisAppCacheClient client = new RedisAppCacheClient(
                backing.template(), objectMapper, defaultProps(), breaker, background);
        client.afterCommitInvalidatePrincipal(7L); // queued while OPEN

        // Redis recovers before the queued invalidation runs, then one read fails.
        nowNanos.addAndGet(Duration.ofSeconds(11).toNanos());
        assertThat(breaker.allowCall()).isTrue();
        breaker.recordSuccess();
        breaker.recordFailure("trips.search", new QueryTimeoutException("Redis timed out"));

        background.runAll(); // succeeds: recordBypassSuccess resets the consecutive-failure count

        breaker.recordFailure("trips.search", new QueryTimeoutException("Redis timed out"));
        assertThat(breaker.state()).isEqualTo(AppCacheCircuitBreaker.State.CLOSED);
    }

    @Test
    @SuppressWarnings("unchecked")
    void invalidationRejectedByAFullQueueIsDroppedWithoutThrowing() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        AppCacheCircuitBreaker breaker = newBreaker();
        openBreaker(breaker);
        Executor full = task -> {
            throw new RejectedExecutionException("queue full");
        };
        RedisAppCacheClient client = new RedisAppCacheClient(redis, objectMapper, defaultProps(), breaker, full);

        TransactionSynchronizationManager.initSynchronization();
        client.afterCommitInvalidatePrincipal(7L);
        for (TransactionSynchronization sync : TransactionSynchronizationManager.getSynchronizations()) {
            sync.afterCommit();
        }
        TransactionSynchronizationManager.clearSynchronization();

        verify(redis, never()).execute(any(RedisScript.class), anyList(), any(Object[].class));
        assertThat(breaker.state()).isEqualTo(AppCacheCircuitBreaker.State.OPEN);
    }

    @Test
    void closeShutsDownTheOwnedExecutor() {
        ExecutorService pool = AppCacheInvalidationExecutor.boundedDaemonPool(1, 4);
        RedisAppCacheClient client = new RedisAppCacheClient(
                new InMemoryRedis().template(), objectMapper, defaultProps(), newBreaker(), pool);

        client.close();

        assertThat(pool.isShutdown()).isTrue();
    }

    @Test
    void invalidationIsAttemptedWhileAnotherThreadHoldsTheHalfOpenProbe() {
        InMemoryRedis backing = new InMemoryRedis();
        AtomicLong nowNanos = new AtomicLong(1_000_000_000L);
        AppCacheCircuitBreaker breaker = newBreaker(nowNanos);
        openBreaker(breaker);
        nowNanos.addAndGet(Duration.ofSeconds(11).toNanos());
        assertThat(breaker.allowCall()).isTrue(); // another caller is the half-open probe
        assertThat(breaker.state()).isEqualTo(AppCacheCircuitBreaker.State.HALF_OPEN);
        QueuedExecutor background = new QueuedExecutor();
        RedisAppCacheClient client = new RedisAppCacheClient(
                backing.template(), objectMapper, defaultProps(), breaker, background);

        client.afterCommitInvalidatePrincipal(7L);
        assertThat(backing.ops).as("HALF_OPEN is not CLOSED: deferred too").isEmpty();
        background.runAll();

        assertThat(backing.store).containsEntry(RedisAppCacheClient.principalVerKey(7L), "1");
        // The invalidation neither completed nor stole the in-flight probe.
        assertThat(breaker.state()).isEqualTo(AppCacheCircuitBreaker.State.HALF_OPEN);
        assertThat(breaker.allowCall()).isFalse();
    }

    /**
     * The production wiring (no injected executor) with a hung Redis: once the breaker is open, an
     * invalidation run from {@code afterCommit} must return without waiting for Redis, because the
     * request thread still holds its JDBC connection there. The Redis call still happens, on another
     * thread. The bounds below are waits on latches, not sleeps: they only fail the test instead of
     * hanging the build.
     */
    @Test
    @SuppressWarnings("unchecked")
    void afterCommitInvalidationDoesNotWaitOnAHungRedisWhileTheBreakerIsOpen() throws Exception {
        CountDownLatch redisReleased = new CountDownLatch(1);
        CountDownLatch redisCalled = new CountDownLatch(1);
        AtomicReference<Thread> redisCaller = new AtomicReference<>();
        StringRedisTemplate hungRedis = mock(StringRedisTemplate.class);
        when(hungRedis.execute(any(RedisScript.class), anyList(), any(Object[].class))).thenAnswer(inv -> {
            redisCaller.set(Thread.currentThread());
            redisCalled.countDown();
            redisReleased.await(10, TimeUnit.SECONDS); // a black-holed Redis
            throw new QueryTimeoutException("Redis timed out");
        });
        AppCacheCircuitBreaker breaker = newBreaker();
        openBreaker(breaker);
        RedisAppCacheClient client = new RedisAppCacheClient(hungRedis, objectMapper, defaultProps(), breaker);
        try {
            TransactionSynchronizationManager.initSynchronization();
            client.afterCommitInvalidatePrincipal(7L);
            List<TransactionSynchronization> syncs = TransactionSynchronizationManager.getSynchronizations();
            TransactionSynchronizationManager.clearSynchronization();

            assertTimeoutPreemptively(Duration.ofSeconds(2),
                    () -> syncs.forEach(TransactionSynchronization::afterCommit),
                    "afterCommit waited on a hung Redis while the breaker was open");

            assertThat(redisCalled.await(5, TimeUnit.SECONDS)).as("invalidation still attempted").isTrue();
            assertThat(redisCaller.get()).isNotSameAs(Thread.currentThread());
            assertThat(redisCaller.get().isDaemon()).isTrue();
        } finally {
            redisReleased.countDown();
            client.close();
        }
    }

    @Test
    void tripInvalidationTouchesTripVersionGlobalSearchVersionAndDetailKey() {
        InMemoryRedis backing = new InMemoryRedis();
        RedisAppCacheClient client = new RedisAppCacheClient(backing.template(), objectMapper, defaultProps());

        client.afterCommitInvalidateTrip(10L);

        assertThat(backing.ops).containsExactlyInAnyOrder(
                "INCR app:ver:trip:10", "EXPIRE app:ver:trip:10",
                "INCR app:ver:trips", "EXPIRE app:ver:trips",
                "DEL app:trip:v1:10");
    }

    @Test
    void seatInvalidationTouchesOnlyTheTripVersionAndDetailKey() {
        InMemoryRedis backing = new InMemoryRedis();
        RedisAppCacheClient client = new RedisAppCacheClient(backing.template(), objectMapper, defaultProps());

        client.afterCommitInvalidateTripSeats(10L);

        assertThat(backing.ops).containsExactlyInAnyOrder(
                "INCR app:ver:trip:10", "EXPIRE app:ver:trip:10",
                "DEL app:trip:v1:10");
        assertThat(backing.store).doesNotContainKey(RedisAppCacheClient.VER_TRIPS);
    }

    @Test
    void seatInvalidationRefreshesTripDetailButKeepsCachedSearchPages() {
        InMemoryRedis backing = new InMemoryRedis();
        RedisAppCacheClient client = new RedisAppCacheClient(backing.template(), objectMapper, defaultProps());
        LocalDate date = LocalDate.of(2026, 12, 10);
        TripResponse before = sampleTrip(10L, 4);
        PageResponse<TripResponse> page = new PageResponse<>(List.of(before), 0, 20, 1, 1, false);
        AtomicInteger searchLoads = new AtomicInteger();
        AtomicInteger tripLoads = new AtomicInteger();
        client.searchTrips(1L, 2L, date, 0, 20, () -> {
            searchLoads.incrementAndGet();
            return page;
        });
        client.getTripById(10L, () -> {
            tripLoads.incrementAndGet();
            return before;
        });

        client.afterCommitInvalidateTripSeats(10L);

        client.searchTrips(1L, 2L, date, 0, 20, () -> {
            searchLoads.incrementAndGet();
            return page;
        });
        TripResponse after = sampleTrip(10L, 3);
        assertThat(client.getTripById(10L, () -> {
            tripLoads.incrementAndGet();
            return after;
        })).isEqualTo(after);
        assertThat(searchLoads.get()).isEqualTo(1);
        assertThat(tripLoads.get()).isEqualTo(2);

        // A full trip invalidation (admin save) still drops every cached search page.
        client.afterCommitInvalidateTrip(10L);
        client.searchTrips(1L, 2L, date, 0, 20, () -> {
            searchLoads.incrementAndGet();
            return page;
        });
        assertThat(searchLoads.get()).isEqualTo(2);
    }

    @Test
    void catalogAndLocationInvalidationsStillBumpTheGlobalTripSearchVersion() {
        InMemoryRedis backing = new InMemoryRedis();
        RedisAppCacheClient client = new RedisAppCacheClient(backing.template(), objectMapper, defaultProps());

        client.afterCommitInvalidateCatalog();
        assertThat(backing.ops).containsExactlyInAnyOrder(
                "INCR app:ver:catalog", "EXPIRE app:ver:catalog",
                "INCR app:ver:trips", "EXPIRE app:ver:trips");

        backing.ops.clear();
        client.afterCommitInvalidateLocations();
        assertThat(backing.ops).containsExactlyInAnyOrder(
                "INCR app:ver:locations", "EXPIRE app:ver:locations",
                "INCR app:ver:catalog", "EXPIRE app:ver:catalog",
                "INCR app:ver:trips", "EXPIRE app:ver:trips");
    }

    @Test
    void ignoresCorruptCachedJsonAndRefreshesFromDatabase() {
        InMemoryRedis backing = new InMemoryRedis();
        backing.store.put(RedisAppCacheClient.tripKey(42L), "{not-valid-json");

        RedisAppCacheClient client = new RedisAppCacheClient(backing.template(), objectMapper, defaultProps());
        TripResponse expected = sampleTrip(42L, 12);
        TripResponse actual = client.getTripById(42L, () -> expected);

        assertThat(actual).isEqualTo(expected);
        assertThat(backing.store.get(RedisAppCacheClient.tripKey(42L))).contains("\"availableSeats\":12");
    }

    private static AppCacheCircuitBreaker newBreaker() {
        return newBreaker(new AtomicLong(1_000_000_000L));
    }

    private static AppCacheCircuitBreaker newBreaker(AtomicLong nowNanos) {
        return new AppCacheCircuitBreaker(
                2, Duration.ofSeconds(10), Duration.ofSeconds(10), nowNanos::get, msg -> { }, msg -> { });
    }

    private static void openBreaker(AppCacheCircuitBreaker breaker) {
        breaker.recordFailure("trips.search", new QueryTimeoutException("Redis timed out"));
        breaker.recordFailure("trips.search", new QueryTimeoutException("Redis timed out"));
    }

    private static AppCacheProperties defaultProps() {
        AppCacheProperties props = new AppCacheProperties();
        props.setFailureThreshold(2);
        props.setCircuitOpenDuration(Duration.ofSeconds(10));
        return props;
    }

    private static TripResponse sampleTrip(Long id, int seats) {
        return new TripResponse(
                id,
                1L,
                2L,
                new TripResponse.RouteDetails("Ben xe A", "Ben xe B", 120),
                new TripResponse.VehicleDetails("LIMOUSINE", 16, "Avail Express"),
                "Ben xe A",
                "Ben xe B",
                "LIMOUSINE",
                "Avail Express",
                LocalDateTime.of(2026, 12, 10, 8, 30),
                LocalDateTime.of(2026, 12, 10, 10, 30),
                new BigDecimal("180000.00"),
                seats,
                TripStatus.SCHEDULED);
    }

    /** Collects submitted tasks so a test decides when (and on which thread: its own) they run. */
    private static final class QueuedExecutor implements Executor {
        final List<Runnable> tasks = new ArrayList<>();

        @Override
        public void execute(Runnable task) {
            tasks.add(task);
        }

        void runAll() {
            List<Runnable> pending = new ArrayList<>(tasks);
            tasks.clear();
            pending.forEach(Runnable::run);
        }
    }

    private static final class InMemoryRedis {
        final Map<String, String> store = new HashMap<>();
        /** Pipeline commands in the order issued, e.g. {@code INCR key}, {@code EXPIRE key}, {@code DEL key}. */
        final List<String> ops = new ArrayList<>();

        @SuppressWarnings("unchecked")
        StringRedisTemplate template() {
            StringRedisTemplate redis = mock(StringRedisTemplate.class);
            ValueOperations<String, String> valueOps = mock(ValueOperations.class);
            when(redis.opsForValue()).thenReturn(valueOps);
            when(valueOps.multiGet(anyList())).thenAnswer(inv -> {
                List<String> keys = inv.getArgument(0);
                List<String> out = new ArrayList<>(keys.size());
                for (String key : keys) {
                    out.add(store.get(key));
                }
                return out;
            });
            doAnswer(inv -> {
                store.put(inv.getArgument(0), inv.getArgument(1));
                return null;
            }).when(valueOps).set(anyString(), anyString(), any(Duration.class));

            RedisOperations<String, String> pipelineOps = mock(RedisOperations.class);
            ValueOperations<String, String> pipeValueOps = mock(ValueOperations.class);
            when(pipelineOps.opsForValue()).thenReturn(pipeValueOps);
            when(pipeValueOps.increment(anyString())).thenAnswer(inv -> {
                String key = inv.getArgument(0);
                ops.add("INCR " + key);
                long next = Long.parseLong(store.getOrDefault(key, "0")) + 1L;
                store.put(key, Long.toString(next));
                return next;
            });
            when(pipelineOps.expire(anyString(), any(Duration.class))).thenAnswer(inv -> {
                ops.add("EXPIRE " + inv.getArgument(0));
                return true;
            });
            when(pipelineOps.delete(anyString())).thenAnswer(inv -> {
                ops.add("DEL " + inv.getArgument(0));
                return store.remove(inv.getArgument(0)) != null;
            });

            // Model of the invalidation script: INCR + PEXPIRE for the first ARGV[2] keys, DEL for the rest.
            when(redis.execute(any(RedisScript.class), anyList(), any(Object[].class))).thenAnswer(inv -> {
                List<String> keys = inv.getArgument(1);
                int versionKeys = Integer.parseInt(inv.getArgument(3, String.class));
                for (int i = 0; i < keys.size(); i++) {
                    if (i < versionKeys) {
                        pipeValueOps.increment(keys.get(i));
                        pipelineOps.expire(keys.get(i), Duration.ofMillis(Long.parseLong(inv.getArgument(2, String.class))));
                    } else {
                        pipelineOps.delete(keys.get(i));
                    }
                }
                return (long) versionKeys;
            });
            Mockito.lenient().when(valueOps.get(anyString())).thenAnswer(inv -> store.get(inv.getArgument(0)));
            return redis;
        }
    }
}
