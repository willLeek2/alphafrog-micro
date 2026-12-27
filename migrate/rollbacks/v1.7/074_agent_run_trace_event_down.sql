-- 回退运行事件归档表和运行表上的轨迹不完整两列。
--
-- 使用方式：停服务，用 psql 执行本脚本：
--     psql -v ON_ERROR_STOP=1 -f 074_agent_run_trace_event_down.sql
-- 必须带 ON_ERROR_STOP=1。本脚本不在自动迁移序列里，需由操作者显式执行。可重复执行。
-- 执行前先跑 migrate/ops/precheck_074_agent_run_trace_event.sql，确认将删除的归档行和标记。

BEGIN;

SET LOCAL lock_timeout = '5s';

DROP TABLE IF EXISTS alphafrog_agent_run_trace_event;

ALTER TABLE alphafrog_agent_run
    DROP COLUMN IF EXISTS trace_incomplete_at;

ALTER TABLE alphafrog_agent_run
    DROP COLUMN IF EXISTS trace_incomplete_reason;

COMMIT;
