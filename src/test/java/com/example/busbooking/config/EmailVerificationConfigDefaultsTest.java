package com.example.busbooking.config;

import com.example.busbooking.business.port.repository.EmailVerificationRepository;
import com.example.busbooking.business.service.EmailVerificationService;
import com.example.busbooking.domain.model.User;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.PropertySourcesPropertyResolver;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.support.PropertiesLoaderUtils;
import org.springframework.core.env.PropertiesPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.when;

/**
 * A plain local run (no worker profile, no relay) must send the verification email synchronously.
 * The async outbox path only delivers when an outbox relay and a worker run, so it must be opt-in.
 */
class EmailVerificationConfigDefaultsTest {

    private static final String TEST_SECRET = "Zml4ZWQtdGVzdC1vbmx5LW90cC1rZXktMzItYnl0ZXM=";

    @Test
    void applicationPropertiesDefaultsKeepTheSynchronousSenderWhenNoRelayRuns() throws Exception {
        Properties defaults = PropertiesLoaderUtils.loadProperties(new ClassPathResource("application.properties"));
        MutablePropertySources sources = new MutablePropertySources();
        // Only the file itself: no OS environment, so every ${VAR:default} resolves to its default.
        sources.addFirst(new PropertiesPropertySource("application.properties", defaults));
        PropertySourcesPropertyResolver resolver = new PropertySourcesPropertyResolver(sources);
        resolver.setIgnoreUnresolvableNestedPlaceholders(true);

        assertThat(resolver.getProperty("app.outbox.relay.enabled")).isEqualTo("false");
        assertThat(resolver.getProperty("app.worker.enabled")).isEqualTo("false");
        assertThat(resolver.getProperty("auth.verification.async-outbox"))
                .as("async outbox must default to off while the relay and worker default to off")
                .isEqualTo("false");
    }

    @Test
    void configWithoutTheAsyncPropertySendsTheEmailDuringRegistration() {
        JavaMailSender mail = mock(JavaMailSender.class);
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        EmailVerificationRepository repository = mock(EmailVerificationRepository.class);
        User saved = new User(7L, "Local Run", "local.run@example.com", "hash", null, null, null, null, null);
        when(repository.createPending(any(), any(), any(), any())).thenReturn(saved);

        new ApplicationContextRunner()
                .withUserConfiguration(EmailVerificationConfig.class)
                .withPropertyValues("auth.email-otp-secret=" + TEST_SECRET, "auth.mail-from=noreply@example.com")
                .withBean(JavaMailSender.class, () -> mail)
                .withBean(JdbcTemplate.class, () -> jdbc)
                .withBean(PlatformTransactionManager.class, () -> mock(PlatformTransactionManager.class))
                .withBean(ObjectMapper.class, () -> JsonMapper.builder().build())
                .withBean(EmailVerificationRepository.class, () -> repository)
                .withBean(Clock.class, () -> Clock.fixed(Instant.parse("2026-12-03T10:00:00Z"), ZoneOffset.UTC))
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    User pending = new User(null, "Local Run", "local.run@example.com", "hash", null, null, null, null, null);
                    context.getBean(EmailVerificationService.class).register(pending);

                    verify(mail).send(any(SimpleMailMessage.class));
                    verify(jdbc, never()).update(anyString(), any(Object[].class));
                });
    }
}
