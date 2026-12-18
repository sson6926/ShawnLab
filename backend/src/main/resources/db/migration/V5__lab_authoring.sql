ALTER TABLE lab_versions
    ADD COLUMN edit_revision bigint NOT NULL DEFAULT 1,
    ADD COLUMN authoring_content jsonb;

CREATE TABLE lab_admin_audit (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    actor_user_id uuid NOT NULL REFERENCES users(id),
    action text NOT NULL,
    target_id text NOT NULL,
    occurred_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    request_id text
);
