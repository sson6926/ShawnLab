CREATE TABLE IF NOT EXISTS environments (
    id text PRIMARY KEY,
    session_id text NOT NULL,
    lab_version_id text,
    spec jsonb,
    status text NOT NULL CHECK (status IN (
        'REQUESTED', 'PROVISIONING', 'READY', 'RESETTING', 'FAILED', 'TERMINATING', 'TERMINATED'
    )),
    generation bigint NOT NULL CHECK (generation >= 0),
    revision bigint NOT NULL CHECK (revision > 0),
    ttl_seconds integer,
    expires_at timestamptz,
    deadline timestamptz,
    reason text NOT NULL DEFAULT '',
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS environment_generations (
    environment_id text NOT NULL REFERENCES environments(id),
    generation bigint NOT NULL CHECK (generation > 0),
    namespace text NOT NULL UNIQUE,
    namespace_uid text,
    cleaned_at timestamptz,
    PRIMARY KEY (environment_id, generation)
);

CREATE TABLE IF NOT EXISTS environment_nodes (
    environment_id text NOT NULL,
    generation bigint NOT NULL,
    node_name text NOT NULL,
    terminal_enabled boolean NOT NULL,
    pod_name text NOT NULL,
    pod_uid text NOT NULL,
    container_name text NOT NULL,
    shell jsonb NOT NULL,
    PRIMARY KEY (environment_id, generation, node_name),
    FOREIGN KEY (environment_id, generation) REFERENCES environment_generations(environment_id, generation)
);

CREATE TABLE IF NOT EXISTS capacity_pools (
    id integer PRIMARY KEY CHECK (id = 1),
    cpu bigint NOT NULL CHECK (cpu > 0),
    memory bigint NOT NULL CHECK (memory > 0),
    pods bigint NOT NULL CHECK (pods > 0),
    labs bigint NOT NULL CHECK (labs > 0)
);

CREATE TABLE IF NOT EXISTS resource_reservations (
    environment_id text PRIMARY KEY REFERENCES environments(id),
    pool_id integer NOT NULL REFERENCES capacity_pools(id),
    cpu bigint NOT NULL,
    memory bigint NOT NULL,
    pods bigint NOT NULL,
    labs bigint NOT NULL,
    released_at timestamptz
);

CREATE TABLE IF NOT EXISTS processed_commands (
    command_id text PRIMARY KEY,
    payload_hash bytea NOT NULL,
    outcome text NOT NULL DEFAULT 'ACCEPTED',
    processed_at timestamptz NOT NULL DEFAULT now()
);
ALTER TABLE processed_commands ADD COLUMN IF NOT EXISTS environment_id text;

CREATE TABLE IF NOT EXISTS reconcile_jobs (
    environment_id text PRIMARY KEY REFERENCES environments(id),
    run_after timestamptz NOT NULL DEFAULT now(),
    attempts integer NOT NULL DEFAULT 0
);

CREATE TABLE IF NOT EXISTS outbox_events (
    event_id uuid PRIMARY KEY,
    routing_key text NOT NULL,
    payload jsonb NOT NULL,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    next_attempt_at timestamptz NOT NULL DEFAULT now(),
    attempts integer NOT NULL DEFAULT 0,
    published_at timestamptz
);

CREATE INDEX IF NOT EXISTS environments_expiration_idx ON environments(expires_at)
    WHERE status NOT IN ('TERMINATING', 'TERMINATED');
CREATE INDEX IF NOT EXISTS reconcile_due_idx ON reconcile_jobs(run_after);
CREATE INDEX IF NOT EXISTS outbox_due_idx ON outbox_events(next_attempt_at, created_at)
    WHERE published_at IS NULL;
