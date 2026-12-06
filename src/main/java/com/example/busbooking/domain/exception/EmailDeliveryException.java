package com.example.busbooking.domain.exception;

/**
 * The verification email could not be delivered. {@link #isPermanent()} tells whether retrying can
 * help: permanent means the mail server rejected the recipient or the message itself (for example an
 * unknown mailbox or an invalid address), so the same message would be rejected again. Everything else,
 * including every failure the sender could not classify, is transient.
 *
 * <p>The exception carries only the simple name of the underlying exception class and the SMTP reply
 * code (0 when there was none), never the server's reply text, the address or the code, because those
 * can contain personal data.
 */
public class EmailDeliveryException extends RuntimeException {
    private final boolean permanent;
    private final String causeType;
    private final int smtpCode;

    /** A transient failure with no further detail. */
    public EmailDeliveryException() {
        this(false, "unknown", 0);
    }

    private EmailDeliveryException(boolean permanent, String causeType, int smtpCode) {
        super("Account is pending verification; email delivery failed, request a new code later");
        this.permanent = permanent;
        this.causeType = causeType == null ? "unknown" : causeType;
        this.smtpCode = smtpCode;
    }

    public static EmailDeliveryException permanent(String causeType, int smtpCode) {
        return new EmailDeliveryException(true, causeType, smtpCode);
    }

    public static EmailDeliveryException transientFailure(String causeType, int smtpCode) {
        return new EmailDeliveryException(false, causeType, smtpCode);
    }

    /** True when retrying the same message cannot succeed. */
    public boolean isPermanent() { return permanent; }

    /** Simple class name of the underlying exception that decided the classification. */
    public String causeType() { return causeType; }

    /** SMTP reply code that decided the classification, or 0 when there was none. */
    public int smtpCode() { return smtpCode; }
}
