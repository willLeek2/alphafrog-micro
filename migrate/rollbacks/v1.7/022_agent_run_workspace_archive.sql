ALTER TABLE alphafrog_agent_run
    DROP COLUMN IF EXISTS workspace_retained_reason;

ALTER TABLE alphafrog_agent_run
    DROP COLUMN IF EXISTS user_hidden_at;

DROP TABLE IF EXISTS alphafrog_agent_workspace_archive_job;
