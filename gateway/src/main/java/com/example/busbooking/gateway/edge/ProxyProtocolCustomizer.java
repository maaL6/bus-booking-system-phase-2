package com.example.busbooking.gateway.edge;

import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.boot.reactor.netty.NettyServerCustomizer;
import org.springframework.stereotype.Component;
import reactor.netty.http.server.HttpServer;
import reactor.netty.http.server.ProxyProtocolSupportType;

/**
 * Makes the edge port require the PROXY protocol (v1 or v2) on every connection, for a gateway that
 * runs behind a TCP load balancer. The client address then comes from the load balancer's PROXY
 * header instead of the TCP peer, so rate-limit keys, the access log and {@code X-Forwarded-For} keep
 * naming the real client.
 *
 * <p>Enable it only when nothing but the load balancer can reach the edge port: whoever can connect
 * chooses the client address. A connection that does not start with a PROXY header is closed.
 */
@Component
@ConditionalOnBooleanProperty("gateway.proxy-protocol")
public class ProxyProtocolCustomizer implements NettyServerCustomizer {

    @Override
    public HttpServer apply(HttpServer server) {
        return server.proxyProtocol(ProxyProtocolSupportType.ON);
    }
}
