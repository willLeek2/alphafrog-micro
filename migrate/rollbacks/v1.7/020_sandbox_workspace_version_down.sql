-- 回退沙箱工作区归档版本表。
--
-- 使用方式：停服务，用 psql 执行：
--     psql -v ON_ERROR_STOP=1 -f 020_sandbox_workspace_version_down.sql
-- 必须带 ON_ERROR_STOP=1。可重复执行。

BEGIN;

DROP TABLE IF EXISTS alphafrog_sandbox_workspace_version;

COMMIT;
