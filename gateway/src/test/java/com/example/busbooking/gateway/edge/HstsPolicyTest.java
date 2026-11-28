package com.example.busbooking.gateway.edge;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.server.reactive.SslInfo;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

/** The {@code gateway.tls.hsts-max-age-seconds} setting and how {@link EdgeHeadersFilter} applies it. */
class HstsPolicyTest {

    @Configuration
    @EnableConfigurationProperties(GatewayTlsProperties.class)
    static class PropertiesConfig { }

    final ApplicationContextRunner runner = new ApplicationContextRunner().withUserConfiguration(PropertiesConfig.class);

    @Test
    void defaultIsOneYearWithIncludeSubDomains() {
        runner.run(context -> {
            GatewayTlsProperties tls = context.getBean(GatewayTlsProperties.class);
            assertThat(tls.hstsMaxAgeSeconds()).isEqualTo(31536000);
            assertThat(tls.hstsHeaderValue()).contains("max-age=31536000; includeSubDomains");
        });
    }

    @Test
    void customValueIsUsed() {
        runner.withPropertyValues("gateway.tls.hsts-max-age-seconds=300").run(context ->
                assertThat(context.getBean(GatewayTlsProperties.class).hstsHeaderValue())
                        .contains("max-age=300; includeSubDomains"));
    }

    @Test
    void zeroMeansNoHeaderAtAll() {
        runner.withPropertyValues("gateway.tls.hsts-max-age-seconds=0").run(context ->
                assertThat(context.getBean(GatewayTlsProperties.class).hstsHeaderValue()).isEmpty());
    }

    @Test
    void negativeValueFailsStartupWithAClearMessage() {
        runner.withPropertyValues("gateway.tls.hsts-max-age-seconds=-1").run(context -> {
            assertThat(context).hasFailed();
            assertThat(rootMessages(context.getStartupFailure()))
                    .contains("gateway.tls.hsts-max-age-seconds must be 0 or a positive number of seconds");
        });
    }

    @Test
    void nonNumericValueFailsStartup() {
        runner.withPropertyValues("gateway.tls.hsts-max-age-seconds=a-year").run(context -> {
            assertThat(context).hasFailed();
            assertThat(rootMessages(context.getStartupFailure())).contains("gateway.tls.hsts-max-age-seconds");
        });
    }

    @Test
    void filterSetsTheConfiguredValueOverHttpsAndOverwritesTheBackend() {
        HttpHeaders headers = respond(300, true, "max-age=1");

        assertThat(headers.get("Strict-Transport-Security")).containsExactly("max-age=300; includeSubDomains");
    }

    @Test
    void filterWithZeroSendsNothingOverHttpsAndRemovesTheBackendValue() {
        assertThat(respond(0, true, "max-age=1").containsHeader("Strict-Transport-Security")).isFalse();
        assertThat(respond(0, true, null).containsHeader("Strict-Transport-Security")).isFalse();
    }

    @Test
    void filterNeverSendsHstsOverPlainHttp() {
        assertThat(respond(31536000, false, "max-age=1").containsHeader("Strict-Transport-Security")).isFalse();
        assertThat(respond(300, false, null).containsHeader("Strict-Transport-Security")).isFalse();
    }

    private static HttpHeaders respond(long maxAge, boolean https, String backendHsts) {
        MockServerHttpRequest.BaseBuilder<?> request = MockServerHttpRequest.get("/api/trips");
        if (https) {
            request.sslInfo(SslInfo.from("session-id"));
        }
        ServerWebExchange exchange = MockServerWebExchange.from(request);
        WebFilterChain chain = ex -> {
            if (backendHsts != null) {
                ex.getResponse().getHeaders().set("Strict-Transport-Security", backendHsts);
            }
            return ex.getResponse().setComplete();
        };
        AtomicReference<HttpHeaders> seen = new AtomicReference<>();
        new EdgeHeadersFilter(new GatewayTlsProperties(maxAge)).filter(exchange, chain)
                .then(Mono.fromRunnable(() -> seen.set(exchange.getResponse().getHeaders()))).block();
        return seen.get();
    }

    private static String rootMessages(Throwable failure) {
        StringBuilder all = new StringBuilder();
        for (Throwable t = failure; t != null; t = t.getCause()) {
            all.append(t.getMessage()).append('\n');
        }
        return all.toString();
    }
}
