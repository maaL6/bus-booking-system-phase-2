package com.example.busbooking.gateway.upstream;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.InetAddress;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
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
