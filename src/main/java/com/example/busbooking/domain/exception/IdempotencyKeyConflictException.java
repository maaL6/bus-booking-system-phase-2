package com.example.busbooking.domain.exception;

/** The Idempotency-Key was already used by the same user for a different booking request. */
public class IdempotencyKeyConflictException extends BusinessException {
    public IdempotencyKeyConflictException() {
        super("Idempotency-Key was already used with a different request");
    }
}
