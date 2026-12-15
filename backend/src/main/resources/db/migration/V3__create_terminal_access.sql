CREATE TABLE lab_sessions (
    id VARCHAR(128) PRIMARY KEY,
    user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    environment_id VARCHAR(128) NOT NULL UNIQUE,
    revoked_at TIMESTAMPTZ
);

CREATE TABLE terminal_tickets (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    session_id VARCHAR(128) NOT NULL REFERENCES lab_sessions(id) ON DELETE CASCADE,
    user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    environment_id VARCHAR(128) NOT NULL,
    generation BIGINT NOT NULL CHECK (generation > 0),
    node VARCHAR(32) NOT NULL,
    issued_at TIMESTAMPTZ NOT NULL DEFAULT date_trunc('second', statement_timestamp()),
    expires_at TIMESTAMPTZ NOT NULL DEFAULT date_trunc('second', statement_timestamp()) + INTERVAL '30 seconds',
    consumed_at TIMESTAMPTZ
);

CREATE INDEX terminal_tickets_expires_idx ON terminal_tickets(expires_at);
