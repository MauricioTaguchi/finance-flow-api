-- Existing entries, including the ownerless legacy rows, keep both retry fields null.
ALTER TABLE transactions ADD COLUMN retry_key_hash VARCHAR(64);
ALTER TABLE transactions ADD COLUMN retry_channel VARCHAR(16);
ALTER TABLE transactions ADD CONSTRAINT uq_retry_per_owner UNIQUE (owner_id, retry_key_hash);
ALTER TABLE transactions ADD CONSTRAINT ck_transaction_retry CHECK (
    (retry_key_hash IS NULL AND retry_channel IS NULL)
    OR (owner_id IS NOT NULL AND retry_key_hash IS NOT NULL AND retry_channel IS NOT NULL)
);

-- One open case per account. No cascade and no automated erasure.
CREATE TABLE erasure_requests (
    id UUID PRIMARY KEY,
    owner_id UUID NOT NULL UNIQUE REFERENCES auth_principals(id),
    requested_at TIMESTAMP(6) WITH TIME ZONE NOT NULL,
    status VARCHAR(32) NOT NULL,
    reviewed_by UUID REFERENCES auth_principals(id),
    reviewed_at TIMESTAMP(6) WITH TIME ZONE,
    review_on DATE,
    CONSTRAINT ck_erasure_reviewer CHECK (reviewed_by IS NULL OR reviewed_by <> owner_id),
    CONSTRAINT ck_erasure_status CHECK (
        (status = 'PENDING' AND reviewed_by IS NULL AND reviewed_at IS NULL AND review_on IS NULL)
        OR (status = 'DEFERRED' AND reviewed_by IS NOT NULL AND reviewed_at IS NOT NULL AND review_on IS NOT NULL)
        OR (status = 'READY_FOR_MANUAL_ERASURE' AND reviewed_by IS NOT NULL AND reviewed_at IS NOT NULL AND review_on IS NULL)
    )
);
CREATE INDEX ix_erasure_review ON erasure_requests(status, review_on);
