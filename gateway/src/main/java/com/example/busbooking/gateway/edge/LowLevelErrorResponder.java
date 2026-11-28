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
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.ssl.SslHandler;
import java.util.ArrayDeque;
import java.util.Deque;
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
    private final GatewayTlsProperties tls;

    public LowLevelErrorResponder(GatewayErrorWriter writer, GatewayTlsProperties tls) {
        this.writer = writer;
        this.tls = tls;
    }

    @Override
    public HttpServer apply(HttpServer server) {
        return server.doOnChannelInit((observer, channel, remoteAddress) -> {
            if (channel.pipeline().get(NettyPipeline.HttpCodec) != null) {
                channel.pipeline().addAfter(NettyPipeline.HttpCodec, HANDLER_NAME, new Handler(writer, tls));
            }
        });
    }

    /** Method and raw path (no query) of a request read on the connection. */
    private record RequestLine(String method, String rawPath) {
        static final RequestLine UNKNOWN = new RequestLine("-", "");
    }

    /**
     * One per connection. HTTP/1.1 answers requests in order, so request lines are queued as they are
     * read and each final (non-1xx) response takes the oldest one, which keeps attribution right with
     * pipelined requests. At most {@value #MAX_QUEUED} lines are kept; beyond that only a count is
     * kept and those responses are attributed to {@code -}.
     */
    private static final class Handler extends ChannelDuplexHandler {

        private static final int MAX_QUEUED = 64;

        private final GatewayErrorWriter writer;
        private final GatewayTlsProperties tls;
        private final Deque<RequestLine> pending = new ArrayDeque<>();
        private int overflow;

        Handler(GatewayErrorWriter writer, GatewayTlsProperties tls) {
            this.writer = writer;
            this.tls = tls;
        }

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) {
            if (msg instanceof HttpRequest request) {
                if (pending.size() < MAX_QUEUED && overflow == 0) {
                    String uri = request.uri();
                    int query = uri.indexOf('?');
                    pending.add(new RequestLine(request.method().name(), query >= 0 ? uri.substring(0, query) : uri));
                }
                else {
                    overflow++;
                }
            }
            ctx.fireChannelRead(msg);
        }

        @Override
        public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
            if (msg instanceof HttpResponse response && response.status().code() >= 200) {
                RequestLine line = next();
                if (msg instanceof FullHttpResponse full && full.status().code() >= 400
                        && !full.headers().contains(EdgeHeadersFilter.REQUEST_ID_HEADER)) {
                    // The SslHandler is on this channel's pipeline for HTTP/1.1 only; with HTTP/2 it would sit on
                    // the parent channel. The gateway does not enable HTTP/2.
                    boolean https = ctx.pipeline().get(SslHandler.class) != null;
                    ctx.write(rewrite(full, line, https), promise);
                    return;
                }
            }
            ctx.write(msg, promise);
        }

        private RequestLine next() {
            RequestLine line = pending.poll();
            if (line != null) {
                return line;
            }
            if (overflow > 0) {
                overflow--;
            }
            return RequestLine.UNKNOWN;
        }

        private FullHttpResponse rewrite(FullHttpResponse original, RequestLine line, boolean https) {
            int status = original.status().code();
            String error = status == 413 ? "PAYLOAD_TOO_LARGE" : status < 500 ? "INVALID_REQUEST" : "INTERNAL_ERROR";
            String message = status == 413 ? "Request body is too large"
                    : status < 500 ? "Request cannot be processed" : "An internal error occurred";
            String requestId = UUID.randomUUID().toString();
            byte[] body = writer.body(status, error, message, line.rawPath());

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
            if (https) {
                tls.hstsHeaderValue().ifPresent(value -> replacement.headers().set(EdgeHeadersFilter.HSTS_HEADER, value));
            }
            original.release();

            AccessLogFilter.write(requestId, line.method(), line.rawPath(), "-", status, 0, error, true);
            return replacement;
        }
    }
}
