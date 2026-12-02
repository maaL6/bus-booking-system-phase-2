SET LOCAL statement_timeout = 0;
SET LOCAL lock_timeout = '5s';

-- Transactional outbox for asynchronous notifications (e.g. email verification OTP).
-- Plaintext OTPs are never written here; payload holds authenticated ciphertext sealed with EMAIL_OTP_SECRET.
CREATE TABLE outbox_events (
    id              BIGSERIAL    PRIMARY KEY,
    event_type      VARCHAR(64)  NOT NULL,
    aggregate_type  VARCHAR(64)  NOT NULL,
    aggregate_id    BIGINT       NOT NULL,
    payload         TEXT         NOT NULL,
    status          VARCHAR(20)  NOT NULL DEFAULT 'PENDING',
    attempts        INTEGER      NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMPTZ  NOT NULL DEFAULT now(),
    last_error      VARCHAR(255),
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),
    published_at    TIMESTAMPTZ,
    CONSTRAINT ck_outbox_events_status CHECK (status IN ('PENDING', 'PUBLISHED', 'DEAD')),
    CONSTRAINT ck_outbox_events_attempts CHECK (attempts >= 0)
);

CREATE INDEX idx_outbox_events_pending
    ON outbox_events (next_attempt_at, id)
    WHERE status = 'PENDING';
