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
 * IPv4 address, an IPv6 /64 prefix ({@code [0-9a-f.:/]}) or a positive user ID ({@code [0-9]}); a
 * request without a usable key resolves to empty and the filter refuses it.
 */
public final class EdgeKeyResolvers {

    /**
     * The TCP peer address of the client connection, never a header, without port: an IPv4 address
     * (also when it arrives IPv4-mapped) in dotted form, an IPv6 address as its /64 prefix in
     * compressed RFC 5952 form without zone ({@code 2001:db8:1:2::/64}). A /64 is the usual allocation
     * of a single customer; keying by the full IPv6 address would give a client 2^64 buckets.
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
        if (!(address instanceof Inet6Address)) {
            return NetUtil.toAddressString(address);
        }
        byte[] bytes = address.getAddress();
        if (Arrays.equals(bytes, 0, IPV4_MAPPED_PREFIX.length, IPV4_MAPPED_PREFIX, 0, IPV4_MAPPED_PREFIX.length)) {
            return NetUtil.toAddressString(byAddress(Arrays.copyOfRange(bytes, 12, 16)));
        }
        Arrays.fill(bytes, 8, 16, (byte) 0); // keep the /64 prefix
        // Formats the address bytes only: no host name, no zone, compressed IPv6.
        return NetUtil.toAddressString(byAddress(bytes)) + "/64";
    }

    private static InetAddress byAddress(byte[] bytes) {
        try {
            return InetAddress.getByAddress(bytes);
        }
        catch (UnknownHostException ex) {
            throw new IllegalStateException(ex); // 4 or 16 bytes are always a valid address
        }
    }

    private static String subject(ServerWebExchange exchange) {
        String subject = exchange.getAttribute(RequireJwtGatewayFilterFactory.SUBJECT_ATTRIBUTE);
        return subject != null && USER_ID.matcher(subject).matches() ? subject : null;
    }
}
