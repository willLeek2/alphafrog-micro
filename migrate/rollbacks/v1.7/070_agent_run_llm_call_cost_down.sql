-- 回退模型调用成本明细表。
--
-- 使用方式：停服务，用 psql 执行本脚本：
--     psql -v ON_ERROR_STOP=1 -f 070_agent_run_llm_call_cost_down.sql
-- 必须带 ON_ERROR_STOP=1。本脚本不在自动迁移序列里，需由操作者显式执行。可重复执行。

BEGIN;

DROP INDEX IF EXISTS idx_agent_llm_call_cost_request;
DROP INDEX IF EXISTS idx_agent_llm_call_cost_called_cleanup;
DROP INDEX IF EXISTS idx_agent_llm_call_cost_model_called;
DROP INDEX IF EXISTS idx_agent_llm_call_cost_user_called;
DROP INDEX IF EXISTS idx_agent_llm_call_cost_run_called;
DROP INDEX IF EXISTS uq_agent_llm_call_cost_run_request;
DROP TABLE IF EXISTS alphafrog_agent_run_llm_call_cost;

COMMIT;
