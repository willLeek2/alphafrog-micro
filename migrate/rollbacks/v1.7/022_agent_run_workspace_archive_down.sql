-- 回退运行侧归档快照表与运行隐藏列。
--
-- 使用方式：停服务，用 psql 执行：
--     psql -v ON_ERROR_STOP=1 -f 022_agent_run_workspace_archive_down.sql
-- 必须带 ON_ERROR_STOP=1。可重复执行。

BEGIN;

ALTER TABLE alphafrog_agent_run
    DROP COLUMN IF EXISTS workspace_retained_reason;

ALTER TABLE alphafrog_agent_run
    DROP COLUMN IF EXISTS user_hidden_at;

DROP TABLE IF EXISTS alphafrog_agent_workspace_archive_job;

COMMIT;
