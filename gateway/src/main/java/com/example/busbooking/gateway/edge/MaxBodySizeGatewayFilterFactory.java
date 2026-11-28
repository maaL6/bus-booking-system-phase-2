package com.example.busbooking.gateway.edge;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.cloud.gateway.filter.GatewayFilter;
import org.springframework.cloud.gateway.filter.factory.AbstractGatewayFilterFactory;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.reactive.ServerHttpRequestDecorator;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * {@code MaxBodySize=<bytes>}: rejects a request body larger than the limit with 413.
 *
 * <p>A declared {@code Content-Length} over the limit is rejected before the body is read or the
 * backend is contacted. A body without a length (chunked) is counted as it streams; once the count
 * passes the limit the upstream request is aborted, so the backend never receives a complete request.
 */
@Component
public class MaxBodySizeGatewayFilterFactory extends AbstractGatewayFilterFactory<MaxBodySizeGatewayFilterFactory.Config> {

    public MaxBodySizeGatewayFilterFactory() {
        super(Config.class);
    }

    @Override
    public List<String> shortcutFieldOrder() {
        return List.of("maxBytes");
    }

    @Override
    public GatewayFilter apply(Config config) {
        long maxBytes = config.getMaxBytes();
        return (exchange, chain) -> {
            if (exchange.getRequest().getHeaders().getContentLength() > maxBytes) {
                return Mono.error(tooLarge());
            }
            ServerHttpRequestDecorator limited = new ServerHttpRequestDecorator(exchange.getRequest()) {
                @Override
                public Flux<DataBuffer> getBody() {
                    AtomicLong received = new AtomicLong();
                    return super.getBody().map(buffer -> {
                        if (received.addAndGet(buffer.readableByteCount()) > maxBytes) {
                            DataBufferUtils.release(buffer);
                            throw tooLarge();
                        }
                        return buffer;
                    });
                }
            };
            return chain.filter(exchange.mutate().request(limited).build());
        };
    }

    private static ResponseStatusException tooLarge() {
        return new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE);
    }

    public static class Config {
        private long maxBytes;

        public long getMaxBytes() {
            return maxBytes;
        }

        public void setMaxBytes(long maxBytes) {
            this.maxBytes = maxBytes;
        }
    }
}
