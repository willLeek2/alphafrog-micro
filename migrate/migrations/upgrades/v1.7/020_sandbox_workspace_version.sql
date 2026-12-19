-- 沙箱工作区归档版本表。不改现有工作区表约束。

CREATE TABLE IF NOT EXISTS alphafrog_sandbox_workspace_version (
    version_id UUID PRIMARY KEY,
    logical_workspace_id UUID NOT NULL,
    workspace_id UUID NOT NULL,
    run_id TEXT NOT NULL,
    user_id TEXT NOT NULL,
    workspace_generation TEXT NOT NULL,
    parent_version_id UUID,
    object_key TEXT NOT NULL,
    archive_sha256 TEXT NOT NULL,
    archive_size_bytes BIGINT NOT NULL CHECK (archive_size_bytes >= 0),
    file_count INTEGER NOT NULL CHECK (file_count >= 0),
    status TEXT NOT NULL,
    terminal_status TEXT NOT NULL,
    completed_at TIMESTAMPTZ NOT NULL,
    idempotency_key TEXT NOT NULL,
    source_task_id UUID,
    reject_reason TEXT,
    soft_limit_exceeded BOOLEAN NOT NULL DEFAULT FALSE,
    skipped_entries JSONB NOT NULL DEFAULT '[]'::jsonb,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    last_used_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    expires_at TIMESTAMPTZ
);

CREATE UNIQUE INDEX IF NOT EXISTS uq_sbwv_idempotency
    ON alphafrog_sandbox_workspace_version (idempotency_key);

CREATE UNIQUE INDEX IF NOT EXISTS uq_sbwv_run_completed
    ON alphafrog_sandbox_workspace_version (run_id, completed_at);

CREATE UNIQUE INDEX IF NOT EXISTS uq_sbwv_object_key
    ON alphafrog_sandbox_workspace_version (object_key);

CREATE INDEX IF NOT EXISTS idx_sbwv_logical_created
    ON alphafrog_sandbox_workspace_version (logical_workspace_id, created_at DESC, version_id DESC);

CREATE INDEX IF NOT EXISTS idx_sbwv_parent
    ON alphafrog_sandbox_workspace_version (parent_version_id);

CREATE INDEX IF NOT EXISTS idx_sbwv_expires
    ON alphafrog_sandbox_workspace_version (expires_at);

ALTER TABLE IF EXISTS alphafrog_sandbox_workspace_version
    ADD COLUMN IF NOT EXISTS soft_limit_exceeded BOOLEAN NOT NULL DEFAULT FALSE;

ALTER TABLE IF EXISTS alphafrog_sandbox_workspace_version
    ADD COLUMN IF NOT EXISTS skipped_entries JSONB NOT NULL DEFAULT '[]'::jsonb;
