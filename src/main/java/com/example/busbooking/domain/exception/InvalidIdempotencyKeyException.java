package com.example.busbooking.domain.exception;

/** The Idempotency-Key header is present but does not match ^[A-Za-z0-9_-]{1,64}$. */
public class InvalidIdempotencyKeyException extends BusinessException {
    public static final String FIELD = "Idempotency-Key";

    public InvalidIdempotencyKeyException() {
        super("Must be 1-64 characters of letters, digits, '-' or '_'");
    }
}
