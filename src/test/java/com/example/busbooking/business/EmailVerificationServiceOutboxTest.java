package com.example.busbooking.business;

import com.example.busbooking.business.port.notification.EmailVerificationOutbox;
import com.example.busbooking.business.port.notification.EmailVerificationSender;
import com.example.busbooking.business.port.repository.EmailVerificationRepository;
import com.example.busbooking.business.port.security.VerificationCodeProvider;
import com.example.busbooking.business.service.EmailVerificationService;
import com.example.busbooking.domain.enums.RoleName;
import com.example.busbooking.domain.enums.UserStatus;
import com.example.busbooking.domain.exception.VerificationRateLimitException;
import com.example.busbooking.domain.model.Role;
import com.example.busbooking.domain.model.User;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class EmailVerificationServiceOutboxTest {

    private final EmailVerificationRepository repository = Mockito.mock(EmailVerificationRepository.class);
    private final VerificationCodeProvider codes = Mockito.mock(VerificationCodeProvider.class);
    private final EmailVerificationSender sender = Mockito.mock(EmailVerificationSender.class);
    private final EmailVerificationOutbox outbox = Mockito.mock(EmailVerificationOutbox.class);
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-03T10:00:00Z"), ZoneOffset.UTC);

    @Test
    void registerEnqueuesOutboxInTransactionWithoutCallingSyncSmtpSender() {
        EmailVerificationService service = new EmailVerificationService(repository, codes, sender, outbox, true, clock);
        User pending = new User(null, "Test User", "u@example.com", "hash", "0901234567",
                new Role(1L, RoleName.USER), UserStatus.ACTIVE, false, null, null);
        User saved = new User(15L, "Test User", "u@example.com", "hash", "0901234567",
                new Role(1L, RoleName.USER), UserStatus.ACTIVE, false, null, null);

        when(codes.generate()).thenReturn("123456");
        when(codes.digest("u@example.com", "123456")).thenReturn("digest-hex");
        when(outbox.runInTransaction(any())).thenAnswer(inv -> ((Supplier<?>) inv.getArgument(0)).get());
        when(repository.createPending(eq(pending), eq("digest-hex"), any(), any())).thenReturn(saved);

        User result = service.register(pending);

        assertThat(result).isEqualTo(saved);
        verify(outbox).enqueue(eq("UserRegistered"), eq(15L), eq("u@example.com"), eq("123456"),
                eq(Instant.parse("2026-12-03T10:10:00Z")));
        verifyNoInteractions(sender);
    }

    @Test
    void resendEnqueuesWhenReplacedAndEnforcesCooldown() {
        EmailVerificationService service = new EmailVerificationService(repository, codes, sender, outbox, true, clock);
        when(codes.generate()).thenReturn("654321");
        when(codes.digest("u@example.com", "654321")).thenReturn("digest-2");
        when(outbox.runInTransaction(any())).thenAnswer(inv -> ((Supplier<?>) inv.getArgument(0)).get());
        when(repository.replaceAndIdentify(eq("u@example.com"), eq("digest-2"), any(), any(), any()))
                .thenReturn(new EmailVerificationRepository.ResendOutcome(EmailVerificationRepository.ResendResult.REPLACED, 15L))
                .thenReturn(new EmailVerificationRepository.ResendOutcome(EmailVerificationRepository.ResendResult.TOO_SOON, null));

        service.resend("U@Example.com");
        verify(outbox).enqueue(eq("VerificationRequested"), eq(15L), eq("u@example.com"), eq("654321"),
                eq(Instant.parse("2026-12-03T10:10:00Z")));

        assertThatThrownBy(() -> service.resend("u@example.com"))
                .isInstanceOf(VerificationRateLimitException.class);
        verifyNoInteractions(sender);
    }
}
