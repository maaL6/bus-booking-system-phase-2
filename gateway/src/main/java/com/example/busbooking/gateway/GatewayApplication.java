package com.example.busbooking.gateway;

import com.example.busbooking.gateway.jwt.EdgeJwtProperties;
import java.time.Clock;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.cloud.gateway.route.builder.RouteLocatorBuilder;
import org.springframework.cloud.gateway.support.RouteMetadataUtils;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpMethod;

@SpringBootApplication
@EnableConfigurationProperties(EdgeJwtProperties.class)
public class GatewayApplication {

    public static void main(String[] args) {
        SpringApplication.run(GatewayApplication.class, args);
    }

    /** UTC clock for error timestamps and token time checks. */
    @Bean
    public Clock clock() {
        return Clock.systemUTC();
    }

    /**
     * The API documentation route. It is declared here rather than in application.yaml so that it
     * does not exist at all unless {@code gateway.docs-enabled=true}.
     */
    @Bean
    @ConditionalOnBooleanProperty("gateway.docs-enabled")
    public RouteLocator docsRoute(RouteLocatorBuilder builder, @Value("${gateway.backend-uri}") String backendUri) {
        return builder.routes()
                .route("docs", route -> route.method(HttpMethod.GET)
                        .and().path(false, "/swagger-ui/**", "/swagger-ui.html", "/v3/api-docs", "/v3/api-docs/**")
                        .metadata(RouteMetadataUtils.RESPONSE_TIMEOUT_ATTR, 5000)
                        .uri(backendUri))
                .build();
    }
}
