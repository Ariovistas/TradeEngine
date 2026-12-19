-- 1.0: verified state snapshots (C10), relay progress for projections (C11/C12) and
-- participant token rotation and revocation (C17). Journal tables stay insert-only.

CREATE TABLE snapshots (
    run_id        VARCHAR(40)  NOT NULL REFERENCES runs (run_id),
    seq           BIGINT       NOT NULL CHECK (seq >= 0),
    last_hash     VARCHAR(64)  NOT NULL,
    state_digest  VARCHAR(64)  NOT NULL,
    sha256        VARCHAR(64)  NOT NULL,
    body          TEXT         NOT NULL,
    created_at    TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (run_id, seq)
);

-- One row per downstream consumer: how far it has applied the journal and whether it stopped.
CREATE TABLE projection_heads (
    run_id        VARCHAR(40)  NOT NULL REFERENCES runs (run_id),
    consumer      VARCHAR(40)  NOT NULL,
    applied_seq   BIGINT       NOT NULL DEFAULT 0,
    applied_hash  VARCHAR(64),
    status        VARCHAR(16)  NOT NULL DEFAULT 'OK',
    detail        VARCHAR(200),
    updated_at    TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (run_id, consumer)
);

ALTER TABLE participants ADD COLUMN revoked_at TIMESTAMP;
ALTER TABLE participants ADD COLUMN rotated_at TIMESTAMP;
ALTER TABLE outbox ADD COLUMN last_error VARCHAR(200);
CREATE INDEX outbox_pending ON outbox (sent_at, run_id, seq);
