package com.example.busbooking.security;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.spec.RSAPrivateKeySpec;
import java.time.Clock;
import java.util.Map;
import java.util.Random;
import org.springframework.core.env.MapPropertySource;

import static com.example.busbooking.security.JwtTestSupport.*;
import static org.assertj.core.api.Assertions.*;
import static org.assertj.core.api.Assumptions.assumeThat;

class JwtPropertiesTest {
    private static final String REQUIRED_MESSAGE = "JWT_PRIVATE_KEY is required";
    private static final String BASE64_MESSAGE = "JWT_PRIVATE_KEY must be valid Base64";
    private static final String PKCS8_MESSAGE = "JWT_PRIVATE_KEY must be a PKCS#8 RSA private key";
    private static final String SIZE_MESSAGE = "JWT_PRIVATE_KEY requires an RSA key of at least 2048 bits";

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(Config.class);

    @Test
    void bindsAndCreatesServiceWithAValidSeparateKey() {
        runner.withPropertyValues("jwt.private-key=" + PRIVATE_KEY, "jwt.expiration-ms=60000", "jwt.issuer=test-issuer")
                .run(context -> {
                    assertThat(context).hasNotFailed().hasSingleBean(JwtService.class);
                    assertThat(context.getBean(JwtService.class).issue(1L).expiresInSeconds()).isEqualTo(60);
                    assertThat(context.getBean(JwtProperties.class).toString())
                            .isEqualTo("JwtProperties[REDACTED]").doesNotContain(PRIVATE_KEY);
                });
    }

    @Test
    void validKeyYieldsAPairWhosePublicKeyVerifiesThePrivateKeysSignature() throws Exception {
        var pair = properties().validatedKeyPair();
        assertThat(pair.getPrivate().getEncoded()).isEqualTo(KEY_PAIR.getPrivate().getEncoded());
        assertThat(pair.getPublic().getEncoded()).isEqualTo(KEY_PAIR.getPublic().getEncoded());
        byte[] data = "bus-booking".getBytes(StandardCharsets.UTF_8);
        var signer = Signature.getInstance("SHA256withRSA");
        signer.initSign(pair.getPrivate());
        signer.update(data);
        byte[] signature = signer.sign();
        var verifier = Signature.getInstance("SHA256withRSA");
        verifier.initVerify(pair.getPublic());
        verifier.update(data);
        assertThat(verifier.verify(signature)).isTrue();
        assertThat(properties().toString()).isEqualTo("JwtProperties[REDACTED]");
    }

