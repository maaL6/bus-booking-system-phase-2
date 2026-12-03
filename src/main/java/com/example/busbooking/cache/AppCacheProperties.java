package com.example.busbooking.cache;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/** Configuration for the fail-open Redis application read and principal cache. */
@ConfigurationProperties(prefix = "app.cache")
public class AppCacheProperties {

    private boolean enabled = true;
    private Duration locationsTtl = Duration.ofSeconds(60);
    private Duration tripDetailTtl = Duration.ofSeconds(15);
    private Duration tripSearchTtl = Duration.ofSeconds(15);
    private Duration principalTtl = Duration.ofSeconds(60);
    private Duration versionTtl = Duration.ofHours(24);
    private Duration circuitOpenDuration = Duration.ofSeconds(10);
    private int failureThreshold = 2;
    private Duration failureLogInterval = Duration.ofSeconds(10);
    private int invalidationQueueCapacity = 256;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public Duration getLocationsTtl() {
        return locationsTtl;
    }

    public void setLocationsTtl(Duration locationsTtl) {
        this.locationsTtl = requirePositive(locationsTtl, "app.cache.locations-ttl");
    }

    public Duration getTripDetailTtl() {
        return tripDetailTtl;
    }

    public void setTripDetailTtl(Duration tripDetailTtl) {
        this.tripDetailTtl = requirePositive(tripDetailTtl, "app.cache.trip-detail-ttl");
    }

    public Duration getTripSearchTtl() {
        return tripSearchTtl;
    }

    public void setTripSearchTtl(Duration tripSearchTtl) {
        this.tripSearchTtl = requirePositive(tripSearchTtl, "app.cache.trip-search-ttl");
    }

    public Duration getPrincipalTtl() {
        return principalTtl;
    }

    public void setPrincipalTtl(Duration principalTtl) {
        this.principalTtl = requirePositive(principalTtl, "app.cache.principal-ttl");
    }

    public Duration getVersionTtl() {
        return versionTtl;
    }

    public void setVersionTtl(Duration versionTtl) {
        this.versionTtl = requirePositive(versionTtl, "app.cache.version-ttl");
    }

    public Duration getCircuitOpenDuration() {
        return circuitOpenDuration;
    }

    public void setCircuitOpenDuration(Duration circuitOpenDuration) {
        this.circuitOpenDuration = requirePositive(circuitOpenDuration, "app.cache.circuit-open-duration");
    }

    public int getFailureThreshold() {
        return failureThreshold;
    }

    public void setFailureThreshold(int failureThreshold) {
        if (failureThreshold < 1) {
            throw new IllegalArgumentException("app.cache.failure-threshold must be at least 1");
        }
        this.failureThreshold = failureThreshold;
    }

    public int getInvalidationQueueCapacity() {
        return invalidationQueueCapacity;
    }

    /**
     * Pending invalidations the background executor holds while the circuit breaker is not CLOSED;
     * beyond that they are dropped (logged at WARN, rate-limited).
     */
    public void setInvalidationQueueCapacity(int invalidationQueueCapacity) {
        if (invalidationQueueCapacity < 1) {
            throw new IllegalArgumentException("app.cache.invalidation-queue-capacity must be at least 1");
        }
        this.invalidationQueueCapacity = invalidationQueueCapacity;
    }

    public Duration getFailureLogInterval() {
        return failureLogInterval;
    }

    public void setFailureLogInterval(Duration failureLogInterval) {
        this.failureLogInterval = requirePositive(failureLogInterval, "app.cache.failure-log-interval");
    }

    private static Duration requirePositive(Duration value, String name) {
        if (value == null || value.isZero() || value.isNegative()) {
            throw new IllegalArgumentException(name + " must be a positive duration");
        }
        return value;
    }
}
