package com.example.busbooking.config;

import com.example.busbooking.security.JwtProperties;
import com.example.busbooking.security.ratelimit.AuthRateLimitProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.mock.env.MockEnvironment;

import java.util.Base64;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class SecurityProfileConfigTest {
    @ParameterizedTest
    @ValueSource(strings = {"default", "dev"})
    void nonTestProfilesResolvePasswordsFromExternalInputs(String profile) {
        var inputs = Map.of(
                "DB_PASSWORD", "fixture-db-input",
                "SMTP_PASSWORD", "fixture-smtp-input",
                "BOOTSTRAP_SUPER_ADMIN_PASSWORD", "fixture-bootstrap-input");
        var environment = config(profile, inputs);
        assertThat(environment.getProperty("spring.datasource.password")).isEqualTo(inputs.get("DB_PASSWORD"));
        assertThat(environment.getProperty("spring.mail.password")).isEqualTo(inputs.get("SMTP_PASSWORD"));
        assertThat(environment.getProperty("auth.bootstrap-super-admin.password"))
                .isEqualTo(inputs.get("BOOTSTRAP_SUPER_ADMIN_PASSWORD"));
        assertThat(environment.getProperty("auth.bootstrap-super-admin.enabled", Boolean.class)).isFalse();
    }

    @Test
    void testDatabaseCredentialIsIsolatedFromTheNonTestInput() {
        var defaults = config("test", Map.of("DB_PASSWORD", "fixture-non-test-input"));
        String testDefault = defaults.getRequiredProperty("spring.datasource.password");
        assertThat(!testDefault.isBlank() && !testDefault.equals("fixture-non-test-input")).isTrue();

        var overridden = config("test", Map.of(
                "DB_PASSWORD", "fixture-non-test-input", "TEST_DB_PASSWORD", "fixture-test-input"));
        assertThat(overridden.getProperty("spring.datasource.password")).isEqualTo("fixture-test-input");
    }

    @ParameterizedTest
    @ValueSource(strings = {"default", "dev"})
    void bindsJwtTtlAndAuthQuotasFromSeparateExternalFixtureInputs(String profile) {
        String jwtKey = keyFilledWith((byte) 1);
        String otpKey = keyFilledWith((byte) 2);
        var environment = config(profile, Map.of(
                "JWT_SECRET", jwtKey, "EMAIL_OTP_SECRET", otpKey, "JWT_EXPIRATION_MS", "91000",
                "AUTH_RATE_WINDOW_SECONDS", "37", "AUTH_RATE_MAX_KEYS", "114",
                "AUTH_RATE_REGISTER_LIMIT", "3", "AUTH_RATE_LOGIN_LIMIT", "7",
                "AUTH_RATE_VERIFY_LIMIT", "11", "AUTH_RATE_RESEND_LIMIT", "4"));
        var binder = Binder.get(environment);
        var jwt = binder.bind("jwt", JwtProperties.class).get();
        var quota = binder.bind("auth.rate-limit", AuthRateLimitProperties.class).get();

        assertThat(jwt.getExpirationMs()).isEqualTo(91_000);
        assertThat(jwt.getSecret().equals(jwtKey)).isTrue();
        String resolvedOtpKey = environment.getRequiredProperty("auth.email-otp-secret");
        assertThat(resolvedOtpKey.equals(otpKey) && !resolvedOtpKey.equals(jwt.getSecret())).isTrue();
        quota.validate();
        assertThat(quota.getWindowSeconds()).isEqualTo(37);
        assertThat(quota.getMaxKeys()).isEqualTo(114);
        assertThat(quota.quota("/api/auth/register")).isEqualTo(3);
        assertThat(quota.quota("/api/auth/login")).isEqualTo(7);
        assertThat(quota.quota("/api/auth/verify-email")).isEqualTo(11);
        assertThat(quota.quota("/api/auth/resend-verification")).isEqualTo(4);
    }

    @ParameterizedTest
    @ValueSource(strings = {"default", "dev", "test"})
    void checkedInProfilesKeepDiagnosticDisclosureOff(String profile) {
        var environment = config(profile, Map.of());
        for (String key : new String[] {"debug", "trace", "spring.jpa.show-sql",
                "spring.mail.properties.mail.debug", "spring.datasource.hikari.data-source-properties.logServerErrorDetail"}) {
            assertThat(environment.getProperty(key, Boolean.class, false)).as(key).isFalse();
        }
        for (String suffix : new String[] {"message", "binding-errors", "stacktrace"}) {
            assertThat(environment.getProperty("server.error.include-" + suffix)).as(suffix).isEqualTo("never");
        }
    }

    private static MockEnvironment config(String profile, Map<String, String> fixtureInputs) {
        // Load the real product resources with an isolated property source, without local env or services.
        var environment = new MockEnvironment().withProperty("spring.config.location", "classpath:/application.properties");
        if (!profile.equals("default")) {
            environment.setActiveProfiles(profile);
        }
        fixtureInputs.forEach(environment::setProperty);
        ConfigDataEnvironmentPostProcessor.applyTo(environment);
        return environment;
    }

    private static String keyFilledWith(byte value) {
        byte[] bytes = new byte[32];
        java.util.Arrays.fill(bytes, value);
        return Base64.getEncoder().encodeToString(bytes);
    }
}
