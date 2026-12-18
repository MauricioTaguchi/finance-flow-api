-- Pending work only. Purchases made before this migration must never be replayed.
CREATE TABLE notification_outbox (
    transaction_id BIGINT PRIMARY KEY REFERENCES transactions(id),
    channel VARCHAR(16) NOT NULL CHECK (channel IN ('EMAIL', 'SMS', 'PUSH')),
    attempts BIGINT DEFAULT 0 NOT NULL CHECK (attempts >= 0),
    next_attempt_at TIMESTAMP(6) WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP NOT NULL
);

CREATE INDEX ix_notification_due ON notification_outbox(next_attempt_at, transaction_id);
CREATE INDEX ix_transaction_export ON transactions(owner_id, id DESC);
