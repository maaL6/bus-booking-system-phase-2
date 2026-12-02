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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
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
 * <p>Instances come from {@code gateway.backend.uris} when set, or from {@code gateway.backend-uri}
 * with multi-A-record DNS expansion (for example Docker Compose's {@code backend} service name when
 * scaled to multiple replicas). When more than one instance exists and health checking is enabled,
 * each instance's {@code /actuator/health/readiness} endpoint is probed periodically so shutting-down
 * or unready replicas are skipped before any request fails.
 */
@Component
public class BackendRegistry implements DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(BackendRegistry.class);
    private static final String READINESS_PATH = "/actuator/health/readiness";

    private final List<URI> seedUris;
    private final BackendProperties properties;
    private final Clock clock;
    private final Function<String, List<InetAddress>> dnsLookup;
    private final Function<URI, Mono<Boolean>> readinessProbe;
    private final ConcurrentHashMap<URI, InstanceState> states = new ConcurrentHashMap<>();
    private final AtomicInteger roundRobin = new AtomicInteger();
    private final Disposable backgroundTask;

    private volatile List<URI> instances;

    @Autowired
    public BackendRegistry(@Value("${gateway.backend-uri}") String primaryBackendUri,
                           BackendProperties properties, Clock clock) {
        this(parseConfiguredUris(primaryBackendUri, properties), properties, clock,
                BackendRegistry::defaultDnsLookup, createWebClientProbe(properties), true);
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
        this.instances.forEach(uri -> states.putIfAbsent(uri, new InstanceState()));

        if (startBackgroundRefresh) {
            this.backgroundTask = Flux.interval(properties.getRefreshInterval(), Schedulers.boundedElastic())
                    .flatMap(tick -> Mono.fromRunnable(this::refreshInstances)
                            .subscribeOn(Schedulers.boundedElastic())
                            .then(probeAllIfMultiInstance()))
                    .onErrorContinue((ex, ignored) -> log.debug("Backend refresh tick failed: {}", ex.getMessage()))
                    .subscribe();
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
        if (current.size() == 1) {
            return current;
        }
        int size = current.size();
        int start = Math.floorMod(roundRobin.getAndIncrement(), size);
        Instant now = clock.instant();
        List<URI> available = new ArrayList<>(size);
        List<URI> rotatedAll = new ArrayList<>(size);
        for (int i = 0; i < size; i++) {
            URI candidate = current.get((start + i) % size);
            rotatedAll.add(candidate);
            InstanceState state = states.get(candidate);
            if (state == null || state.isAvailable(now)) {
                available.add(candidate);
            }
        }
        List<URI> ordered = available.isEmpty() ? rotatedAll : available;
        if (!allowRetry) {
            return List.of(ordered.getFirst());
        }
        int limit = Math.min(ordered.size(), properties.getMaxGetAttempts());
        return List.copyOf(ordered.subList(0, limit));
    }

    /** Marks a backend instance temporarily unhealthy after a transport-level failure. */
    public void markUnhealthy(URI baseUri) {
        InstanceState state = states.computeIfAbsent(baseUri, ignored -> new InstanceState());
        state.cooldownUntil = clock.instant().plus(properties.getUnhealthyCooldown());
    }

    /** Resets health and cooldown state for all instances (intended for test isolation). */
    public void resetStates() {
        states.values().forEach(state -> {
            state.probeHealthy = true;
            state.cooldownUntil = Instant.MIN;
        });
    }

    /** Current resolved backend instances (snapshot). */
    public List<URI> instances() {
        return instances;
    }

    /** Refreshes the instance list from DNS (package-private for tests). */
    void refreshInstances() {
        List<URI> resolved = resolveInstances();
        Set<URI> activeSet = Set.copyOf(resolved);
        resolved.forEach(uri -> states.putIfAbsent(uri, new InstanceState()));
        states.keySet().removeIf(uri -> !activeSet.contains(uri));
        this.instances = resolved;
    }

    /** Probes readiness on all current instances when more than one instance is configured. */
    Mono<Void> probeAllIfMultiInstance() {
        List<URI> current = this.instances;
        if (!properties.isHealthCheckEnabled() || current.size() <= 1) {
            return Mono.empty();
        }
        return Flux.fromIterable(current)
                .flatMap(uri -> readinessProbe.apply(uri)
                        .onErrorReturn(Boolean.FALSE)
                        .doOnNext(up -> updateProbeState(uri, up)))
                .then();
    }

    private void updateProbeState(URI uri, boolean up) {
        InstanceState state = states.computeIfAbsent(uri, ignored -> new InstanceState());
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
            if (chosen.size() <= 1) {
                resolved.add(seed);
                continue;
            }
            for (InetAddress address : chosen) {
                resolved.add(withHost(seed, address.getHostAddress()));
            }
        }
        return List.copyOf(resolved);
    }

    private static List<URI> parseConfiguredUris(String primaryBackendUri, BackendProperties properties) {
        List<String> rawUris = properties.getUris().isEmpty() ? List.of(primaryBackendUri) : properties.getUris();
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
    }

    private static final class InstanceState {
        volatile boolean probeHealthy = true;
        volatile Instant cooldownUntil = Instant.MIN;

        boolean isAvailable(Instant now) {
            return probeHealthy && !now.isBefore(cooldownUntil);
        }
    }
}
