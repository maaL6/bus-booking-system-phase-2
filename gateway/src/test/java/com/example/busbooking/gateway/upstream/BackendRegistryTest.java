package com.example.busbooking.gateway.upstream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

class BackendRegistryTest {

    @Test
    void expandsMultiIpServiceHostnameAndUpdatesWhenDnsChanges() throws Exception {
        BackendProperties properties = new BackendProperties();
        AtomicReference<List<InetAddress>> dns = new AtomicReference<>(List.of(
                InetAddress.getByName("172.28.10.2"),
                InetAddress.getByName("172.28.10.3")));
        BackendRegistry registry = new BackendRegistry(
                List.of(URI.create("http://backend:8085")),
                properties,
                Clock.fixed(Instant.parse("2026-12-02T00:00:00Z"), ZoneOffset.UTC),
                host -> dns.get(),
                uri -> Mono.just(true),
                false);

        assertThat(registry.instances()).containsExactly(
                URI.create("http://172.28.10.2:8085"),
                URI.create("http://172.28.10.3:8085"));

        dns.set(List.of(
                InetAddress.getByName("172.28.10.3"),
                InetAddress.getByName("172.28.10.4")));
        registry.refreshInstances();

        assertThat(registry.instances()).containsExactly(
                URI.create("http://172.28.10.3:8085"),
                URI.create("http://172.28.10.4:8085"));
    }

    @Test
    void doesNotExpandLocalhostOrIpLiterals() {
        BackendProperties properties = new BackendProperties();
        BackendRegistry registry = new BackendRegistry(
                List.of(URI.create("http://localhost:8085"), URI.create("http://127.0.0.1:8086")),
                properties,
                Clock.systemUTC(),
                host -> {
                    throw new AssertionError("DNS must not be queried for localhost/IP literal: " + host);
                },
                uri -> Mono.just(true),
                false);

        assertThat(registry.instances()).containsExactly(
                URI.create("http://localhost:8085"),
                URI.create("http://127.0.0.1:8086"));
    }

    @Test
    void roundRobinsHealthyInstancesAndRespectsCooldownAndReadinessProbes() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-02T00:00:00Z"));
        BackendProperties properties = new BackendProperties();
        properties.setUnhealthyCooldown(Duration.ofSeconds(5));
        URI b1 = URI.create("http://127.0.0.1:8085");
        URI b2 = URI.create("http://127.0.0.1:8086");
        Map<URI, Boolean> readiness = new ConcurrentHashMap<>(Map.of(b1, true, b2, true));

        BackendRegistry registry = new BackendRegistry(
                List.of(b1, b2),
                properties,
                clock,
                host -> List.of(),
                uri -> Mono.just(readiness.getOrDefault(uri, false)),
                false);

        assertThat(registry.selectCandidates(true)).containsExactly(b1, b2);
        assertThat(registry.selectCandidates(true)).containsExactly(b2, b1);
        assertThat(registry.selectCandidates(false)).hasSize(1);

        // Passive transport failure puts b1 in cooldown for 5 s.
        registry.markUnhealthy(b1);
        assertThat(registry.selectCandidates(true)).containsExactly(b2);
        assertThat(registry.selectCandidates(false)).containsExactly(b2);

        // After cooldown expires, b1 is eligible again.
        clock.advance(Duration.ofSeconds(6));
        assertThat(registry.selectCandidates(true)).hasSize(2);

        // Active readiness probe marks b2 down until it recovers.
        readiness.put(b2, false);
        registry.probeAllIfMultiInstance().block();
        assertThat(registry.selectCandidates(true)).containsExactly(b1);

