package com.example.busbooking.gateway.edge;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.busbooking.gateway.error.GatewayErrorHandler;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;

class AccessLogFilterTest {

    @Test
    void loggablePathKeepsVisibleAsciiAsIs() {
        assertThat(AccessLogFilter.loggablePath("/api/trips/%2e%2E;x=1|{}\\")).isEqualTo("/api/trips/%2e%2E;x=1|{}\\");
    }

    @Test
    void loggablePathEscapesEverythingOutsideVisibleAscii() {
        assertThat(AccessLogFilter.loggablePath("/a b\r\nINFO fake\t\u0000\u007f")).isEqualTo("/a%20b%0D%0AINFO%20fake%09%00%7F");
        // Netty decodes the request line as ISO-8859-1, so a raw UTF-8 byte arrives as one char per byte.
        assertThat(AccessLogFilter.loggablePath("/cafÃ©")).isEqualTo("/caf%C3%A9");
        // Anything above 0xFF is escaped as its UTF-8 bytes.
        assertThat(AccessLogFilter.loggablePath("/€")).isEqualTo("/%E2%82%AC");
    }

    @Test
    void loggablePathIsCappedAt200Characters() {
        String logged = AccessLogFilter.loggablePath("/" + "a".repeat(500));
        assertThat(logged).hasSize(203).startsWith("/aaa").endsWith("...");

        // The cap never splits an escape sequence.
        String escapedLong = AccessLogFilter.loggablePath("/" + " ".repeat(300));
        assertThat(escapedLong).hasSizeLessThanOrEqualTo(203).endsWith("...");
        assertThat(escapedLong.substring(0, escapedLong.length() - 3)).matches("/(%20)+");
    }

    @Test
    void loggablePathHandlesNull() {
        assertThat(AccessLogFilter.loggablePath(null)).isEqualTo("-");
    }

    @Test
    void loggableMethodIsEscapedAndCappedAt16Characters() {
        assertThat(AccessLogFilter.loggableMethod("GET")).isEqualTo("GET");
        assertThat(AccessLogFilter.loggableMethod("X".repeat(40))).isEqualTo("X".repeat(16) + "...");
        assertThat(AccessLogFilter.loggableMethod("A\u00ff")).isEqualTo("A%FF");
    }

    @Test
    void aBodyCancelledWhileBeingWrittenMarksAClientAbort() {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/trips"));
        AccessLogFilter.AbortDetectingResponse response = new AccessLogFilter.AbortDetectingResponse(exchange);

        // The client connection went away: the write gives up on a body that has not ended.
        Disposable writing = response.writeWith(Flux.<DataBuffer>never()).subscribe();
        writing.dispose();

        assertThat(exchange.<Boolean>getAttribute(GatewayErrorHandler.CLIENT_ABORT_ATTRIBUTE)).isTrue();
    }

    @Test
    void aBodyWrittenToTheEndIsNotAClientAbort() {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/trips"));
        AccessLogFilter.AbortDetectingResponse response = new AccessLogFilter.AbortDetectingResponse(exchange);
        DataBuffer body = DefaultDataBufferFactory.sharedInstance.wrap("{}".getBytes(StandardCharsets.UTF_8));

        response.writeWith(Flux.just(body)).block();

        assertThat(exchange.<Boolean>getAttribute(GatewayErrorHandler.CLIENT_ABORT_ATTRIBUTE)).isNull();
    }
}