    @Test
    void missingOrBlankKeyFailsNamingOnlyTheVariable() {
        runner.run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasStackTraceContaining("JWT_PRIVATE_KEY")
                    .hasStackTraceContaining("IllegalStateException");
        });
        for (String blank : new String[] {null, "", "   "}) {
            assertThatThrownBy(() -> properties(blank).validatedKeyPair())
                    .isInstanceOf(IllegalStateException.class).hasMessage(REQUIRED_MESSAGE).hasNoCause();
        }
    }

    @Test
    void unsetEnvironmentVariableIsReportedAsMissingNotAsBadBase64() {
        // application.properties maps jwt.private-key=${JWT_PRIVATE_KEY}. Configuration-properties binding
        // leaves an unresolvable placeholder as its literal text, so the literal reaches JwtProperties.
        assumeThat(System.getenv("JWT_PRIVATE_KEY")).isNull();
        runner.withInitializer(context -> context.getEnvironment().getPropertySources()
                        .addFirst(new MapPropertySource("unset-env", Map.of("jwt.private-key", "${JWT_PRIVATE_KEY}"))))
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure()).hasStackTraceContaining(REQUIRED_MESSAGE)
                            .hasStackTraceContaining("IllegalStateException");
                    assertThat(stackTraceOf(context.getStartupFailure())).doesNotContain(BASE64_MESSAGE);
                });
        assertThatThrownBy(() -> properties("${JWT_PRIVATE_KEY}").validatedKeyPair())
                .isInstanceOf(IllegalStateException.class).hasMessage(REQUIRED_MESSAGE).hasNoCause();
    }

    @Test
    void malformedBase64FailsWithoutDisclosingTheValue() {
        for (String invalid : new String[] {"not-a-private-key-base64-value!", PRIVATE_KEY + "\n", "MII*" + PRIVATE_KEY}) {
            assertRejected(invalid, BASE64_MESSAGE);
        }
    }

    @Test
    void nonRsaOrNonPkcs8KeysFailWithoutDisclosingTheirValues() throws Exception {
        var ec = KeyPairGenerator.getInstance("EC");
        ec.initialize(256);
        String ecKey = encode(ec.generateKeyPair().getPrivate().getEncoded());
        byte[] random = new byte[1218];
        new Random(42).nextBytes(random);
        String publicKeyGivenAsPrivate = encode(KEY_PAIR.getPublic().getEncoded());
        for (String invalid : new String[] {ecKey, encode(random), publicKeyGivenAsPrivate}) {
            assertRejected(invalid, PKCS8_MESSAGE);
        }
    }

    @Test
    void rsaKeyWithoutCrtParametersIsRejectedBecauseNoPublicKeyCanBeDerived() throws Exception {
        var crt = (RSAPrivateCrtKey) KEY_PAIR.getPrivate();
        var bare = KeyFactory.getInstance("RSA")
                .generatePrivate(new RSAPrivateKeySpec(crt.getModulus(), crt.getPrivateExponent()));
        assertThat(bare).isNotInstanceOf(RSAPrivateCrtKey.class);
        assertRejected(encode(bare.getEncoded()), PKCS8_MESSAGE);
    }

    @Test
    void rsa1024KeyIsRejectedWithoutDisclosingItsValue() {
        assertRejected(encode(rsaKeyPair(1024).getPrivate().getEncoded()), SIZE_MESSAGE);
    }

    @Test
    void rejectsZeroNegativeOrFractionalSecondTtl() {
        for (String invalid : new String[] {"0", "-1000", "999", "1001"}) {
            runner.withPropertyValues("jwt.private-key=" + PRIVATE_KEY, "jwt.expiration-ms=" + invalid)
                    .run(context -> {
                        assertThat(context).hasFailed();
                        assertThat(context.getStartupFailure()).hasStackTraceContaining("JWT_EXPIRATION_MS");
                    });
        }
    }

    @Test
    void rejectsBlankOrPaddedIssuer() {
        for (String invalid : new String[] {"", " ", " busbooking "}) {
            runner.withPropertyValues("jwt.private-key=" + PRIVATE_KEY)
                    .withInitializer(context -> context.getEnvironment().getPropertySources()
                            .addFirst(new MapPropertySource("raw-issuer", Map.of("jwt.issuer", invalid))))
                    .run(context -> {
                        assertThat(context).hasFailed();
                        assertThat(context.getStartupFailure()).hasStackTraceContaining("JWT_ISSUER");
                    });
        }
    }

    @Test
    void validDefaultsPreserveTheConfiguredDayLongTtl() {
        runner.withPropertyValues("jwt.private-key=" + PRIVATE_KEY).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(JwtService.class).issue(1L).expiresInSeconds()).isEqualTo(86400);
        });
    }

    private void assertRejected(String invalid, String message) {
        assertThatThrownBy(() -> properties(invalid).validatedKeyPair())
                .isInstanceOf(IllegalStateException.class).hasMessage(message).hasNoCause();
        // Through the Spring context too: the startup failure names the variable but never the value.
        runner.withInitializer(context -> context.getEnvironment().getPropertySources()
                        .addFirst(new MapPropertySource("raw-key", Map.of("jwt.private-key", invalid))))
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure()).hasStackTraceContaining(message);
                    assertThat(stackTraceOf(context.getStartupFailure())).doesNotContain(invalid.strip());
                });
    }

    private static String stackTraceOf(Throwable failure) {
        var writer = new java.io.StringWriter();
        failure.printStackTrace(new java.io.PrintWriter(writer));
        return writer.toString();
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(JwtProperties.class)
    static class Config {
        @Bean JwtService jwtService(JwtProperties properties) {
            return new JwtService(properties, Clock.fixed(NOW, java.time.ZoneOffset.UTC));
        }
    }
}
