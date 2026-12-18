ALTER TABLE lab_sessions
    ADD COLUMN created_at timestamptz,
    ADD COLUMN ended_at timestamptz,
    ADD COLUMN ready_at timestamptz,
    ADD COLUMN termination_started_at timestamptz,
    ADD COLUMN reset_command_id uuid REFERENCES lab_environment_commands(command_id),
    ADD COLUMN reset_requested_at timestamptz,
    ADD COLUMN reset_checked_at timestamptz,
    ADD COLUMN reset_expected_generation bigint,
    ADD COLUMN reset_failure_code text;

UPDATE lab_sessions s SET created_at = c.created_at
FROM (SELECT session_id, min(created_at) AS created_at FROM lab_environment_commands
      WHERE routing_key='environment.provision.requested' GROUP BY session_id) c
WHERE s.id=c.session_id;

ALTER TABLE lab_sessions ALTER COLUMN created_at SET DEFAULT clock_timestamp();

ALTER TABLE lab_submissions ADD COLUMN completed_at timestamptz,
    ADD COLUMN failure_code text,
    ADD COLUMN checks jsonb NOT NULL DEFAULT '[]';

CREATE INDEX lab_sessions_history ON lab_sessions(user_id, created_at DESC NULLS LAST, id DESC)
    WHERE lab_version_id IS NOT NULL;
CREATE INDEX lab_sessions_pending_reset ON lab_sessions(reset_requested_at)
    WHERE reset_command_id IS NOT NULL;
CREATE INDEX lab_submissions_history ON lab_submissions(session_id,created_at DESC,id DESC);
