package com.example.busbooking.gateway.upstream;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class BackendLoadBalancerFilterTest {

    @ParameterizedTest
    @ValueSource(strings = {"ids[]=1", "a=%5B1%5D", "q=%C3%A9", "q=a+b", "a=%25&b=%2B"})
    void rebasingKeepsRawPathAndQueryByteForByte(String rawQuery) {
        URI original = URI.create("http://127.0.0.1:8085/api/trips/a%2Fb?" + rawQuery);

        URI rebased = BackendLoadBalancerFilter.replaceBase(original, URI.create("http://172.28.10.3:9090"));

        assertThat(rebased.toString()).isEqualTo("http://172.28.10.3:9090/api/trips/a%2Fb?" + rawQuery);
        assertThat(rebased.getRawQuery()).isEqualTo(rawQuery);
    }

    @Test
    void rebasingOntoIpv6LiteralBracketsTheHost() {
        URI original = URI.create("http://backend:8085/api/trips?ids[]=1");

        URI rebased = BackendLoadBalancerFilter.replaceBase(original, URI.create("http://[fd00::2]:8085"));

        assertThat(rebased.toString()).isEqualTo("http://[fd00::2]:8085/api/trips?ids[]=1");
        assertThat(rebased.getHost()).isEqualTo("[fd00::2]");
        assertThat(rebased.getPort()).isEqualTo(8085);
    }

    @Test
    void rebasingOntoBaseWithoutPortOmitsThePort() {
        URI original = URI.create("http://127.0.0.1:8085/api/locations");

        URI rebased = BackendLoadBalancerFilter.replaceBase(original, URI.create("https://backend.internal"));

        assertThat(rebased.toString()).isEqualTo("https://backend.internal/api/locations");
    }

    @Test
    void sameBaseReturnsTheOriginalUrlUnchanged() {
        URI original = URI.create("http://127.0.0.1:8085/api/trips?ids[]=1");

        assertThat(BackendLoadBalancerFilter.replaceBase(original, URI.create("http://127.0.0.1:8085")))
                .isSameAs(original);
    }
}
