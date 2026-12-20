-- 版本数淘汰失败后留下可重试记录。归档作业成功不能丢掉这次淘汰。

CREATE TABLE IF NOT EXISTS alphafrog_agent_workspace_archive_prune (
    prune_id UUID PRIMARY KEY,
    version_id UUID NOT NULL,
    workspace_id TEXT NOT NULL,
    logical_workspace_id TEXT,
    object_key TEXT NOT NULL,
    run_id TEXT,
    lane_tag TEXT,
    status TEXT NOT NULL,
    error_text TEXT,
    attempt_count INTEGER NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE UNIQUE INDEX IF NOT EXISTS uq_awap_version
    ON alphafrog_agent_workspace_archive_prune (version_id);

CREATE INDEX IF NOT EXISTS idx_awap_status_updated
    ON alphafrog_agent_workspace_archive_prune (status, updated_at);

ALTER TABLE IF EXISTS alphafrog_agent_workspace_archive_prune
    ADD COLUMN IF NOT EXISTS lane_tag TEXT;
