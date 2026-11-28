package com.example.busbooking.gateway.jwt;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.example.busbooking.gateway.support.TestJwt;
import java.time.Clock;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

/** Binding of {@code gateway.jwt.*} from the real application.yaml, without the test key supplier. */
class EdgeJwtConfigurationTest {

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(EdgeJwtProperties.class)
    @Import(EdgeJwtVerifier.class)
    static class VerifierOnly {
        @Bean
        Clock clock() {
            return Clock.systemUTC();
        }
    }

    final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withUserConfiguration(VerifierOnly.class);

    @Test
    void unsetJwtPublicKeyFailsStartup() {
        assumeTrue(System.getenv("JWT_PUBLIC_KEY") == null, "JWT_PUBLIC_KEY is set in this environment");

        runner.run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).rootCause()
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("JWT_PUBLIC_KEY is required");
        });
    }

    @Test
    void publicKeyAndIssuerBindFromTheEnvironmentVariables() {
        runner.withPropertyValues("JWT_PUBLIC_KEY=" + TestJwt.publicKeyBase64(), "JWT_ISSUER=issuer-x")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    EdgeJwtProperties properties = context.getBean(EdgeJwtProperties.class);
                    assertThat(properties.getPublicKey()).isEqualTo(TestJwt.publicKeyBase64());
                    assertThat(properties.getIssuer()).isEqualTo("issuer-x");
                });
    }

    @Test
    void issuerDefaultsToBusbooking() {
        assumeTrue(System.getenv("JWT_ISSUER") == null, "JWT_ISSUER is set in this environment");

        runner.withPropertyValues("JWT_PUBLIC_KEY=" + TestJwt.publicKeyBase64())
                .run(context -> assertThat(context.getBean(EdgeJwtProperties.class).getIssuer()).isEqualTo("busbooking"));
    }
}
