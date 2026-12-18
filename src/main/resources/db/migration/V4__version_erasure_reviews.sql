ALTER TABLE erasure_requests ADD COLUMN review_version BIGINT DEFAULT 0 NOT NULL;

-- V3 retained only the latest decision. Anchor that snapshot at version 1.
UPDATE erasure_requests SET review_version = 1 WHERE status <> 'PENDING';
ALTER TABLE erasure_requests ADD CONSTRAINT ck_erasure_version CHECK (
    (status = 'PENDING' AND review_version = 0)
    OR (status <> 'PENDING' AND review_version > 0)
);

CREATE TABLE erasure_review_history (
    request_id UUID NOT NULL REFERENCES erasure_requests(id),
    review_version BIGINT NOT NULL CHECK (review_version > 0),
    status VARCHAR(32) NOT NULL,
    reviewed_by UUID NOT NULL REFERENCES auth_principals(id),
    reviewed_at TIMESTAMP(6) WITH TIME ZONE NOT NULL,
    review_on DATE,
    PRIMARY KEY (request_id, review_version),
    CONSTRAINT ck_erasure_history_decision CHECK (
        (status = 'DEFERRED' AND review_on IS NOT NULL)
        OR (status = 'READY_FOR_MANUAL_ERASURE' AND review_on IS NULL)
    )
);

INSERT INTO erasure_review_history (request_id, review_version, status, reviewed_by, reviewed_at, review_on)
SELECT id, review_version, status, reviewed_by, reviewed_at, review_on
FROM erasure_requests WHERE review_version = 1;
