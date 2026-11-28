package com.example.busbooking.gateway.support;

import java.util.Map;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

/**
 * Supplies {@code JWT_PUBLIC_KEY} (the public half of {@link TestJwt}) to every Spring Boot test, as
 * the deployment environment would. Registered in {@code src/test/resources/META-INF/spring.factories}.
 * Added first so a developer's own {@code JWT_PUBLIC_KEY} cannot change the tests; a test can still
 * override {@code gateway.jwt.public-key} itself.
 */
public class TestJwtEnvironmentPostProcessor implements EnvironmentPostProcessor {

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        environment.getPropertySources().addFirst(new MapPropertySource("testJwtPublicKey",
                Map.of("JWT_PUBLIC_KEY", TestJwt.publicKeyBase64())));
    }
}
