package com.example.busbooking.gateway.edge;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.busbooking.gateway.error.GatewayErrorHandler;
import com.example.busbooking.gateway.error.GatewayErrorWriter;
import java.nio.charset.StandardCharsets;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.reactivestreams.Publisher;
import org.reactivestreams.Subscription;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.CoreSubscriber;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

@ExtendWith(OutputCaptureExtension.class)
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

    @Test
    void aBodyCancelledAfterItsFirstBufferMarksAClientAbort() {
        MockServerWebExchange exchange = exchange();
        AccessLogFilter.AbortDetectingResponse response = new AccessLogFilter.AbortDetectingResponse(exchange);

        Disposable writing = response.writeWith(Flux.just(buffer()).concatWith(Flux.never())).subscribe();
        writing.dispose();

        assertThat(exchange.<Boolean>getAttribute(GatewayErrorHandler.CLIENT_ABORT_ATTRIBUTE)).isTrue();
    }

    @Test
    void aBodyCancelledByTheWriteSideMarksAClientAbort() {
        MockServerWebExchange exchange = exchange(AccessLogFilterTest::writeOneBufferThenGiveUp);

        new AccessLogFilter.AbortDetectingResponse(exchange)
                .writeWith(Flux.just(buffer(), buffer()).concatWith(Flux.never())).block();

        assertThat(exchange.<Boolean>getAttribute(GatewayErrorHandler.CLIENT_ABORT_ATTRIBUTE)).isTrue();
    }

    @Test
    void bodyPublisherErrorIsNotAClientAbort() {
        // Through Spring's own write path: an error before the first buffer makes ChannelSendOperator
        // pass the error on and then cancel the body (WriteCompletionBarrier.onError, finally block).
        MockServerWebExchange beforeFirstBuffer = exchange();
        Mono<Void> write = new AccessLogFilter.AbortDetectingResponse(beforeFirstBuffer)
                .writeWith(Flux.error(new IllegalStateException("upstream failed")));
        assertThat(write.onErrorResume(ex -> Mono.empty()).block()).isNull();
        assertThat(beforeFirstBuffer.<Boolean>getAttribute(GatewayErrorHandler.CLIENT_ABORT_ATTRIBUTE)).isNull();

        // The same with a write path that cancels explicitly once the error has gone through.
        MockServerWebExchange explicit = exchange(AccessLogFilterTest::writeThenCancel);
        new AccessLogFilter.AbortDetectingResponse(explicit)
                .writeWith(Flux.error(new IllegalStateException("upstream failed")))
                .onErrorResume(ex -> Mono.empty()).block();
        assertThat(explicit.<Boolean>getAttribute(GatewayErrorHandler.CLIENT_ABORT_ATTRIBUTE)).isNull();

        // An error after body bytes went out, followed by the cancel.
        MockServerWebExchange afterOneBuffer = exchange(AccessLogFilterTest::writeThenCancel);
        new AccessLogFilter.AbortDetectingResponse(afterOneBuffer)
                .writeWith(Flux.just(buffer()).concatWith(Flux.error(new IllegalStateException("upstream failed"))))
                .onErrorResume(ex -> Mono.empty()).block();
        assertThat(afterOneBuffer.<Boolean>getAttribute(GatewayErrorHandler.CLIENT_ABORT_ATTRIBUTE)).isNull();
    }

    @Test
    void cancelAfterCompletionIsNotAClientAbort() {
        MockServerWebExchange exchange = exchange(AccessLogFilterTest::writeThenCancel);

        new AccessLogFilter.AbortDetectingResponse(exchange).writeWith(Flux.just(buffer(), buffer())).block();

        assertThat(exchange.<Boolean>getAttribute(GatewayErrorHandler.CLIENT_ABORT_ATTRIBUTE)).isNull();
    }

    @Test
    void writeAndFlushCancelledMidInnerMarksAClientAbort() {
        MockServerWebExchange exchange = exchange();
        AccessLogFilter.AbortDetectingResponse response = new AccessLogFilter.AbortDetectingResponse(exchange);

        Disposable writing = response.writeAndFlushWith(
                Flux.<Publisher<DataBuffer>>just(Flux.just(buffer()), Flux.just(buffer()).concatWith(Flux.never())))
                .subscribe();
        writing.dispose();

        assertThat(exchange.<Boolean>getAttribute(GatewayErrorHandler.CLIENT_ABORT_ATTRIBUTE)).isTrue();

        // The same when the cancel comes from the write side (a failed write to the client), through
        // concatMap into the group still being written.
        MockServerWebExchange fromWriteSide = exchange(AccessLogFilterTest::writeOneBufferThenGiveUp);
        new AccessLogFilter.AbortDetectingResponse(fromWriteSide).writeAndFlushWith(
                Flux.<Publisher<DataBuffer>>just(Flux.just(buffer()).concatWith(Flux.never())).concatWith(Flux.never()))
                .block();
        assertThat(fromWriteSide.<Boolean>getAttribute(GatewayErrorHandler.CLIENT_ABORT_ATTRIBUTE)).isTrue();
    }

    @Test
    void writeAndFlushOuterErrorCancellingTheActiveInnerIsNotAClientAbort() {
        MockServerWebExchange exchange = exchange(AccessLogFilterTest::writeThenCancel);
        // concatMap cancels the inner group still being written when the outer publisher fails.
        Flux<Publisher<DataBuffer>> body = Flux.<Publisher<DataBuffer>>just(Flux.just(buffer()).concatWith(Flux.never()))
                .concatWith(Flux.error(new IllegalStateException("upstream failed")));

        new AccessLogFilter.AbortDetectingResponse(exchange).writeAndFlushWith(body)
                .onErrorResume(ex -> Mono.empty()).block();

        assertThat(exchange.<Boolean>getAttribute(GatewayErrorHandler.CLIENT_ABORT_ATTRIBUTE)).isNull();
    }

    @Test
    void writeAndFlushInnerErrorIsNotAClientAbort() {
        MockServerWebExchange exchange = exchange(AccessLogFilterTest::writeThenCancel);
        // concatMap cancels the still-open outer publisher when an inner group fails.
        Flux<Publisher<DataBuffer>> body = Flux.<Publisher<DataBuffer>>just(Flux.just(buffer()),
                        Flux.just(buffer()).concatWith(Flux.error(new IllegalStateException("upstream failed"))))
                .concatWith(Flux.never());

        new AccessLogFilter.AbortDetectingResponse(exchange).writeAndFlushWith(body)
                .onErrorResume(ex -> Mono.empty()).block();

        assertThat(exchange.<Boolean>getAttribute(GatewayErrorHandler.CLIENT_ABORT_ATTRIBUTE)).isNull();
    }

    @Test
    void writeAndFlushCancelAfterCompletionIsNotAClientAbort() {
        MockServerWebExchange exchange = exchange(AccessLogFilterTest::writeThenCancel);
        // The first group completes, the outer publisher goes on to the next one, then everything ends.
        Flux<Publisher<DataBuffer>> body = Flux.just(Flux.just(buffer()), Flux.just(buffer(), buffer()));

        new AccessLogFilter.AbortDetectingResponse(exchange).writeAndFlushWith(body).block();

        assertThat(exchange.<Boolean>getAttribute(GatewayErrorHandler.CLIENT_ABORT_ATTRIBUTE)).isNull();
    }

    @Test
    void anAbortMarkDoesNotRelabelAGatewayErrorAlreadyWritten(CapturedOutput output) {
        MockServerWebExchange exchange = exchange();
        AccessLogFilter filter = new AccessLogFilter(null);

        filter.filter(exchange, written -> {
            written.getAttributes().put(GatewayErrorWriter.ERROR_ATTRIBUTE, "UPSTREAM_TIMEOUT");
            written.getResponse().setStatusCode(HttpStatus.GATEWAY_TIMEOUT);
            return written.getResponse().setComplete()
                    .then(Mono.fromRunnable(() -> markClientAbort(written)));
        }).block();

        assertThat(output.getAll().lines().filter(line -> line.contains("path=/api/trips ")))
                .singleElement().satisfies(line -> assertThat(line)
                        .contains("WARN", "status=504", "reason=UPSTREAM_TIMEOUT").doesNotContain("CLIENT_ABORT"));
    }

    @Test
    void anAbortMarkWithoutAGatewayErrorIsLoggedAs499(CapturedOutput output) {
        MockServerWebExchange exchange = exchange();
        AccessLogFilter filter = new AccessLogFilter(null);

        filter.filter(exchange, written -> written.getResponse().setComplete()
                .then(Mono.fromRunnable(() -> markClientAbort(written)))).block();

        assertThat(output.getAll().lines().filter(line -> line.contains("path=/api/trips ")))
                .singleElement().satisfies(line -> assertThat(line)
                        .contains("INFO", "status=499", "reason=CLIENT_ABORT"));
    }

    private static void markClientAbort(ServerWebExchange exchange) {
        exchange.getAttributes().put(GatewayErrorHandler.CLIENT_ABORT_ATTRIBUTE, Boolean.TRUE);
    }

    private static MockServerWebExchange exchange() {
        return MockServerWebExchange.from(MockServerHttpRequest.get("/api/trips"));
    }

    private static MockServerWebExchange exchange(Function<Flux<DataBuffer>, Mono<Void>> writeHandler) {
        MockServerWebExchange exchange = exchange();
        exchange.getResponse().setWriteHandler(writeHandler);
        return exchange;
    }

    private static DataBuffer buffer() {
        return DefaultDataBufferFactory.sharedInstance.wrap("{}".getBytes(StandardCharsets.UTF_8));
    }

    /** A write path whose client goes away after the first buffer: it cancels a body that has not ended. */
    private static Mono<Void> writeOneBufferThenGiveUp(Flux<DataBuffer> body) {
        return body.take(1).doOnNext(DataBufferUtils::release).then();
    }

    /**
     * A write path that, like Spring's ChannelSendOperator, cancels the body subscription after the body
     * has already terminated: the error (or completion) goes through first, then the cancel follows.
     */
    private static Mono<Void> writeThenCancel(Flux<DataBuffer> body) {
        return Mono.create(sink -> body.subscribe(new CoreSubscriber<DataBuffer>() {
            private Subscription subscription;

            @Override
            public void onSubscribe(Subscription s) {
                subscription = s;
                s.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(DataBuffer buffer) {
                DataBufferUtils.release(buffer);
            }

            @Override
            public void onError(Throwable ex) {
                sink.error(ex);
                subscription.cancel();
            }

            @Override
            public void onComplete() {
                sink.success();
                subscription.cancel();
            }
        }));
    }
}
