package com.example.busbooking.gateway.error;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.MediaType;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import reactor.test.StepVerifier;
import tools.jackson.databind.json.JsonMapper;

@ExtendWith(OutputCaptureExtension.class)
class GatewayErrorHandlerTest {

    private final GatewayErrorHandler handler = new GatewayErrorHandler(new GatewayErrorWriter(
            JsonMapper.builder().build(), Clock.fixed(Instant.parse("2026-11-28T00:00:00Z"), ZoneOffset.UTC)));

    @Test
    void unexpectedExceptionIsA500WithTheFixedMessageAndIsLoggedWithItsStackTrace(CapturedOutput output) {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/trips"));

        handler.handle(exchange, new IllegalStateException("secret internal detail")).block();

        assertThat(exchange.getResponse().getStatusCode().value()).isEqualTo(500);
        assertThat(exchange.getResponse().getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_JSON);
        assertThat(exchange.getResponse().getHeaders().getCacheControl()).isEqualTo("no-store");
        assertThat(exchange.getResponse().getBodyAsString().block()).isEqualTo(
                "{\"timestamp\":\"2026-11-28T00:00:00Z\",\"status\":500,\"error\":\"INTERNAL_ERROR\","
                        + "\"message\":\"An internal error occurred\",\"path\":\"/api/trips\"}");
        assertThat(exchange.<String>getAttribute(GatewayErrorWriter.ERROR_ATTRIBUTE)).isEqualTo("INTERNAL_ERROR");
        assertThat(output.getAll()).contains("ERROR", "Unhandled gateway error", "IllegalStateException",
                "secret internal detail", "\tat ");
    }

    @Test
    void unexpectedExceptionAfterCommitIsStillLoggedWithItsStackTrace(CapturedOutput output) {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/trips"));
        exchange.getResponse().setComplete().block();

        // Too late for a body: the error propagates (a mock exchange has no connection to close).
        StepVerifier.create(handler.handle(exchange, new IllegalStateException("late failure")))
                .expectErrorMessage("late failure")
                .verify();

        assertThat(exchange.<String>getAttribute(GatewayErrorWriter.ERROR_ATTRIBUTE)).isEqualTo("INTERNAL_ERROR");
        assertThat(output.getAll()).contains("ERROR", "Unhandled gateway error", "late failure", "\tat ");
    }
}
