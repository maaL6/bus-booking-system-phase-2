package com.example.busbooking.gateway.upstream;

import java.time.Clock;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.stereotype.Component;

/**
 * The backend pools a route can be served by. Every route uses the default pool unless its metadata
 * says {@code backend-pool: read}; those routes use the read pool when one is configured
 * ({@code gateway.backend.read-uris}) and the default pool otherwise.
 *
 * <p>The pools are bulkheads: each has its own instances, health state and round robin, and a request
 * is never moved from one pool to the other. When every instance of the read pool is down, read routes
 * answer 503 while the default pool keeps serving its own routes.
 */
@Component
public class BackendPools implements DisposableBean, MeterBinder {

    /** Route metadata key that names the pool. */
    public static final String POOL_METADATA_KEY = "backend-pool";
    public static final String DEFAULT_POOL = "default";
    public static final String READ_POOL = "read";

    private final BackendRegistry defaultPool;
    /** Null when no read pool is configured. */
    private final BackendRegistry readPool;

    public BackendPools(BackendRegistry defaultPool, BackendProperties properties, Clock clock) {
        this.defaultPool = defaultPool;
        this.readPool = properties.getReadUris().isEmpty()
                ? null
                : BackendRegistry.forUris(properties.getReadUris(), properties, clock);
    }

    @Override
    public void bindTo(MeterRegistry registry) {
        registerPoolMetrics(registry, DEFAULT_POOL, this.defaultPool);
        if (this.readPool != null) {
            registerPoolMetrics(registry, READ_POOL, this.readPool);
        }
    }

    private static void registerPoolMetrics(MeterRegistry registry, String poolName, BackendRegistry pool) {
        Gauge.builder("gateway.upstream.pool.healthy", pool, BackendRegistry::healthyInstanceCount)
                .tag("pool", poolName)
                .description("Healthy upstream instances currently eligible in the gateway pool")
                .register(registry);
        Gauge.builder("gateway.upstream.pool.total", pool, r -> r.instances().size())
                .tag("pool", poolName)
                .description("Total resolved upstream instances in the gateway pool")
                .register(registry);
    }

    /** The pool that serves {@code route}; a null route (nothing matched yet) gets the default pool. */
    public BackendRegistry forRoute(Route route) {
        Object name = route == null ? null : route.getMetadata().get(POOL_METADATA_KEY);
        if (name == null || DEFAULT_POOL.equals(name)) {
            return defaultPool;
        }
        if (READ_POOL.equals(name)) {
            return readPool != null ? readPool : defaultPool;
        }
        throw new IllegalStateException("Route " + route.getId() + " names an unknown backend pool: " + name);
    }

    /** The read pool, or null when none is configured. */
    public BackendRegistry readPool() {
        return readPool;
    }

    @Override
    public void destroy() {
        if (readPool != null) {
            readPool.destroy();
        }
    }
}
