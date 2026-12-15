CREATE TABLE labs (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    slug VARCHAR(150) NOT NULL,
    title VARCHAR(255) NOT NULL,
    description TEXT,
    difficulty VARCHAR(20) NOT NULL,
    thumbnail_url TEXT,
    status VARCHAR(20) NOT NULL DEFAULT 'DRAFT',
    created_by UUID NOT NULL REFERENCES users(id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_labs_slug UNIQUE (slug),
    CONSTRAINT chk_labs_slug CHECK (slug ~ '^[a-z0-9]+(-[a-z0-9]+)*$'),
    CONSTRAINT chk_labs_difficulty CHECK (difficulty IN ('BEGINNER', 'INTERMEDIATE', 'ADVANCED')),
    CONSTRAINT chk_labs_status CHECK (status IN ('DRAFT', 'PUBLISHED', 'ARCHIVED'))
);

CREATE TABLE lab_versions (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    lab_id UUID NOT NULL REFERENCES labs(id) ON DELETE CASCADE,
    version_number INTEGER NOT NULL CHECK (version_number > 0),
    status VARCHAR(20) NOT NULL DEFAULT 'DRAFT',
    introduction TEXT,
    environment_spec JSONB,
    duration_seconds INTEGER CHECK (duration_seconds > 0),
    idle_timeout_seconds INTEGER CHECK (idle_timeout_seconds > 0),
    created_by UUID NOT NULL REFERENCES users(id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    published_at TIMESTAMPTZ,
    CONSTRAINT uq_lab_versions_number UNIQUE (lab_id, version_number),
    CONSTRAINT chk_lab_versions_status CHECK (status IN ('DRAFT', 'PUBLISHED', 'ARCHIVED')),
    CONSTRAINT chk_lab_versions_environment CHECK (jsonb_typeof(environment_spec) = 'object')
);

CREATE UNIQUE INDEX uq_lab_published_version ON lab_versions (lab_id) WHERE status = 'PUBLISHED';
CREATE UNIQUE INDEX uq_lab_draft_version ON lab_versions (lab_id) WHERE status = 'DRAFT';

CREATE TABLE lab_steps (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    lab_version_id UUID NOT NULL REFERENCES lab_versions(id) ON DELETE CASCADE,
    step_key VARCHAR(100) NOT NULL,
    title VARCHAR(255) NOT NULL,
    instruction TEXT NOT NULL,
    hint TEXT,
    position INTEGER NOT NULL CHECK (position > 0),
    max_score INTEGER NOT NULL CHECK (max_score >= 0),
    required BOOLEAN NOT NULL DEFAULT TRUE,
    CONSTRAINT uq_lab_steps_key UNIQUE (lab_version_id, step_key),
    CONSTRAINT uq_lab_steps_position UNIQUE (lab_version_id, position) DEFERRABLE INITIALLY IMMEDIATE
);

CREATE TABLE lab_checks (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    lab_step_id UUID NOT NULL REFERENCES lab_steps(id) ON DELETE CASCADE,
    name VARCHAR(255) NOT NULL,
    checker_type VARCHAR(30) NOT NULL,
    configuration JSONB NOT NULL CHECK (jsonb_typeof(configuration) = 'object'),
    weight INTEGER NOT NULL CHECK (weight BETWEEN 0 AND 100),
    timeout_ms INTEGER NOT NULL CHECK (timeout_ms > 0),
    position INTEGER NOT NULL CHECK (position > 0),
    failure_message TEXT,
    CONSTRAINT uq_lab_checks_position UNIQUE (lab_step_id, position) DEFERRABLE INITIALLY IMMEDIATE
);
