package com.example.busbooking.gateway.upstream;

import io.netty.channel.ChannelOption;
import io.netty.util.NetUtil;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.netty.http.client.HttpClient;

/**
 * Tracks backend instances and their health.
 *
 * <p>Instances come from {@code gateway.backend.uris} when set, or from {@code gateway.backend-uri}.
 * A hostname (other than {@code localhost}) is expanded to one instance per DNS address (for example
 * Docker Compose's {@code backend} service name when scaled to multiple replicas), re-resolved on every
 * refresh. When more than one instance exists and health checking is enabled,
 * each instance's {@code /actuator/health/readiness} endpoint is probed periodically so shutting-down
 * or unready replicas are skipped before any request fails.
 */
@Component
public class BackendRegistry implements DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(BackendRegistry.class);
    private static final String READINESS_PATH = "/actuator/health/readiness";

    public enum CircuitState {
        CLOSED,
        OPEN,
        HALF_OPEN
    }

    private enum CandidateDecision {
        ALLOWED,
        UNAVAILABLE,
        CIRCUIT_BLOCKED
    }

    private final List<URI> seedUris;
    private final BackendProperties properties;
    private final Clock clock;
    private final Function<String, List<InetAddress>> dnsLookup;
    private final Function<URI, Mono<Boolean>> readinessProbe;
    private final ConcurrentHashMap<URI, InstanceState> states = new ConcurrentHashMap<>();
    /**
     * Last successful DNS answer per hostname seed, kept through failed lookups. Only the constructor
     * and one refresh cycle at a time touch it; {@link #cycleRunning} orders consecutive cycles.
     */
    private final Map<URI, List<URI>> lastResolvedBySeed = new HashMap<>();
    private final AtomicInteger roundRobin = new AtomicInteger();
    /** True while a background refresh-and-probe cycle is in progress; later ticks are skipped. */
    private final AtomicBoolean cycleRunning = new AtomicBoolean();
    private final Disposable backgroundTask;
    private volatile Disposable currentCycle;

    private volatile List<URI> instances;

    @Autowired
    public BackendRegistry(@Value("${gateway.backend-uri}") String primaryBackendUri,
                           BackendProperties properties, Clock clock) {
        this(parseUris(properties.getUris().isEmpty() ? List.of(primaryBackendUri) : properties.getUris()),
                properties, clock, BackendRegistry::defaultDnsLookup, createWebClientProbe(properties), true);
    }

    /** A registry for another pool of instances, with the same refresh, probe and cooldown settings. */
    static BackendRegistry forUris(List<String> uris, BackendProperties properties, Clock clock) {
        return new BackendRegistry(parseUris(uris), properties, clock, BackendRegistry::defaultDnsLookup,
                createWebClientProbe(properties), true);
    }

    BackendRegistry(List<URI> seedUris, BackendProperties properties, Clock clock,
                    Function<String, List<InetAddress>> dnsLookup,
                    Function<URI, Mono<Boolean>> readinessProbe, boolean startBackgroundRefresh) {
        if (seedUris.isEmpty()) {
            throw new IllegalArgumentException("At least one backend URI is required");
        }
        this.seedUris = List.copyOf(seedUris);
        this.properties = properties;
        this.clock = clock;
        this.dnsLookup = dnsLookup;
        this.readinessProbe = readinessProbe;
        this.instances = resolveInstances();
        // Instances known at startup are routable before the first probe (and when probing is off).
        this.instances.forEach(uri -> states.putIfAbsent(uri, new InstanceState(true)));

        if (startBackgroundRefresh) {
            // The subscriber requests without bound and each tick only starts (or skips) a cycle without
            // waiting for it, so the interval never runs out of demand however long a cycle takes.
            this.backgroundTask = Flux.interval(properties.getRefreshInterval(), Schedulers.boundedElastic())
                    .subscribe(tick -> tick());
        }
        else {
            this.backgroundTask = null;
        }
    }

    /** Returns ordered candidate base URIs to try for one incoming request. */
    public List<URI> selectCandidates(boolean allowRetry) {
        List<URI> current = this.instances;
        if (current.isEmpty()) {
            return List.of();
        }
        Instant now = clock.instant();
        if (current.size() == 1) {
            URI sole = current.getFirst();
            InstanceState state = states.get(sole);
            if (state == null) {
                return current;
            }
            CandidateDecision decision = state.tryAcquire(now, properties.isCircuitBreakerEnabled(), true);
            return decision == CandidateDecision.CIRCUIT_BLOCKED ? List.of() : current;
        }
        int size = current.size();
        int start = Math.floorMod(roundRobin.getAndIncrement(), size);
        List<URI> available = new ArrayList<>(size);
        List<URI> rotatedAll = new ArrayList<>(size);
        boolean anyCircuitBlocked = false;
        for (int i = 0; i < size; i++) {
            URI candidate = current.get((start + i) % size);
            rotatedAll.add(candidate);
            InstanceState state = states.get(candidate);
            if (state == null) {
                available.add(candidate);
                continue;
            }
            // Only grant a HALF_OPEN probe as the very first candidate so it is always attempted immediately.
            boolean mayProbe = available.isEmpty();
            CandidateDecision decision = state.tryAcquire(now, properties.isCircuitBreakerEnabled(), mayProbe);
            if (decision == CandidateDecision.ALLOWED) {
                available.add(candidate);
            } else if (decision == CandidateDecision.CIRCUIT_BLOCKED) {
                anyCircuitBlocked = true;
            }
        }
        if (available.isEmpty()) {
            if (anyCircuitBlocked) {
                return List.of();
            }
            if (!allowRetry) {
                return List.of(rotatedAll.getFirst());
            }
            int limit = Math.min(rotatedAll.size(), properties.getMaxGetAttempts());
            return List.copyOf(rotatedAll.subList(0, limit));
        }
        if (!allowRetry) {
            return List.of(available.getFirst());
        }
        int limit = Math.min(available.size(), properties.getMaxGetAttempts());
        return List.copyOf(available.subList(0, limit));
    }

    /** Records a successful upstream exchange (response headers received), closing any HALF_OPEN probe. */
    public void recordSuccess(URI baseUri) {
        InstanceState state = states.get(baseUri);
        if (state != null) {
            state.onSuccess(baseUri);
        }
    }

    /** Marks a backend instance temporarily unhealthy after a transport-level failure and feeds its circuit breaker. */
    public void markUnhealthy(URI baseUri) {
        Instant now = clock.instant();
        InstanceState state = states.computeIfAbsent(baseUri, ignored -> new InstanceState(true));
        state.onTransportFailure(baseUri, now, properties);
    }

    /** Records an upstream timeout failure against the instance's circuit breaker without marking readiness down. */
    public void recordTimeoutFailure(URI baseUri) {
        Instant now = clock.instant();
        InstanceState state = states.computeIfAbsent(baseUri, ignored -> new InstanceState(true));
        state.onCircuitFailure(baseUri, now, properties);
    }

    /** Returns the current circuit state for an instance (CLOSED if unknown). */
    public CircuitState circuitState(URI baseUri) {
        InstanceState state = states.get(baseUri);
        return state == null ? CircuitState.CLOSED : state.circuitState;
    }

    /** Resets health, cooldown and circuit-breaker state for all instances (intended for test isolation). */
    public void resetStates() {
        states.values().forEach(InstanceState::reset);
    }

    /** Current resolved backend instances (snapshot). */
    public List<URI> instances() {
        return instances;
    }

    /** Count of resolved instances currently eligible for routing (readiness UP and not in cooldown). */
    public long healthyInstanceCount() {
        List<URI> current = this.instances;
        Instant now = clock.instant();
        long healthy = 0;
        for (URI uri : current) {
            InstanceState state = states.get(uri);
            if (state == null || state.isAvailable(now)) {
                healthy++;
            }
        }
        return healthy;
    }

    /** Refreshes the instance list from DNS (package-private for tests). */
    void refreshInstances() {
        List<URI> resolved = resolveInstances();
        Set<URI> activeSet = Set.copyOf(resolved);
        // An instance that appears after startup (for example a restarted replica's new IP, published by
        // DNS while its JVM is still booting) stays out of rotation until its first successful probe.
        // When no probe will run for this list, it is ready at once so it cannot be stuck unavailable.
        boolean readyBeforeProbe = !willProbe(resolved);
        resolved.forEach(uri -> states.putIfAbsent(uri, new InstanceState(readyBeforeProbe)));
        states.keySet().removeIf(uri -> !activeSet.contains(uri));
        this.instances = resolved;
    }

    /**
     * One background tick (package-private for tests): starts a refresh-and-probe cycle unless the
     * previous one is still running, in which case this tick is skipped rather than queued. Returns
     * without waiting for the cycle, so it never blocks the caller. A cycle that fails is logged and the
     * next tick starts a new one.
     *
     * @return {@code true} when this tick started a cycle, {@code false} when it was skipped
     */
    boolean tick() {
        if (!cycleRunning.compareAndSet(false, true)) {
            log.debug("Backend refresh tick skipped: previous refresh still running");
            return false;
        }
        try {
            currentCycle = refreshAndProbe()
                    .doFinally(signal -> cycleRunning.set(false))
                    .subscribe(null, ex -> log.warn("Backend refresh cycle failed: {}", ex.toString()));
        }
        catch (RuntimeException ex) {
            cycleRunning.set(false);
            log.warn("Backend refresh cycle could not start: {}", ex.toString());
        }
        return true;
    }

    /**
     * One refresh-and-probe cycle: refresh the instance list from DNS, then probe the list that refresh
     * produced (package-private for tests). The probe is deferred so it reads {@link #instances} after
     * the refresh, not when this chain is assembled.
     */
    Mono<Void> refreshAndProbe() {
        return Mono.fromRunnable(this::refreshInstances)
                .subscribeOn(Schedulers.boundedElastic())
                .then(Mono.defer(this::probeAllIfMultiInstance));
    }

    private boolean willProbe(List<URI> list) {
        return properties.isHealthCheckEnabled() && list.size() > 1;
    }

    /**
     * Probes readiness on all current instances when more than one instance is configured. Each probe
     * is cut off after {@code health-check-timeout} (the same limit the WebClient probe applies itself)
     * and counts as unready, so one hung probe cannot hold the cycle, and with it every later tick.
     */
    Mono<Void> probeAllIfMultiInstance() {
        List<URI> current = this.instances;
        if (!willProbe(current)) {
            return Mono.empty();
        }
        return Flux.fromIterable(current)
                .flatMap(uri -> readinessProbe.apply(uri)
                        .timeout(properties.getHealthCheckTimeout())
                        .onErrorReturn(Boolean.FALSE)
                        .doOnNext(up -> updateProbeState(uri, up)))
                .then();
    }

    private void updateProbeState(URI uri, boolean up) {
        InstanceState state = states.computeIfAbsent(uri, ignored -> new InstanceState(true));
        boolean wasUp = state.probeHealthy;
        state.probeHealthy = up;
        if (up) {
            state.cooldownUntil = Instant.MIN;
            if (!wasUp) {
                log.info("Backend instance ready again: {}", uri);
            }
        }
        else if (wasUp) {
            log.warn("Backend instance marked unready by health check: {}", uri);
        }
    }

    /**
     * Resolves every hostname seed to one URI per address, also when DNS returns a single address: the
     * hostname itself is never routed to once it has resolved, because the routing HTTP client would
     * resolve it again through its own DNS cache, which keeps an answer for the record's TTL (600 s in
     * Docker) and can still point at a replica that has since exited. When a lookup fails or returns no
     * address, the seed keeps its last resolved addresses; the hostname is used only until the first
     * successful lookup. Called only from the constructor and from refresh cycles, which {@link #tick()}
     * runs one at a time.
     */
    private List<URI> resolveInstances() {
        LinkedHashSet<URI> resolved = new LinkedHashSet<>();
        for (URI seed : seedUris) {
            String host = seed.getHost();
            if (host == null || "localhost".equalsIgnoreCase(host) || isIpLiteral(host)) {
                resolved.add(seed);
                continue;
            }
            List<InetAddress> addresses = dnsLookup.apply(host);
            List<InetAddress> ipv4 = addresses.stream().filter(Inet4Address.class::isInstance).toList();
            List<InetAddress> chosen = ipv4.isEmpty() ? addresses : ipv4;
            if (chosen.isEmpty()) {
                resolved.addAll(lastResolvedBySeed.getOrDefault(seed, List.of(seed)));
                continue;
            }
            List<URI> forSeed = chosen.stream().map(address -> withHost(seed, address.getHostAddress())).toList();
            lastResolvedBySeed.put(seed, forSeed);
            resolved.addAll(forSeed);
        }
        return List.copyOf(resolved);
    }

    private static List<URI> parseUris(List<String> rawUris) {
        List<URI> parsed = new ArrayList<>(rawUris.size());
        for (String raw : rawUris) {
            if (raw == null || raw.isBlank()) {
                throw new IllegalArgumentException("Backend URI must not be blank");
            }
            URI uri = URI.create(raw.strip());
            if ((!"http".equalsIgnoreCase(uri.getScheme()) && !"https".equalsIgnoreCase(uri.getScheme()))
                    || uri.getHost() == null || uri.getHost().isBlank()) {
                throw new IllegalArgumentException("Invalid backend URI: " + raw);
            }
            parsed.add(uri);
        }
        return parsed;
    }

    private static List<InetAddress> defaultDnsLookup(String host) {
        try {
            return Arrays.asList(InetAddress.getAllByName(host));
        }
        catch (UnknownHostException ex) {
            return List.of();
        }
    }

    private static Function<URI, Mono<Boolean>> createWebClientProbe(BackendProperties properties) {
        int timeoutMs = (int) Math.min(properties.getHealthCheckTimeout().toMillis(), Integer.MAX_VALUE);
        HttpClient client = HttpClient.create()
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, Math.max(100, timeoutMs))
                .responseTimeout(properties.getHealthCheckTimeout());
        WebClient webClient = WebClient.builder()
                .clientConnector(new ReactorClientHttpConnector(client))
                .build();
        return baseUri -> webClient.get()
                .uri(baseUri.resolve(READINESS_PATH))
                .exchangeToMono(response -> response.releaseBody()
                        .thenReturn(response.statusCode().is2xxSuccessful()))
                .timeout(properties.getHealthCheckTimeout())
                .onErrorReturn(Boolean.FALSE);
    }

    private static boolean isIpLiteral(String host) {
        String unwrapped = host.startsWith("[") && host.endsWith("]")
                ? host.substring(1, host.length() - 1)
                : host;
        return NetUtil.isValidIpV4Address(unwrapped) || NetUtil.isValidIpV6Address(unwrapped);
    }

    private static URI withHost(URI seed, String hostAddress) {
        String formattedHost = hostAddress.contains(":") ? "[" + hostAddress + "]" : hostAddress;
        try {
            return new URI(seed.getScheme(), seed.getUserInfo(), formattedHost, seed.getPort(),
                    seed.getPath(), seed.getQuery(), seed.getFragment());
        }
        catch (URISyntaxException ex) {
            throw new IllegalStateException("Cannot build backend URI for host " + hostAddress, ex);
        }
    }

    @Override
    public void destroy() {
        if (backgroundTask != null) {
            backgroundTask.dispose();
        }
        Disposable cycle = currentCycle;
        if (cycle != null) {
            cycle.dispose();
        }
    }

    private static final class InstanceState {
        volatile boolean probeHealthy;
        volatile Instant cooldownUntil = Instant.MIN;
        volatile CircuitState circuitState = CircuitState.CLOSED;
        int consecutiveFailures;
        Instant circuitOpenUntil = Instant.MIN;
        boolean halfOpenProbeInFlight;

        InstanceState(boolean probeHealthy) {
            this.probeHealthy = probeHealthy;
        }

        synchronized boolean isAvailable(Instant now) {
            if (!probeHealthy || now.isBefore(cooldownUntil)) {
                return false;
            }
            return circuitState == CircuitState.CLOSED
                    || (circuitState == CircuitState.OPEN && !now.isBefore(circuitOpenUntil));
        }

        synchronized CandidateDecision tryAcquire(Instant now, boolean cbEnabled, boolean mayProbe) {
            if (cbEnabled) {
                if (circuitState == CircuitState.OPEN) {
                    if (probeHealthy && !now.isBefore(cooldownUntil) && !now.isBefore(circuitOpenUntil)
                            && !halfOpenProbeInFlight && mayProbe) {
                        circuitState = CircuitState.HALF_OPEN;
                        halfOpenProbeInFlight = true;
                        return CandidateDecision.ALLOWED;
                    }
                    return CandidateDecision.CIRCUIT_BLOCKED;
                }
                if (circuitState == CircuitState.HALF_OPEN) {
                    if (probeHealthy && !now.isBefore(cooldownUntil) && !halfOpenProbeInFlight && mayProbe) {
                        halfOpenProbeInFlight = true;
                        return CandidateDecision.ALLOWED;
                    }
                    return CandidateDecision.CIRCUIT_BLOCKED;
                }
            }
            if (!probeHealthy || now.isBefore(cooldownUntil)) {
                return CandidateDecision.UNAVAILABLE;
            }
            return CandidateDecision.ALLOWED;
        }

        synchronized void onSuccess(URI uri) {
            boolean wasHalfOpen = circuitState == CircuitState.HALF_OPEN;
            circuitState = CircuitState.CLOSED;
            consecutiveFailures = 0;
            halfOpenProbeInFlight = false;
            cooldownUntil = Instant.MIN;
            if (wasHalfOpen) {
                log.info("Gateway upstream circuit CLOSED after probe succeeded: {}", uri);
            }
        }

        synchronized void onTransportFailure(URI uri, Instant now, BackendProperties properties) {
            cooldownUntil = now.plus(properties.getUnhealthyCooldown());
            onCircuitFailure(uri, now, properties);
        }

        synchronized void onCircuitFailure(URI uri, Instant now, BackendProperties properties) {
            if (!properties.isCircuitBreakerEnabled()) {
                return;
            }
            if (circuitState == CircuitState.HALF_OPEN) {
                circuitState = CircuitState.OPEN;
                circuitOpenUntil = now.plus(properties.getCircuitOpenDuration());
                halfOpenProbeInFlight = false;
                consecutiveFailures = 0;
                log.warn("Gateway upstream circuit re-OPENED after probe failure: {}", uri);
                return;
            }
            if (circuitState == CircuitState.CLOSED) {
                consecutiveFailures++;
                if (consecutiveFailures >= properties.getCircuitFailureThreshold()) {
                    circuitState = CircuitState.OPEN;
                    circuitOpenUntil = now.plus(properties.getCircuitOpenDuration());
                    consecutiveFailures = 0;
                    log.warn("Gateway upstream circuit OPENED after {} consecutive failures: {}",
                            properties.getCircuitFailureThreshold(), uri);
                }
            }
        }

        synchronized void reset() {
            probeHealthy = true;
            cooldownUntil = Instant.MIN;
            circuitState = CircuitState.CLOSED;
            consecutiveFailures = 0;
            circuitOpenUntil = Instant.MIN;
            halfOpenProbeInFlight = false;
        }
    }
}
