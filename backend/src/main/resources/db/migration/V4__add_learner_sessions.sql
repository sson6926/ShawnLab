ALTER TABLE lab_sessions
    ADD COLUMN lab_version_id UUID REFERENCES lab_versions(id),
    ADD COLUMN status VARCHAR(20) NOT NULL DEFAULT 'REQUESTED'
        CHECK (status IN ('REQUESTED', 'PROVISIONING', 'READY', 'RESETTING', 'FAILED', 'TERMINATING', 'TERMINATED')),
    ADD COLUMN generation BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN revision BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN expires_at TIMESTAMPTZ,
    ADD COLUMN failure_code TEXT;

CREATE UNIQUE INDEX uq_learner_active_session ON lab_sessions(user_id)
    WHERE lab_version_id IS NOT NULL AND status <> 'TERMINATED';

CREATE TABLE lab_environment_commands (
    command_id UUID PRIMARY KEY,
    session_id VARCHAR(128) NOT NULL REFERENCES lab_sessions(id),
    routing_key TEXT NOT NULL,
    body JSONB NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    published_at TIMESTAMPTZ
);
CREATE INDEX lab_environment_commands_pending ON lab_environment_commands(created_at)
    WHERE published_at IS NULL;

CREATE TABLE lab_submissions (
    id UUID PRIMARY KEY,
    session_id VARCHAR(128) NOT NULL REFERENCES lab_sessions(id),
    generation BIGINT NOT NULL CHECK (generation > 0),
    status VARCHAR(12) NOT NULL CHECK (status IN ('PENDING', 'PASSED', 'FAILED', 'ERROR')),
    lease_until TIMESTAMPTZ,
    attempt_id UUID,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp()
);
CREATE UNIQUE INDEX uq_lab_pending_submission ON lab_submissions(session_id) WHERE status = 'PENDING';
CREATE INDEX lab_submissions_pending ON lab_submissions(created_at) WHERE status = 'PENDING';
