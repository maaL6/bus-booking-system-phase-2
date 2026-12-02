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
import org.springframework.data.redis.core.SessionCallback;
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
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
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
    void failsOpenToDatabaseAndSwallowsInvalidationErrorsWhenRedisTimesOut() {
        StringRedisTemplate brokenRedis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> brokenOps = mock(ValueOperations.class);
        when(brokenRedis.opsForValue()).thenReturn(brokenOps);
        when(brokenOps.multiGet(anyList())).thenThrow(new QueryTimeoutException("Redis timed out"));
        when(brokenRedis.executePipelined(any(SessionCallback.class)))
                .thenThrow(new QueryTimeoutException("Redis timed out"));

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

        // Must never propagate Redis failures from write invalidations.
        client.afterCommitInvalidateTrip(5L);
        client.afterCommitInvalidateLocations();
        client.afterCommitInvalidateCatalog();
        client.afterCommitInvalidatePrincipal(99L);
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

    private static final class InMemoryRedis {
        final Map<String, String> store = new HashMap<>();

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
                long next = Long.parseLong(store.getOrDefault(key, "0")) + 1L;
                store.put(key, Long.toString(next));
                return next;
            });
            when(pipelineOps.expire(anyString(), any(Duration.class))).thenReturn(true);
            when(pipelineOps.delete(anyString())).thenAnswer(inv -> store.remove(inv.getArgument(0)) != null);

            when(redis.executePipelined(any(SessionCallback.class))).thenAnswer(inv -> {
                SessionCallback<Object> cb = inv.getArgument(0);
                cb.execute(pipelineOps);
                return List.of();
            });
            Mockito.lenient().when(valueOps.get(anyString())).thenAnswer(inv -> store.get(inv.getArgument(0)));
            return redis;
        }
    }
}
