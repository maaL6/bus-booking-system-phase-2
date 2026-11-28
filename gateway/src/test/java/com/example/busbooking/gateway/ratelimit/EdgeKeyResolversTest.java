package com.example.busbooking.gateway.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.busbooking.gateway.jwt.RequireJwtGatewayFilterFactory;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import org.junit.jupiter.api.Test;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ServerWebExchange;

class EdgeKeyResolversTest {

    static ServerWebExchange from(InetSocketAddress remote) {
        return MockServerWebExchange.from(MockServerHttpRequest.get("/api/trips").remoteAddress(remote));
    }

    @Test
    void ipKeyIsTheConnectionAddressAndIgnoresForwardedHeaders() {
        ServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/trips")
                .remoteAddress(new InetSocketAddress("203.0.113.7", 54321))
                .header("X-Forwarded-For", "198.51.100.1")
                .header("Forwarded", "for=198.51.100.2")
                .header("X-Real-IP", "198.51.100.3")
                .header("X-Client-IP", "198.51.100.4")
                .header("True-Client-IP", "198.51.100.5"));

        assertThat(EdgeKeyResolvers.IP.resolve(exchange).block()).isEqualTo("203.0.113.7");
    }

    @Test
    void ipKeyDoesNotDependOnTheClientPort() {
        assertThat(EdgeKeyResolvers.IP.resolve(from(new InetSocketAddress("203.0.113.7", 1))).block())
                .isEqualTo(EdgeKeyResolvers.IP.resolve(from(new InetSocketAddress("203.0.113.7", 65000))).block());
    }

    static String ipKey(String address) throws UnknownHostException {
        return EdgeKeyResolvers.IP.resolve(from(new InetSocketAddress(InetAddress.getByName(address), 443))).block();
    }

    @Test
    void ipv6KeysAreTheCanonicalSlash64Prefix() throws UnknownHostException {
        assertThat(ipKey("2001:0DB8:0001:0002:0000:0000:0000:0001")).isEqualTo("2001:db8:1:2::/64");
        assertThat(ipKey("2001:db8::1")).isEqualTo("2001:db8::/64");
        assertThat(ipKey("::1")).isEqualTo("::/64");

        // The zone of a link-local address is not part of the key.
        InetAddress expanded = InetAddress.getByName("fe80::1:2:3:4");
        Inet6Address scoped = Inet6Address.getByAddress(null, expanded.getAddress(), 5);
        assertThat(EdgeKeyResolvers.IP.resolve(from(new InetSocketAddress(scoped, 443))).block())
                .isEqualTo("fe80::/64");
    }

    @Test
    void ipv6AddressesInTheSameSlash64ShareOneKey() throws UnknownHostException {
        // A /64 is the usual allocation of one customer: rotating the low 64 bits must not buy a new bucket.
        assertThat(ipKey("2001:db8:1:2::1")).isEqualTo(ipKey("2001:db8:1:2:ffff:ffff:ffff:ffff"))
                .isEqualTo(ipKey("2001:db8:1:2:dead:beef:0:7"));

        assertThat(ipKey("2001:db8:1:2::1")).isNotEqualTo(ipKey("2001:db8:1:3::1"));
        assertThat(ipKey("2001:db8:1:2::1")).isNotEqualTo(ipKey("2001:db9:1:2::1"));
    }

    @Test
    void ipv4KeysAreTheFullAddress() throws UnknownHostException {
        assertThat(ipKey("192.0.2.1")).isEqualTo("192.0.2.1");
        assertThat(ipKey("192.0.2.2")).isEqualTo("192.0.2.2");
    }

    @Test
    void ipv4MappedAddressesShareTheIpv4Key() throws UnknownHostException {
        byte[] mapped = {0, 0, 0, 0, 0, 0, 0, 0, 0, 0, (byte) 0xff, (byte) 0xff, (byte) 192, 0, 2, 1};
        Inet6Address asIpv6 = Inet6Address.getByAddress(null, mapped, -1);
        assertThat(EdgeKeyResolvers.IP.resolve(from(new InetSocketAddress(asIpv6, 443))).block())
                .isEqualTo("192.0.2.1");
        assertThat(EdgeKeyResolvers.IP.resolve(from(new InetSocketAddress("192.0.2.1", 443))).block())
                .isEqualTo("192.0.2.1");
    }

    @Test
    void ipKeyWithoutAConnectionAddressIsEmpty() {
        ServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/trips"));
        assertThat(EdgeKeyResolvers.IP.resolve(exchange).blockOptional()).isEmpty();

        ServerWebExchange unresolved = from(InetSocketAddress.createUnresolved("client.example", 443));
        assertThat(EdgeKeyResolvers.IP.resolve(unresolved).blockOptional()).isEmpty();
    }

    @Test
    void userKeyIsTheVerifiedSubject() {
        ServerWebExchange exchange = from(new InetSocketAddress("203.0.113.7", 54321));
        exchange.getAttributes().put(RequireJwtGatewayFilterFactory.SUBJECT_ATTRIBUTE, "42");

        assertThat(EdgeKeyResolvers.USER.resolve(exchange).block()).isEqualTo("42");
    }

    @Test
    void userKeyWithoutSubjectIsEmpty() {
        ServerWebExchange exchange = from(new InetSocketAddress("203.0.113.7", 54321));
        assertThat(EdgeKeyResolvers.USER.resolve(exchange).blockOptional()).isEmpty();

        // Anything but a positive user ID (which RequireJwt guarantees) is not used as key material.
        for (String odd : new String[] {"", "0", "-1", "1}", "1.2", "abc", "1 2"}) {
            exchange.getAttributes().put(RequireJwtGatewayFilterFactory.SUBJECT_ATTRIBUTE, odd);
            assertThat(EdgeKeyResolvers.USER.resolve(exchange).blockOptional()).as("subject %s", odd).isEmpty();
        }
    }
}
