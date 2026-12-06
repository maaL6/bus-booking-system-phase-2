package com.example.busbooking.notification;

import com.example.busbooking.business.port.notification.EmailVerificationSender;
import com.example.busbooking.domain.exception.EmailDeliveryException;
import jakarta.mail.MessagingException;
import jakarta.mail.internet.AddressException;
import org.eclipse.angus.mail.smtp.SMTPAddressFailedException;
import org.eclipse.angus.mail.smtp.SMTPSendFailedException;
import org.eclipse.angus.mail.smtp.SMTPSenderFailedException;
import org.springframework.mail.MailException;
import org.springframework.mail.MailSendException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

public final class SmtpEmailVerificationSender implements EmailVerificationSender {
    /**
     * 5xx replies that say something about this client or the server, not about the recipient or the
     * message: syntax/command errors (500, 502, 503, 504), "service not available" (521) and the
     * authentication replies (530, 534, 535, 538). Fixing the configuration can make them succeed.
     */
    private static final Set<Integer> NOT_ABOUT_THE_MESSAGE = Set.of(500, 502, 503, 504, 521, 530, 534, 535, 538);

    private final JavaMailSender sender;
    private final String from;

    public SmtpEmailVerificationSender(JavaMailSender sender, String from) {
        this.sender = sender;
        this.from = from;
    }

    @Override
    public void send(String email, String code, Instant expiresAt) {
        SimpleMailMessage message = new SimpleMailMessage();
        message.setFrom(from);
        message.setTo(email);
        message.setSubject("Xác minh email — Bus Booking");
        message.setText("Mã xác minh email của bạn: " + code
                + "\nMã có hiệu lực trong 10 phút, đến " + expiresAt
                + " (UTC).\nKhông chia sẻ mã này với người khác."
                + "\nNếu bạn không đăng ký, hãy bỏ qua email này.");
        try { sender.send(message); }
        catch (MailException failure) {
            // Do not propagate SMTP details that may contain addresses, credentials or message body:
            // only the class name and the SMTP reply code of the deciding cause survive.
            throw classify(failure);
        }
    }

    /**
     * Permanent only when the server answered with a 5xx reply about the recipient or the message (or the
     * address is syntactically invalid) and nothing in the failure points the other way. A 4xx reply, a
     * rejected sender address or authentication (our own configuration), a connection failure, a timeout
     * or anything unrecognised is transient, so an unclassifiable failure keeps being retried.
     */
    static EmailDeliveryException classify(MailException failure) {
        List<Finding> findings = new ArrayList<>();
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        collect(failure, seen, findings);
        for (Finding finding : findings) {
            if (!finding.permanent()) {
                return EmailDeliveryException.transientFailure(finding.type(), finding.code());
            }
        }
        if (!findings.isEmpty()) {
            Finding first = findings.get(0);
            return EmailDeliveryException.permanent(first.type(), first.code());
        }
        return EmailDeliveryException.transientFailure(rootType(failure), 0);
    }

    private record Finding(String type, int code, boolean permanent) { }

    private static void collect(Throwable node, Set<Throwable> seen, List<Finding> findings) {
        if (node == null || !seen.add(node)) { return; }
        if (node instanceof SMTPAddressFailedException address) {
            findings.add(replyFinding(node, address.getReturnCode()));
        } else if (node instanceof SMTPSendFailedException command) {
            findings.add(replyFinding(node, command.getReturnCode()));
        } else if (node instanceof SMTPSenderFailedException rejectedSender) {
            // Our own From address was refused: a configuration problem, not a verdict on the recipient.
            findings.add(new Finding(typeOf(node), rejectedSender.getReturnCode(), false));
        } else if (node instanceof AddressException) {
            findings.add(new Finding(typeOf(node), 0, true));
        }
        collect(node.getCause(), seen, findings);
        if (node instanceof MessagingException messaging) {
            collect(messaging.getNextException(), seen, findings);
        }
        if (node instanceof MailSendException mailSend) {
            for (Exception each : mailSend.getMessageExceptions()) { collect(each, seen, findings); }
        }
    }

    private static Finding replyFinding(Throwable node, int code) {
        boolean permanent = code >= 500 && code <= 599 && !NOT_ABOUT_THE_MESSAGE.contains(code);
        return new Finding(typeOf(node), code, permanent);
    }

    private static String rootType(Throwable failure) {
        Throwable root = failure;
        for (int depth = 0; root.getCause() != null && root.getCause() != root && depth < 20; depth++) {
            root = root.getCause();
        }
        return typeOf(root);
    }

    private static String typeOf(Throwable node) { return node.getClass().getSimpleName(); }
}
