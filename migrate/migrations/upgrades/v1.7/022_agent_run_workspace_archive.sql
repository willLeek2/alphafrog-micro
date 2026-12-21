-- 运行侧待归档快照，以及用户删除未归档运行时的软隐藏与未清理原因。

CREATE TABLE IF NOT EXISTS alphafrog_agent_workspace_archive_job (
    job_id UUID PRIMARY KEY,
    run_id TEXT NOT NULL,
    user_id TEXT NOT NULL,
    completed_at TIMESTAMPTZ NOT NULL,
    terminal_status TEXT NOT NULL,
    parent_version_id UUID,
    object_key TEXT,
    version_id UUID,
    status TEXT NOT NULL,
    error_text TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE UNIQUE INDEX IF NOT EXISTS uq_awaj_run_completed
    ON alphafrog_agent_workspace_archive_job (run_id, completed_at);

CREATE INDEX IF NOT EXISTS idx_awaj_status_updated
    ON alphafrog_agent_workspace_archive_job (status, updated_at);

ALTER TABLE alphafrog_agent_run
    ADD COLUMN IF NOT EXISTS user_hidden_at TIMESTAMPTZ;

ALTER TABLE alphafrog_agent_run
    ADD COLUMN IF NOT EXISTS workspace_retained_reason TEXT;
