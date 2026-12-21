-- 回退归档版本淘汰重试表。
--
-- 使用方式：停服务，用 psql 执行：
--     psql -v ON_ERROR_STOP=1 -f 023_agent_workspace_archive_prune_down.sql
-- 必须带 ON_ERROR_STOP=1。可重复执行。

BEGIN;

DROP TABLE IF EXISTS alphafrog_agent_workspace_archive_prune;

COMMIT;
