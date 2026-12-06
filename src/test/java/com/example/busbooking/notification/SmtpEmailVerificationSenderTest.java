package com.example.busbooking.notification;

import com.example.busbooking.domain.exception.EmailDeliveryException;
import jakarta.mail.AuthenticationFailedException;
import jakarta.mail.MessagingException;
import jakarta.mail.SendFailedException;
import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;
import org.eclipse.angus.mail.smtp.SMTPAddressFailedException;
import org.eclipse.angus.mail.smtp.SMTPSendFailedException;
import org.eclipse.angus.mail.smtp.SMTPSenderFailedException;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mail.MailAuthenticationException;
import org.springframework.mail.MailException;
import org.springframework.mail.MailParseException;
import org.springframework.mail.MailSendException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class SmtpEmailVerificationSenderTest {
    private static final String RECIPIENT = "hoang@example.com";

    @Test
    void composesEmailWithOtpAndExpiry() {
        JavaMailSender smtp = mock(JavaMailSender.class);
        var sender = new SmtpEmailVerificationSender(smtp, "noreply@example.com");
        sender.send("hoang@example.com", "012345", Instant.parse("2026-10-22T00:10:00Z"));
        var message = ArgumentCaptor.forClass(SimpleMailMessage.class);
        verify(smtp).send(message.capture());
        assertThat(message.getValue().getTo()).containsExactly("hoang@example.com");
        assertThat(message.getValue().getFrom()).isEqualTo("noreply@example.com");
        assertThat(message.getValue().getText()).contains("012345", "2026-10-22T00:10:00Z");
    }

    @Test
    void doesNotExposeSmtpDetailsOnFailure() {
        JavaMailSender smtp = mock(JavaMailSender.class);
        doThrow(new MailSendException("sensitive SMTP details"))
                .when(smtp).send(any(SimpleMailMessage.class));
        var sender = new SmtpEmailVerificationSender(smtp, "noreply@example.com");
        assertThatThrownBy(() -> sender.send("hoang@example.com", "012345", Instant.now()))
                .isInstanceOf(EmailDeliveryException.class)
                .hasMessageNotContaining("sensitive")
                .hasMessageNotContaining("012345")
                .hasNoCause();
    }

    private EmailDeliveryException failWith(MailException failure) {
        JavaMailSender smtp = mock(JavaMailSender.class);
        doThrow(failure).when(smtp).send(any(SimpleMailMessage.class));
        var sender = new SmtpEmailVerificationSender(smtp, "noreply@example.com");
        return catchThrowableOfType(EmailDeliveryException.class,
                () -> sender.send(RECIPIENT, "012345", Instant.now()));
    }

    /** What JavaMailSenderImpl throws when the server refuses a message: failedMessages, no cause. */
    private static MailSendException sendFailure(Exception failure) {
        Map<Object, Exception> failed = new LinkedHashMap<>();
        failed.put(new SimpleMailMessage(), failure);
        return new MailSendException(failed);
    }

    private static SMTPSendFailedException command(String cmd, int code) {
        return new SMTPSendFailedException(cmd, code, code + " reply", null, null, null, null);
    }

    private static MessagingException recipientRejected(int code) throws Exception {
        return new SMTPSendFailedException("RCPT TO", code, code + " <" + RECIPIENT + "> rejected",
                new SMTPAddressFailedException(new InternetAddress(RECIPIENT), "RCPT TO", code, "rejected"),
                new InternetAddress[0], new InternetAddress[0], new InternetAddress[] {new InternetAddress(RECIPIENT)});
    }

    @Test
    void recipientRejectedWithA5xxReplyIsPermanent() throws Exception {
        for (int code : new int[] {550, 551, 552, 553, 554, 501}) {
            EmailDeliveryException failure = failWith(sendFailure(recipientRejected(code)));
            assertThat(failure.isPermanent()).as("code %d", code).isTrue();
            assertThat(failure.smtpCode()).isEqualTo(code);
            assertThat(failure.causeType()).isEqualTo("SMTPSendFailedException");
        }
    }

    @Test
    void addressFailureAndMessageRefusedAre5xxPermanent() throws Exception {
        EmailDeliveryException address = failWith(sendFailure(
                new SMTPAddressFailedException(new InternetAddress(RECIPIENT), "RCPT TO", 550, "no such user")));
        assertThat(address.isPermanent()).isTrue();
        assertThat(address.smtpCode()).isEqualTo(550);
        assertThat(address.causeType()).isEqualTo("SMTPAddressFailedException");

        EmailDeliveryException refused = failWith(sendFailure(command(".", 554)));
        assertThat(refused.isPermanent()).isTrue();
        assertThat(refused.smtpCode()).isEqualTo(554);
    }

    @Test
    void permanentFailureIsFoundBehindAWrappingCauseOrNextException() throws Exception {
        MessagingException chained = new MessagingException("send failed");
        chained.setNextException(recipientRejected(550));
        EmailDeliveryException viaNext = failWith(new MailSendException("failed", chained));
        assertThat(viaNext.isPermanent()).isTrue();
        assertThat(viaNext.smtpCode()).isEqualTo(550);
    }

    @Test
    void invalidAddressIsPermanentWithoutAnSmtpCode() {
        EmailDeliveryException failure = failWith(new MailParseException(new AddressException("bad address")));
        assertThat(failure.isPermanent()).isTrue();
        assertThat(failure.smtpCode()).isZero();
        assertThat(failure.causeType()).isEqualTo("AddressException");
    }

    @Test
    void replyCodes4xxAreTransient() throws Exception {
        for (int code : new int[] {421, 450, 451, 452}) {
            EmailDeliveryException failure = failWith(sendFailure(recipientRejected(code)));
            assertThat(failure.isPermanent()).as("code %d", code).isFalse();
            assertThat(failure.smtpCode()).isEqualTo(code);
        }
    }

    @Test
    void connectionAndTimeoutFailuresAreTransient() {
        assertThat(failWith(new MailSendException("Mail server connection failed",
                new MessagingException("Could not connect to SMTP host", new ConnectException("refused"))))
                .isPermanent()).isFalse();
        assertThat(failWith(new MailSendException("timeout",
                new MessagingException("read", new SocketTimeoutException("Read timed out"))))
                .isPermanent()).isFalse();
    }

    @Test
    void authenticationFailureOfOurOwnCredentialsStaysTransient() {
        assertThat(failWith(new MailAuthenticationException(new AuthenticationFailedException("535 bad credentials")))
                .isPermanent()).isFalse();
        // A 5xx authentication reply is a configuration problem, not a verdict on the recipient.
        for (int code : new int[] {530, 534, 535, 538}) {
            assertThat(failWith(sendFailure(command("AUTH", code))).isPermanent())
                    .as("code %d", code).isFalse();
        }
    }

    @Test
    void senderAddressRejectionAndProtocolErrorsOfOurClientStayTransient() throws Exception {
        // Our own From address being refused is a configuration problem that can be fixed while messages wait.
        assertThat(failWith(sendFailure(new SMTPSenderFailedException(new InternetAddress("noreply@example.com"),
                "MAIL FROM", 550, "sender rejected"))).isPermanent()).isFalse();
        for (int code : new int[] {500, 502, 503, 504, 521}) {
            assertThat(failWith(sendFailure(command("X", code))).isPermanent())
                    .as("code %d", code).isFalse();
        }
    }

    @Test
    void mixedOrUnclassifiableFailuresAreTransient() throws Exception {
        MessagingException mixed = new MessagingException("mixed");
        mixed.setNextException(new SMTPAddressFailedException(new InternetAddress(RECIPIENT), "RCPT TO", 550, "no"));
        mixed.setNextException(new SMTPAddressFailedException(new InternetAddress("b@example.com"), "RCPT TO", 451, "later"));
        assertThat(failWith(new MailSendException("mixed", mixed)).isPermanent()).isFalse();

        assertThat(failWith(new MailSendException("opaque")).isPermanent()).isFalse();
        assertThat(failWith(new MailSendException("no code", new SendFailedException("unknown"))).isPermanent())
                .isFalse();
        assertThat(failWith(new MailParseException("cannot build message")).isPermanent()).isFalse();
    }

    @Test
    void classificationDetailsNeverContainTheAddressOrTheSmtpReplyText() throws Exception {
        EmailDeliveryException failure = failWith(sendFailure(recipientRejected(550)));
        assertThat(failure).hasNoCause().hasMessageNotContaining("example.com");
        assertThat(failure.causeType()).doesNotContain("@");
    }
}
