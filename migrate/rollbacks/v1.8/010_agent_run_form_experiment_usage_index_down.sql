-- 回退平台 01 子项 A：使用上报补偿扫描的部分索引。
--
-- 使用方式：停服务，用 psql 执行：
--     psql -v ON_ERROR_STOP=1 -f 010_agent_run_form_experiment_usage_index_down.sql
-- 必须带 ON_ERROR_STOP=1。可重复执行。

BEGIN;

DROP INDEX IF EXISTS idx_agent_run_form_usage_pending;

COMMIT;
