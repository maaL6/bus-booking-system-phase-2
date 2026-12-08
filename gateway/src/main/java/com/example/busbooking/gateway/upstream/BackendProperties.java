package com.example.busbooking.gateway.upstream;

import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration for multi-instance backend discovery, active readiness probing, and safe GET
 * failover across replicas.
 */
@ConfigurationProperties("gateway.backend")
public class BackendProperties {

    private List<String> uris = List.of();
    private List<String> readUris = List.of();
    private Duration refreshInterval = Duration.ofSeconds(2);
    private boolean healthCheckEnabled = true;
    private Duration healthCheckTimeout = Duration.ofSeconds(1);
    private Duration unhealthyCooldown = Duration.ofSeconds(5);
    private int maxGetAttempts = 3;

    public List<String> getUris() {
        return uris;
    }

    public void setUris(List<String> uris) {
        this.uris = uris == null ? List.of() : List.copyOf(uris);
    }

    /**
     * Instances of the read pool, which serves the routes marked {@code backend-pool: read}. Empty: those
     * routes use the default pool, so a deployment with one backend service needs no extra setting.
     */
    public List<String> getReadUris() {
        return readUris;
    }

    public void setReadUris(List<String> readUris) {
        this.readUris = readUris == null ? List.of()
                : readUris.stream().filter(uri -> uri != null && !uri.isBlank()).toList();
    }

    public Duration getRefreshInterval() {
        return refreshInterval;
    }

    public void setRefreshInterval(Duration refreshInterval) {
        if (refreshInterval == null || refreshInterval.isZero() || refreshInterval.isNegative()) {
            throw new IllegalArgumentException("gateway.backend.refresh-interval must be positive");
        }
        this.refreshInterval = refreshInterval;
    }

    public boolean isHealthCheckEnabled() {
        return healthCheckEnabled;
    }

    public void setHealthCheckEnabled(boolean healthCheckEnabled) {
        this.healthCheckEnabled = healthCheckEnabled;
    }

    public Duration getHealthCheckTimeout() {
        return healthCheckTimeout;
    }

    public void setHealthCheckTimeout(Duration healthCheckTimeout) {
        if (healthCheckTimeout == null || healthCheckTimeout.isZero() || healthCheckTimeout.isNegative()) {
            throw new IllegalArgumentException("gateway.backend.health-check-timeout must be positive");
        }
        this.healthCheckTimeout = healthCheckTimeout;
    }

    public Duration getUnhealthyCooldown() {
        return unhealthyCooldown;
    }

    public void setUnhealthyCooldown(Duration unhealthyCooldown) {
        if (unhealthyCooldown == null || unhealthyCooldown.isNegative()) {
            throw new IllegalArgumentException("gateway.backend.unhealthy-cooldown must not be negative");
        }
        this.unhealthyCooldown = unhealthyCooldown;
    }

    public int getMaxGetAttempts() {
        return maxGetAttempts;
    }

    public void setMaxGetAttempts(int maxGetAttempts) {
        if (maxGetAttempts < 1) {
            throw new IllegalArgumentException("gateway.backend.max-get-attempts must be at least 1");
        }
        this.maxGetAttempts = maxGetAttempts;
    }
}