        readiness.put(b2, true);
        registry.probeAllIfMultiInstance().block();
        assertThat(registry.selectCandidates(true)).hasSize(2);
    }

    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-02T00:00:00Z"), ZoneOffset.UTC);
    private static final URI IP2 = URI.create("http://172.28.10.2:8085");
    private static final URI IP3 = URI.create("http://172.28.10.3:8085");
    private static final URI IP4 = URI.create("http://172.28.10.4:8085");

    private static List<InetAddress> addresses(String... ips) {
        return Arrays.stream(ips).map(ip -> {
            try {
                return InetAddress.getByName(ip);
            }
            catch (UnknownHostException ex) {
                throw new IllegalArgumentException(ex);
            }
        }).toList();
    }

    /** Collects every candidate any of a full round-robin cycle of selections can return. */
    private static Set<URI> selectableOverOneCycle(BackendRegistry registry) {
        Set<URI> seen = new HashSet<>();
        for (int i = 0; i < registry.instances().size(); i++) {
            seen.addAll(registry.selectCandidates(true));
            seen.addAll(registry.selectCandidates(false));
        }
        return seen;
    }

    @Test
    void newlyDiscoveredInstanceIsNotSelectedBeforeItsFirstSuccessfulProbe() {
        AtomicReference<List<InetAddress>> dns = new AtomicReference<>(addresses("172.28.10.2", "172.28.10.3"));
        Map<URI, Boolean> readiness = new ConcurrentHashMap<>(Map.of(IP2, true, IP3, true));
        BackendRegistry registry = new BackendRegistry(List.of(URI.create("http://backend:8085")),
                new BackendProperties(), FIXED_CLOCK, host -> dns.get(),
                uri -> Mono.just(readiness.getOrDefault(uri, false)), false);

        // A replica restarts with a new IP: DNS publishes it while its JVM is still booting.
        dns.set(addresses("172.28.10.2", "172.28.10.3", "172.28.10.4"));
        registry.refreshInstances();

        assertThat(registry.instances()).containsExactly(IP2, IP3, IP4);
        assertThat(selectableOverOneCycle(registry)).containsExactlyInAnyOrder(IP2, IP3);

        // A failed probe keeps it out.
        registry.probeAllIfMultiInstance().block();
        assertThat(selectableOverOneCycle(registry)).containsExactlyInAnyOrder(IP2, IP3);
    }

    @Test
    void newlyDiscoveredInstanceIsSelectedAfterOneSuccessfulProbe() {
        AtomicReference<List<InetAddress>> dns = new AtomicReference<>(addresses("172.28.10.2", "172.28.10.3"));
        BackendRegistry registry = new BackendRegistry(List.of(URI.create("http://backend:8085")),
                new BackendProperties(), FIXED_CLOCK, host -> dns.get(), uri -> Mono.just(true), false);

        dns.set(addresses("172.28.10.2", "172.28.10.3", "172.28.10.4"));
        registry.refreshInstances();
        registry.probeAllIfMultiInstance().block();

        assertThat(selectableOverOneCycle(registry)).containsExactlyInAnyOrder(IP2, IP3, IP4);
    }

    @Test
    void newlyDiscoveredInstanceIsSelectedImmediatelyWhenHealthChecksAreDisabled() {
        BackendProperties properties = new BackendProperties();
        properties.setHealthCheckEnabled(false);
        AtomicReference<List<InetAddress>> dns = new AtomicReference<>(addresses("172.28.10.2", "172.28.10.3"));
        BackendRegistry registry = new BackendRegistry(List.of(URI.create("http://backend:8085")),
                properties, FIXED_CLOCK, host -> dns.get(),
                uri -> {
                    throw new AssertionError("no probe may run when health checks are disabled: " + uri);
                }, false);

        dns.set(addresses("172.28.10.2", "172.28.10.3", "172.28.10.4"));
        registry.refreshAndProbe().block();

        assertThat(selectableOverOneCycle(registry)).containsExactlyInAnyOrder(IP2, IP3, IP4);
    }

    @Test
    void whenEveryInstanceIsNewAndUnprobedAllAreStillTried() {
        // From one instance (the hostname itself, DNS having failed at startup) to two new IPs: none
        // probed yet, so the "all unavailable -> try them anyway" fallback applies rather than routing nowhere.
        AtomicReference<List<InetAddress>> dns = new AtomicReference<>(List.of());
        BackendRegistry registry = new BackendRegistry(List.of(URI.create("http://backend:8085")),
                new BackendProperties(), FIXED_CLOCK, host -> dns.get(), uri -> Mono.just(false), false);
        assertThat(registry.selectCandidates(true)).containsExactly(URI.create("http://backend:8085"));

        dns.set(addresses("172.28.10.2", "172.28.10.3"));
        registry.refreshInstances();

        assertThat(registry.selectCandidates(true)).containsExactlyInAnyOrder(IP2, IP3);
    }

    @Test
    void backgroundTickProbesTheListProducedByItsOwnRefresh() {
        AtomicReference<List<InetAddress>> dns = new AtomicReference<>(addresses("172.28.10.2"));
        List<URI> probed = new CopyOnWriteArrayList<>();
        BackendRegistry registry = new BackendRegistry(List.of(URI.create("http://backend:8085")),
                new BackendProperties(), FIXED_CLOCK, host -> dns.get(),
                uri -> {
                    probed.add(uri);
                    return Mono.just(true);
                }, false);

        // Single instance -> two instances: the same tick must probe both new IPs.
        dns.set(addresses("172.28.10.2", "172.28.10.3"));
        registry.refreshAndProbe().block();

        assertThat(probed).containsExactlyInAnyOrder(IP2, IP3);
        assertThat(selectableOverOneCycle(registry)).containsExactlyInAnyOrder(IP2, IP3);

        // One IP replaced by another: the tick probes the new list, not the previous one.
        probed.clear();
        dns.set(addresses("172.28.10.3", "172.28.10.4"));
        registry.refreshAndProbe().block();

        assertThat(probed).containsExactlyInAnyOrder(IP3, IP4);
        assertThat(selectableOverOneCycle(registry)).containsExactlyInAnyOrder(IP3, IP4);
    }

    @Test
    void whenDnsShrinksToOneAddressThatAddressIsRoutedNotTheHostname() {
        // One of two replicas has exited and Docker removed its record. Routing to the hostname would
        // hand resolution to the HTTP client's own DNS cache (TTL 600 s in Docker), which can still
        // hold only the address that just went away: every request then times out on connect.
        AtomicReference<List<InetAddress>> dns = new AtomicReference<>(addresses("172.28.10.2", "172.28.10.3"));
        BackendRegistry registry = new BackendRegistry(List.of(URI.create("http://backend:8085")),
                new BackendProperties(), FIXED_CLOCK, host -> dns.get(), uri -> Mono.just(true), false);

        dns.set(addresses("172.28.10.3"));
        registry.refreshAndProbe().block();

        assertThat(registry.instances()).containsExactly(IP3);
        assertThat(registry.selectCandidates(false)).containsExactly(IP3);
        assertThat(registry.selectCandidates(true)).containsExactly(IP3);
    }

    @Test
    void singleAddressHostnameIsRoutedByAddressAndAvailableBeforeAnyProbe() {
        BackendRegistry registry = new BackendRegistry(List.of(URI.create("http://backend:8085")),
                new BackendProperties(), FIXED_CLOCK, host -> addresses("172.28.10.2"),
                uri -> {
                    throw new AssertionError("a single instance is never probed: " + uri);
                }, false);

        assertThat(registry.instances()).containsExactly(IP2);
        assertThat(registry.selectCandidates(false)).containsExactly(IP2);

        registry.refreshAndProbe().block();
        assertThat(registry.selectCandidates(false)).containsExactly(IP2);
    }

    @Test
    void transientDnsFailureKeepsTheLastKnownInstancesAndTheirHealth() {
        AtomicReference<List<InetAddress>> dns = new AtomicReference<>(addresses("172.28.10.2", "172.28.10.3"));
        List<URI> probed = new CopyOnWriteArrayList<>();
        BackendRegistry registry = new BackendRegistry(List.of(URI.create("http://backend:8085")),
                new BackendProperties(), FIXED_CLOCK, host -> dns.get(),
                uri -> {
                    probed.add(uri);
                    return Mono.just(true);
                }, false);
        registry.refreshAndProbe().block();

        // The lookup fails (UnknownHostException yields an empty list): keep routing to the known IPs,
        // which stay in service without waiting for a new probe.
        dns.set(List.of());
        probed.clear();
        registry.refreshInstances();

        assertThat(registry.instances()).containsExactly(IP2, IP3);
        assertThat(selectableOverOneCycle(registry)).containsExactlyInAnyOrder(IP2, IP3);

        registry.probeAllIfMultiInstance().block();
        assertThat(probed).containsExactlyInAnyOrder(IP2, IP3);

        // DNS answers again: the answer replaces the kept list.
        dns.set(addresses("172.28.10.3"));
        registry.refreshInstances();
        assertThat(registry.instances()).containsExactly(IP3);
    }

    @Test
    void transientDnsFailureKeepsASingleKnownAddress() {
        AtomicReference<List<InetAddress>> dns = new AtomicReference<>(addresses("172.28.10.2"));
        BackendRegistry registry = new BackendRegistry(List.of(URI.create("http://backend:8085")),
                new BackendProperties(), FIXED_CLOCK, host -> dns.get(), uri -> Mono.just(true), false);

        dns.set(List.of());
        registry.refreshInstances();

        assertThat(registry.instances()).containsExactly(IP2);
        assertThat(registry.selectCandidates(false)).containsExactly(IP2);
    }

    @Test
    void dnsFailureBeforeAnySuccessfulLookupFallsBackToTheHostname() {
        AtomicReference<List<InetAddress>> dns = new AtomicReference<>(List.of());
        BackendRegistry registry = new BackendRegistry(List.of(URI.create("http://backend:8085")),
                new BackendProperties(), FIXED_CLOCK, host -> dns.get(), uri -> Mono.just(true), false);

        assertThat(registry.instances()).containsExactly(URI.create("http://backend:8085"));
        assertThat(registry.selectCandidates(false)).containsExactly(URI.create("http://backend:8085"));

        dns.set(addresses("172.28.10.2"));
        registry.refreshInstances();
        assertThat(registry.instances()).containsExactly(IP2);
    }

    @Test
    void keepsLastKnownAddressesPerSeed() {
        // Two configured hostnames: one failing lookup must not drop or replace the other's addresses.
        AtomicReference<List<InetAddress>> dnsA = new AtomicReference<>(addresses("172.28.10.2"));
        AtomicReference<List<InetAddress>> dnsB = new AtomicReference<>(addresses("172.28.10.3"));
        BackendRegistry registry = new BackendRegistry(
                List.of(URI.create("http://backend-a:8085"), URI.create("http://backend-b:8085")),
                new BackendProperties(), FIXED_CLOCK,
                host -> "backend-a".equals(host) ? dnsA.get() : dnsB.get(), uri -> Mono.just(true), false);

        dnsA.set(List.of());
        dnsB.set(addresses("172.28.10.4"));
        registry.refreshInstances();

        assertThat(registry.instances()).containsExactly(IP2, IP4);
    }

    /** A DNS lookup that, once {@link #block()} is called, waits for {@link #release()} on every call. */
    private static final class BlockingDns implements Function<String, List<InetAddress>> {
        final AtomicReference<List<InetAddress>> answer;
        final AtomicInteger lookups = new AtomicInteger();
        final AtomicBoolean blocking = new AtomicBoolean();
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch released = new CountDownLatch(1);

        BlockingDns(List<InetAddress> initial) {
            this.answer = new AtomicReference<>(initial);
        }

        void block() {
            blocking.set(true);
        }

        void release() {
            blocking.set(false);
            released.countDown();
        }

        @Override
        public List<InetAddress> apply(String host) {
            lookups.incrementAndGet();
            if (blocking.get()) {
                entered.countDown();
                try {
                    released.await();
                }
                catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    return List.of();
                }
            }
            return answer.get();
        }
    }

    /** Threads currently inside a refresh: running the DNS lookup or waiting to run it. */
    private static long threadsInsideRefresh() {
        return Thread.getAllStackTraces().values().stream()
                .filter(stack -> Arrays.stream(stack).anyMatch(frame ->
                        BackendRegistry.class.getName().equals(frame.getClassName())
                                && "refreshInstances".equals(frame.getMethodName())))
                .count();
    }

    @Test
    void backgroundRefreshSurvivesDnsLookupsSlowerThanTheRefreshInterval() throws Exception {
        // DNS server not answering: each lookup blocks far longer than the refresh interval. Ticks must
        // not queue up behind the slow lookup (each queued one holds a boundedElastic thread, and once
        // flatMap's 256 slots are taken Flux.interval terminates with an overflow error), and refreshing
        // must carry on once DNS answers again.
        BackendProperties properties = new BackendProperties();
        properties.setRefreshInterval(Duration.ofMillis(1));
        BlockingDns dns = new BlockingDns(addresses("172.28.10.2"));
        BackendRegistry registry = new BackendRegistry(List.of(URI.create("http://backend:8085")),
                properties, FIXED_CLOCK, dns, uri -> Mono.just(true), true);
        try {
            dns.block();
            assertThat(dns.entered.await(5, TimeUnit.SECONDS)).isTrue();
            // Several hundred ticks fire while the lookup is stuck (no condition to wait for here:
            // the defect is what happens during this window).
            Thread.sleep(600);

            assertThat(threadsInsideRefresh()).as("refreshes running or queued behind the slow lookup")
                    .isLessThanOrEqualTo(1);

            dns.answer.set(addresses("172.28.10.3", "172.28.10.4"));
            dns.release();
            await().atMost(Duration.ofSeconds(5))
                    .untilAsserted(() -> assertThat(registry.instances()).containsExactly(IP3, IP4));

            // Refreshing still runs on later ticks.
            dns.answer.set(addresses("172.28.10.2"));
            await().atMost(Duration.ofSeconds(5))
                    .untilAsserted(() -> assertThat(registry.instances()).containsExactly(IP2));
        }
        finally {
            dns.release();
            registry.destroy();
        }
    }

    @Test
    void tickIsSkippedWhileACycleIsRunningAndRunsAgainOnceItEnds() throws Exception {
        BlockingDns dns = new BlockingDns(addresses("172.28.10.2"));
        BackendRegistry registry = new BackendRegistry(List.of(URI.create("http://backend:8085")),
                new BackendProperties(), FIXED_CLOCK, dns, uri -> Mono.just(true), false);
        int startupLookups = dns.lookups.get();
        try {
            dns.block();
            assertThat(registry.tick()).isTrue();
            assertThat(dns.entered.await(5, TimeUnit.SECONDS)).isTrue();

            for (int i = 0; i < 300; i++) {
                assertThat(registry.tick()).as("tick %d while the lookup is stuck", i).isFalse();
            }
            assertThat(dns.lookups.get()).isEqualTo(startupLookups + 1);

            dns.answer.set(addresses("172.28.10.3", "172.28.10.4"));
            dns.release();
            await().atMost(Duration.ofSeconds(5))
                    .untilAsserted(() -> assertThat(registry.instances()).containsExactly(IP3, IP4));

            // The slow cycle has ended: the next tick starts a new one.
            dns.answer.set(addresses("172.28.10.2"));
            await().atMost(Duration.ofSeconds(5)).until(registry::tick);
            await().atMost(Duration.ofSeconds(5))
                    .untilAsserted(() -> assertThat(registry.instances()).containsExactly(IP2));
            assertThat(dns.lookups.get()).isEqualTo(startupLookups + 2);
        }
        finally {
            dns.release();
            registry.destroy();
        }
    }

    @Test
    void aFailedCycleDoesNotStopLaterCycles() {
        AtomicReference<List<InetAddress>> dns = new AtomicReference<>(addresses("172.28.10.2"));
        AtomicBoolean failNext = new AtomicBoolean();
        BackendRegistry registry = new BackendRegistry(List.of(URI.create("http://backend:8085")),
                new BackendProperties(), FIXED_CLOCK,
                host -> {
                    if (failNext.getAndSet(false)) {
                        throw new IllegalStateException("resolver blew up");
                    }
                    return dns.get();
                },
                uri -> Mono.just(true), false);

        failNext.set(true);
        assertThat(registry.tick()).isTrue();
        await().atMost(Duration.ofSeconds(5)).until(() -> !failNext.get());

        dns.set(addresses("172.28.10.3", "172.28.10.4"));
        await().atMost(Duration.ofSeconds(5)).until(registry::tick);
        await().atMost(Duration.ofSeconds(5))
                .untilAsserted(() -> assertThat(registry.instances()).containsExactly(IP3, IP4));
        registry.destroy();
    }

    @Test
    void aHungProbeIsCutOffSoLaterCyclesStillRun() {
        BackendProperties properties = new BackendProperties();
        properties.setHealthCheckTimeout(Duration.ofMillis(100));
        AtomicReference<List<InetAddress>> dns = new AtomicReference<>(addresses("172.28.10.2", "172.28.10.3"));
        BackendRegistry registry = new BackendRegistry(List.of(URI.create("http://backend:8085")),
                properties, FIXED_CLOCK, host -> dns.get(),
                uri -> IP3.equals(uri) ? Mono.never() : Mono.just(true), false);

        assertThat(registry.tick()).isTrue();
        // The hung probe counts as unready once the health-check timeout passes, which ends the cycle.
        await().atMost(Duration.ofSeconds(5))
                .untilAsserted(() -> assertThat(selectableOverOneCycle(registry)).containsExactly(IP2));

        dns.set(addresses("172.28.10.2", "172.28.10.4"));
        await().atMost(Duration.ofSeconds(5)).until(registry::tick);
        await().atMost(Duration.ofSeconds(5))
                .untilAsserted(() -> assertThat(registry.instances()).containsExactly(IP2, IP4));
        registry.destroy();
    }

    @Test
    void destroyStopsBackgroundRefresh() throws Exception {
        BackendProperties properties = new BackendProperties();
        properties.setRefreshInterval(Duration.ofMillis(1));
        AtomicInteger lookups = new AtomicInteger();
        BackendRegistry registry = new BackendRegistry(List.of(URI.create("http://backend:8085")),
                properties, FIXED_CLOCK,
                host -> {
                    lookups.incrementAndGet();
                    return addresses("172.28.10.2");
                },
                uri -> Mono.just(true), true);
        await().atMost(Duration.ofSeconds(5)).until(() -> lookups.get() > 3);

        registry.destroy();
        Thread.sleep(50);
        int afterDestroy = lookups.get();
        Thread.sleep(100);

        assertThat(lookups.get()).isEqualTo(afterDestroy);
    }

    @Test
    void circuitBreakerTripsOpenAfterThresholdLimitsHalfOpenToOneProbeAndClosesOnSuccess() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-02T00:00:00Z"));
        BackendProperties properties = new BackendProperties();
        properties.setUnhealthyCooldown(Duration.ZERO);
        properties.setCircuitFailureThreshold(3);
        properties.setCircuitOpenDuration(Duration.ofSeconds(10));
        URI b1 = URI.create("http://127.0.0.1:8085");

        BackendRegistry registry = new BackendRegistry(
                List.of(b1), properties, clock, host -> List.of(), uri -> Mono.just(true), false);

        assertThat(registry.circuitState(b1)).isEqualTo(BackendRegistry.CircuitState.CLOSED);
        assertThat(registry.selectCandidates(true)).containsExactly(b1);

        registry.recordTimeoutFailure(b1);
        registry.recordTimeoutFailure(b1);
        assertThat(registry.circuitState(b1)).isEqualTo(BackendRegistry.CircuitState.CLOSED);
        assertThat(registry.selectCandidates(true)).containsExactly(b1);

        // 3rd consecutive failure opens the circuit -> empty candidates for fast-fail 503.
        registry.recordTimeoutFailure(b1);
        assertThat(registry.circuitState(b1)).isEqualTo(BackendRegistry.CircuitState.OPEN);
        assertThat(registry.selectCandidates(true)).isEmpty();
        assertThat(registry.healthyInstanceCount()).isZero();

        // Still open at 9 s.
        clock.advance(Duration.ofSeconds(9));
        assertThat(registry.selectCandidates(true)).isEmpty();

        // At 10 s, exactly ONE HALF_OPEN probe is permitted; concurrent calls are blocked.
        clock.advance(Duration.ofSeconds(2));
        assertThat(registry.selectCandidates(true)).containsExactly(b1);
        assertThat(registry.circuitState(b1)).isEqualTo(BackendRegistry.CircuitState.HALF_OPEN);
        assertThat(registry.selectCandidates(true)).isEmpty();

        // Probe failure re-opens the circuit.
        registry.recordTimeoutFailure(b1);
        assertThat(registry.circuitState(b1)).isEqualTo(BackendRegistry.CircuitState.OPEN);
        assertThat(registry.selectCandidates(true)).isEmpty();

        // After another 10 s, probe succeeds and closes the circuit.
        clock.advance(Duration.ofSeconds(11));
        assertThat(registry.selectCandidates(true)).containsExactly(b1);
        registry.recordSuccess(b1);
        assertThat(registry.circuitState(b1)).isEqualTo(BackendRegistry.CircuitState.CLOSED);
        assertThat(registry.selectCandidates(true)).containsExactly(b1);
        assertThat(registry.healthyInstanceCount()).isEqualTo(1);
    }

    private static final class MutableClock extends Clock {
        private Instant now;

        MutableClock(Instant initial) {
            this.now = initial;
        }

        void advance(Duration duration) {
            this.now = this.now.plus(duration);
        }

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
