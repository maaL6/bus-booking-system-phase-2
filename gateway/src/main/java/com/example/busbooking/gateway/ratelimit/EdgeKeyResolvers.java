package com.example.busbooking.gateway.ratelimit;

import com.example.busbooking.gateway.jwt.RequireJwtGatewayFilterFactory;
import io.netty.util.NetUtil;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.regex.Pattern;
import org.springframework.cloud.gateway.filter.ratelimit.KeyResolver;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/**
 * The two keys of {@code EdgeRateLimit}. A key is part of a Redis key name, so it only ever holds an
 * IP address in canonical text form ({@code [0-9a-f.:]}) or a positive user ID ({@code [0-9]}); a
 * request without a usable key resolves to empty and the filter refuses it.
 */
public final class EdgeKeyResolvers {

    /**
     * The TCP peer address of the client connection, never a header: IPv4 dotted, IPv6 in the
     * compressed RFC 5952 form without zone, an IPv4-mapped IPv6 address as its IPv4 form. No port.
     */
    public static final KeyResolver IP = exchange -> Mono.justOrEmpty(clientAddress(exchange));

    /** The subject {@code RequireJwt} verified (a positive user ID); the filter must come after it. */
    public static final KeyResolver USER = exchange -> Mono.justOrEmpty(subject(exchange));

    private static final Pattern USER_ID = Pattern.compile("[1-9][0-9]{0,18}");
    private static final byte[] IPV4_MAPPED_PREFIX = {0, 0, 0, 0, 0, 0, 0, 0, 0, 0, (byte) 0xff, (byte) 0xff};

    private EdgeKeyResolvers() { }

    private static String clientAddress(ServerWebExchange exchange) {
        InetSocketAddress remote = exchange.getRequest().getRemoteAddress();
        if (remote == null || remote.getAddress() == null) {
            return null;
        }
        return canonical(remote.getAddress());
    }

    static String canonical(InetAddress address) {
        if (address instanceof Inet6Address) {
            byte[] bytes = address.getAddress();
            if (Arrays.equals(bytes, 0, IPV4_MAPPED_PREFIX.length, IPV4_MAPPED_PREFIX, 0, IPV4_MAPPED_PREFIX.length)) {
                try {
                    address = InetAddress.getByAddress(Arrays.copyOfRange(bytes, 12, 16));
                }
                catch (UnknownHostException ex) {
                    throw new IllegalStateException(ex); // four bytes are always a valid IPv4 address
                }
            }
        }
        // Formats the address bytes only: no host name, no zone, compressed IPv6.
        return NetUtil.toAddressString(address);
    }

    private static String subject(ServerWebExchange exchange) {
        String subject = exchange.getAttribute(RequireJwtGatewayFilterFactory.SUBJECT_ATTRIBUTE);
        return subject != null && USER_ID.matcher(subject).matches() ? subject : null;
    }
}
