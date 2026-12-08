package com.example.busbooking.config;

import com.example.busbooking.business.port.notification.EmailVerificationOutbox;
import com.example.busbooking.business.port.notification.EmailVerificationSender;
import com.example.busbooking.business.port.repository.EmailVerificationRepository;
import com.example.busbooking.business.port.security.VerificationCodeProvider;
import com.example.busbooking.business.service.EmailVerificationService;
import com.example.busbooking.notification.SmtpEmailVerificationSender;
import com.example.busbooking.outbox.JdbcEmailVerificationOutbox;
import com.example.busbooking.outbox.OutboxOtpSealer;
import com.example.busbooking.security.HmacVerificationCodeProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;

@Configuration
public class EmailVerificationConfig {
    @Bean
    public VerificationCodeProvider verificationCodeProvider(@Value("${auth.email-otp-secret}") String secret) {
        return new HmacVerificationCodeProvider(secret);
    }

    @Bean
    public OutboxOtpSealer outboxOtpSealer(@Value("${auth.email-otp-secret}") String secret) {
        return new OutboxOtpSealer(secret);
    }

    @Bean
    public EmailVerificationSender emailVerificationSender(JavaMailSender sender,
                                                           @Value("${auth.mail-from}") String from) {
        return new SmtpEmailVerificationSender(sender, from);
    }

    @Bean
    public EmailVerificationOutbox emailVerificationOutbox(
            JdbcTemplate jdbc,
            PlatformTransactionManager transactionManager,
            OutboxOtpSealer sealer,
            ObjectMapper json) {
        return new JdbcEmailVerificationOutbox(jdbc, transactionManager, sealer, json);
    }

    @Bean
    public EmailVerificationService emailVerificationService(
            EmailVerificationRepository repository,
            VerificationCodeProvider codes,
            EmailVerificationSender sender,
            EmailVerificationOutbox outbox,
            // Off unless an outbox relay and a worker run (Compose); otherwise the email would never leave the outbox.
            @Value("${auth.verification.async-outbox:false}") boolean asyncOutbox,
            Clock clock) {
        return new EmailVerificationService(repository, codes, sender, outbox, asyncOutbox, clock);
    }
}
