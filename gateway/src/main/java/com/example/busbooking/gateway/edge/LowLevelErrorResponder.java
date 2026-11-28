package com.example.busbooking.gateway.edge;

import com.example.busbooking.gateway.error.GatewayErrorWriter;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpRequest;
import java.util.UUID;
import org.springframework.boot.reactor.netty.NettyServerCustomizer;
import org.springframework.stereotype.Component;
import reactor.netty.NettyPipeline;
import reactor.netty.http.server.HttpServer;

/**
 * Gives the standard JSON error to the few requests rejected before any {@code WebFilter} runs.
 *
 * <p>Two layers answer on their own with an empty-bodied error: Reactor Netty, for requests it cannot
 * turn into a server request (for example a backslash in the path, an invalid {@code Host}, a request
 * line or headers that are too long), and Spring's {@code ReactorHttpHandlerAdapter}, for a request
 * target that {@code java.net.URI} rejects (for example {@code |}, <code>{</code> or a malformed
 * percent escape), which it answers with a bare 400. Every response produced by the WebFlux pipeline
 * carries {@code X-Request-Id} (see {@link EdgeHeadersFilter}); an error response without one can
 * only come from those layers, so this handler replaces it, keeping its status, with the standard
 * body and edge headers, and logs it like {@link AccessLogFilter}.
 */
@Component
public class LowLevelErrorResponder implements NettyServerCustomizer {

    static final String HANDLER_NAME = "busbooking.lowLevelErrorResponder";

    private final GatewayErrorWriter writer;

    public LowLevelErrorResponder(GatewayErrorWriter writer) {
        this.writer = writer;
    }

    @Override
    public HttpServer apply(HttpServer server) {
        return server.doOnChannelInit((observer, channel, remoteAddress) -> {
            if (channel.pipeline().get(NettyPipeline.HttpCodec) != null) {
                channel.pipeline().addAfter(NettyPipeline.HttpCodec, HANDLER_NAME, new Handler(writer));
            }
        });
    }

    private static final class Handler extends ChannelDuplexHandler {

        private final GatewayErrorWriter writer;
        private String method = "-";
        private String rawPath = "";

        Handler(GatewayErrorWriter writer) {
            this.writer = writer;
        }

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) {
            if (msg instanceof HttpRequest request) {
                method = request.method().name();
                String uri = request.uri();
                int query = uri.indexOf('?');
                rawPath = query >= 0 ? uri.substring(0, query) : uri;
            }
            ctx.fireChannelRead(msg);
        }

        @Override
        public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
            if (msg instanceof FullHttpResponse response && response.status().code() >= 400
                    && !response.headers().contains(EdgeHeadersFilter.REQUEST_ID_HEADER)) {
                ctx.write(rewrite(response), promise);
                return;
            }
            ctx.write(msg, promise);
        }

        private FullHttpResponse rewrite(FullHttpResponse original) {
            int status = original.status().code();
            String error = status == 413 ? "PAYLOAD_TOO_LARGE" : status < 500 ? "INVALID_REQUEST" : "INTERNAL_ERROR";
            String message = status == 413 ? "Request body is too large"
                    : status < 500 ? "Request cannot be processed" : "An internal error occurred";
            String requestId = UUID.randomUUID().toString();
            byte[] body = writer.body(status, error, message, rawPath);

            FullHttpResponse replacement = new DefaultFullHttpResponse(original.protocolVersion(), original.status(),
                    Unpooled.wrappedBuffer(body));
            String connection = original.headers().get(HttpHeaderNames.CONNECTION);
            if (connection != null) {
                replacement.headers().set(HttpHeaderNames.CONNECTION, connection);
            }
            replacement.headers()
                    .set(HttpHeaderNames.CONTENT_TYPE, "application/json")
                    .set(HttpHeaderNames.CONTENT_LENGTH, body.length)
                    .set(HttpHeaderNames.CACHE_CONTROL, "no-store")
                    .set(EdgeHeadersFilter.REQUEST_ID_HEADER, requestId);
            EdgeHeadersFilter.SECURITY_HEADERS.forEach(replacement.headers()::set);
            original.release();

            AccessLogFilter.write(requestId, method, rawPath, "-", status, 0, error);
            return replacement;
        }
    }
}
