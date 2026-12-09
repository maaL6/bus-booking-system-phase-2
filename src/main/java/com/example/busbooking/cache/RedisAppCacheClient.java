package com.example.busbooking.cache;

import com.example.busbooking.api.dto.common.PageResponse;
import com.example.busbooking.api.dto.location.LocationResponse;
import com.example.busbooking.api.dto.trip.TripResponse;
import com.example.busbooking.security.AuthenticatedPrincipal;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.function.BiFunction;
import java.util.function.Supplier;

/**
 * Redis-backed {@link AppCacheClient} using versioned cache-aside keys ({@code MGET} in 1 RTT),
 * fail-open reads/writes, a circuit breaker, and {@code AFTER_COMMIT} pipeline invalidations.
 */
final class RedisAppCacheClient implements AppCacheClient, AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(RedisAppCacheClient.class);

    static final String VER_LOCATIONS = "app:ver:locations";
    static final String VER_CATALOG = "app:ver:catalog";
    static final String VER_TRIPS = "app:ver:trips";
    private static final String DEFAULT_VERSION = "0";

    private final StringRedisTemplate redis;
    private final ObjectMapper json;
    private final AppCacheProperties properties;
    private final AppCacheCircuitBreaker circuitBreaker;
    private final AppCacheInvalidationExecutor backgroundInvalidations;

    RedisAppCacheClient(
            StringRedisTemplate redis,
            ObjectMapper json,
            AppCacheProperties properties) {
        this(redis, json, properties, new AppCacheCircuitBreaker(
                properties.getFailureThreshold(),
                properties.getCircuitOpenDuration(),
                properties.getFailureLogInterval(),
                System::nanoTime,
                log::warn,
                log::info));
    }

    RedisAppCacheClient(
            StringRedisTemplate redis,
            ObjectMapper json,
            AppCacheProperties properties,
            AppCacheCircuitBreaker circuitBreaker) {
        this(redis, json, properties, circuitBreaker, AppCacheInvalidationExecutor.boundedDaemonPool(
                AppCacheInvalidationExecutor.DEFAULT_THREADS, properties.getInvalidationQueueCapacity()));
    }

    /**
     * {@code invalidationExecutor} runs the invalidations issued while the breaker is not CLOSED. The
     * client owns it: if it is an {@link java.util.concurrent.ExecutorService}, {@link #close()} shuts it down.
     */
    RedisAppCacheClient(
            StringRedisTemplate redis,
            ObjectMapper json,
            AppCacheProperties properties,
            AppCacheCircuitBreaker circuitBreaker,
            Executor invalidationExecutor) {
        this(redis, json, properties, circuitBreaker, new AppCacheInvalidationExecutor(
                invalidationExecutor, properties.getFailureLogInterval(), System::nanoTime, log::warn));
    }

    RedisAppCacheClient(
            StringRedisTemplate redis,
            ObjectMapper json,
            AppCacheProperties properties,
            AppCacheCircuitBreaker circuitBreaker,
            AppCacheInvalidationExecutor backgroundInvalidations) {
        this.redis = Objects.requireNonNull(redis, "redis");
        this.json = Objects.requireNonNull(json, "json");
        this.properties = Objects.requireNonNull(properties, "properties");
        this.circuitBreaker = Objects.requireNonNull(circuitBreaker, "circuitBreaker");
        this.backgroundInvalidations = Objects.requireNonNull(backgroundInvalidations, "backgroundInvalidations");
    }

    /** Called by Spring when the bean is destroyed (the bean is {@link AutoCloseable}). */
    final AppCacheCircuitBreaker.State circuitState() {
        return circuitBreaker.state();
    }

    @Override
    public void close() {
        backgroundInvalidations.close();
    }

    AppCacheInvalidationExecutor backgroundInvalidations() {
        return backgroundInvalidations;
    }

    @Override
    public List<LocationResponse> getLocations(String query, Supplier<List<LocationResponse>> loader) {
        String key = locationsKey(query);
        return getOrLoad(
                "locations.get",
                List.of(VER_LOCATIONS),
                key,
                properties.getLocationsTtl(),
                VersionedLocations.class,
                VersionedLocations::new,
                loader);
    }

    @Override
    public TripResponse getTripById(Long tripId, Supplier<TripResponse> loader) {
        if (tripId == null || tripId <= 0) {
            return loader.get();
        }
        return getOrLoad(
                "trip.get",
                List.of(VER_CATALOG, tripVerKey(tripId)),
                tripKey(tripId),
                properties.getTripDetailTtl(),
                VersionedTrip.class,
                VersionedTrip::new,
                loader);
    }

    @Override
    public PageResponse<TripResponse> searchTrips(
            Long originId,
            Long destinationId,
            LocalDate departureDate,
            int page,
            int size,
            Supplier<PageResponse<TripResponse>> loader) {
        String key = tripSearchKey(originId, destinationId, departureDate, page, size);
        return getOrLoad(
                "trips.search",
                List.of(VER_TRIPS),
                key,
                properties.getTripSearchTtl(),
                VersionedTripPage.class,
                VersionedTripPage::new,
                loader);
    }

    @Override
    public AuthenticatedPrincipal loadPrincipal(Long userId, Supplier<AuthenticatedPrincipal> loader) {
        if (userId == null || userId <= 0) {
            return loader.get();
        }
        return getOrLoad(
                "principal.get",
                List.of(principalVerKey(userId)),
                principalKey(userId),
                properties.getPrincipalTtl(),
                VersionedPrincipal.class,
                VersionedPrincipal::new,
                loader);
    }

    @Override
    public void afterCommitInvalidateLocations() {
        runAfterCommit(() -> invalidate("locations.invalidate", List.of(VER_LOCATIONS, VER_CATALOG, VER_TRIPS), null));
    }

    @Override
    public void afterCommitInvalidateCatalog() {
        runAfterCommit(() -> invalidate("catalog.invalidate", List.of(VER_CATALOG, VER_TRIPS), null));
    }

    @Override
    public void afterCommitInvalidateTrip(Long tripId) {
        if (tripId == null || tripId <= 0) {
            return;
        }
        runAfterCommit(() -> invalidate("trip.invalidate", List.of(tripVerKey(tripId), VER_TRIPS), tripKey(tripId)));
    }

    @Override
    public void afterCommitInvalidateTripSeats(Long tripId) {
        if (tripId == null || tripId <= 0) {
            return;
        }
        runAfterCommit(() -> invalidate("trip.seats.invalidate", List.of(tripVerKey(tripId)), tripKey(tripId)));
    }

    @Override
    public void afterCommitInvalidatePrincipal(Long userId) {
        if (userId == null || userId <= 0) {
            return;
        }
        runAfterCommit(() -> invalidate("principal.invalidate", List.of(principalVerKey(userId)), principalKey(userId)));
    }

    private <T, W extends Versioned<T>> T getOrLoad(
            String op,
            List<String> versionKeys,
            String dataKey,
            Duration ttl,
            Class<W> wrapperType,
            BiFunction<List<String>, T, W> wrapperFactory,
            Supplier<T> loader) {
        List<String> observedVersions = null;
        if (circuitBreaker.allowCall()) {
            try {
                List<String> keys = new ArrayList<>(versionKeys.size() + 1);
                keys.addAll(versionKeys);
                keys.add(dataKey);
                List<String> values = redis.opsForValue().multiGet(keys);
                if (values != null && values.size() == keys.size()) {
                    observedVersions = extractVersions(values, versionKeys.size());
                    String raw = values.get(versionKeys.size());
                    if (raw != null) {
                        T cached = deserializeIfMatching(raw, wrapperType, observedVersions);
                        if (cached != null) {
                            circuitBreaker.recordSuccess();
                            return cached;
                        }
                    }
                }
                circuitBreaker.recordSuccess();
            } catch (RuntimeException error) {
                circuitBreaker.recordFailure(op, error);
                observedVersions = null;
            }
        }

        T loaded = loader.get();
        if (observedVersions != null && loaded != null && circuitBreaker.allowCall()) {
            writeQuietly(op + ".set", dataKey, ttl, wrapperFactory.apply(observedVersions, loaded));
        }
        return loaded;
    }

    private <T, W extends Versioned<T>> T deserializeIfMatching(
            String raw, Class<W> wrapperType, List<String> observedVersions) {
        try {
            W entry = json.readValue(raw, wrapperType);
            if (entry != null && observedVersions.equals(entry.versions())) {
                return entry.data();
            }
        } catch (RuntimeException ignored) {
            // Corrupt or schema-drifted cache entry falls back cleanly to DB without tripping the breaker.
        }
        return null;
    }

    private void writeQuietly(String op, String dataKey, Duration ttl, Object wrapper) {
        try {
            String serialized = json.writeValueAsString(wrapper);
            redis.opsForValue().set(dataKey, serialized, ttl);
            circuitBreaker.recordSuccess();
        } catch (DataAccessException error) {
            circuitBreaker.recordFailure(op, error);
        } catch (RuntimeException error) {
            if (isRedisException(error)) {
                circuitBreaker.recordFailure(op, error);
            }
        }
    }

    /**
     * KEYS: the version keys, then optionally one key to delete. ARGV[1] version TTL in ms, ARGV[2] number
     * of version keys. One atomic call on the shared connection.
     *
     * <p>Not a pipeline or MULTI: without a connection pool, Spring Data Redis opens a dedicated
     * connection (TCP connect plus AUTH handshake) for each of those, which made every booking pay for
     * a new Redis connection while still holding its JDBC connection.
     */
    static final RedisScript<Long> INVALIDATE_SCRIPT = RedisScript.of("""
            local versions = tonumber(ARGV[2])
            for i = 1, versions do
              redis.call('INCR', KEYS[i])
              redis.call('PEXPIRE', KEYS[i], ARGV[1])
            end
            for i = versions + 1, #KEYS do
              redis.call('DEL', KEYS[i])
            end
            return versions
            """, Long.class);

    /**
     * Always attempted, whatever the breaker state: a skipped invalidation leaves the other replica
     * serving a stale entry until its TTL (for a principal, stale roles).
     *
     * <p>The pipeline runs on a new dedicated connection per call (there is no connection pool), so the
     * shared connection's fail-fast {@code REJECT_COMMANDS} does not apply. Against a hung or
     * black-holed Redis one attempt can take the connect timeout, plus the HELLO/AUTH handshake (bounded
     * by the command timeout), plus the command timeout itself, and longer if resolving the host is slow.
     * It runs in {@code afterCommit}, where the request thread still holds its JDBC connection and has
     * not answered yet. Therefore:
     * <ul>
     *   <li>breaker CLOSED: run here, synchronously, so the writer reads its own write on the next
     *       request; a newly hung Redis costs only the few calls it takes to open the breaker;</li>
     *   <li>breaker OPEN or HALF_OPEN: handed to {@link AppCacheInvalidationExecutor} (small, bounded,
     *       daemon threads) and the caller returns at once; if its queue is full the invalidation is
     *       dropped and logged at WARN, rate-limited.</li>
     * </ul>
     * Fail-open either way: nothing is thrown to the caller. It never asks the breaker for permission,
     * so its outcome is reported through the bypass methods and cannot corrupt the single HALF_OPEN
     * probe accounting.
     */
    private void invalidate(String op, List<String> versionKeys, String deleteKey) {
        if (circuitBreaker.state() == AppCacheCircuitBreaker.State.CLOSED) {
            invalidateNow(op, versionKeys, deleteKey);
        } else {
            backgroundInvalidations.submit(op, () -> invalidateNow(op, versionKeys, deleteKey));
        }
    }

    private void invalidateNow(String op, List<String> versionKeys, String deleteKey) {
        Duration versionTtl = properties.getVersionTtl();
        try {
            List<String> keys = new ArrayList<>(versionKeys);
            if (deleteKey != null) {
                keys.add(deleteKey);
            }
            redis.execute(INVALIDATE_SCRIPT, keys,
                    Long.toString(versionTtl.toMillis()), Integer.toString(versionKeys.size()));
            circuitBreaker.recordBypassSuccess();
        } catch (RuntimeException error) {
            circuitBreaker.recordBypassFailure(op, error);
        }
    }

    private static void runAfterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    action.run();
                }
            });
        } else {
            action.run();
        }
    }

    private static List<String> extractVersions(List<String> values, int count) {
        List<String> versions = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            String val = values.get(i);
            versions.add(val != null ? val : DEFAULT_VERSION);
        }
        return versions;
    }

    private static boolean isRedisException(Throwable error) {
        for (Throwable current = error; current != null && current.getCause() != current; current = current.getCause()) {
            String name = current.getClass().getName();
            if (name.startsWith("org.springframework.data.redis") || name.startsWith("io.lettuce")) {
                return true;
            }
        }
        return false;
    }

    static String locationsKey(String query) {
        String normalized = query == null || query.isBlank() ? "" : query.strip().replaceAll("\\s+", " ");
        return "app:loc:v1:" + sha256(normalized);
    }

    static String tripSearchKey(Long originId, Long destinationId, LocalDate departureDate, int page, int size) {
        return "app:trips:v1:" + part(originId) + ":" + part(destinationId) + ":" + part(departureDate)
                + ":" + page + ":" + size;
    }

    static String tripKey(Long tripId) {
        return "app:trip:v1:" + tripId;
    }

    static String tripVerKey(Long tripId) {
        return "app:ver:trip:" + tripId;
    }

    static String principalKey(Long userId) {
        return "app:principal:v1:" + userId;
    }

    static String principalVerKey(Long userId) {
        return "app:ver:principal:" + userId;
    }

    private static String part(Object value) {
        return value == null ? "-" : value.toString();
    }

    private static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    private interface Versioned<T> {
        List<String> versions();

        T data();
    }

    private record VersionedLocations(List<String> versions, List<LocationResponse> data)
            implements Versioned<List<LocationResponse>> {
    }

    private record VersionedTrip(List<String> versions, TripResponse data)
            implements Versioned<TripResponse> {
    }

    private record VersionedTripPage(List<String> versions, PageResponse<TripResponse> data)
            implements Versioned<PageResponse<TripResponse>> {
    }

    private record VersionedPrincipal(List<String> versions, AuthenticatedPrincipal data)
            implements Versioned<AuthenticatedPrincipal> {
    }
}
