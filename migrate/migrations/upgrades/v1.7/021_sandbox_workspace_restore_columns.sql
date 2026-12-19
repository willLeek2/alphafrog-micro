-- 同一次运行只解包一次：工作区行记下已恢复版本、恢复进行中标记和恢复租约。

ALTER TABLE alphafrog_sandbox_workspace
    ADD COLUMN IF NOT EXISTS restored_version_id UUID;

ALTER TABLE alphafrog_sandbox_workspace
    ADD COLUMN IF NOT EXISTS restore_in_progress BOOLEAN NOT NULL DEFAULT FALSE;

ALTER TABLE alphafrog_sandbox_workspace
    ADD COLUMN IF NOT EXISTS restore_lock_expires_at TIMESTAMPTZ;
