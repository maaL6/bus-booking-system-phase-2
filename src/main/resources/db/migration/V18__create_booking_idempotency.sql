SET LOCAL statement_timeout = 0;
SET LOCAL lock_timeout = '5s';

-- One row per (user, Idempotency-Key) of POST /api/bookings, written in the same transaction as the booking:
-- a business failure rolls the row back too, so the key can be retried. A concurrent request with the same
-- key waits on the uncommitted row (INSERT ... ON CONFLICT DO NOTHING) before it touches any seat.
CREATE TABLE booking_idempotency (
    user_id      BIGINT      NOT NULL REFERENCES users(id),
    idem_key     VARCHAR(64) NOT NULL,
    request_hash CHAR(64)    NOT NULL,
    booking_id   BIGINT      REFERENCES bookings(id),
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (user_id, idem_key)
);
