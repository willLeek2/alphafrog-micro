-- 回退工作区恢复列。
--
-- 使用方式：停服务，用 psql 执行：
--     psql -v ON_ERROR_STOP=1 -f 021_sandbox_workspace_restore_columns_down.sql
-- 必须带 ON_ERROR_STOP=1。可重复执行。

BEGIN;

ALTER TABLE alphafrog_sandbox_workspace
    DROP COLUMN IF EXISTS restore_lock_expires_at;

ALTER TABLE alphafrog_sandbox_workspace
    DROP COLUMN IF EXISTS restore_in_progress;

ALTER TABLE alphafrog_sandbox_workspace
    DROP COLUMN IF EXISTS restored_version_id;

COMMIT;
