-- 回退账号业务角色字段与单工具调用次数表。
--
-- 使用方式：停服务，用 psql 执行本脚本：
--     psql -v ON_ERROR_STOP=1 -f 002_user_role_and_capabilities_down.sql
-- 必须带 ON_ERROR_STOP=1。本脚本不在 migrate.py 的自动迁移序列里。

BEGIN;

DROP TABLE IF EXISTS alphafrog_agent_run_tool_call_budget_operation;
DROP TABLE IF EXISTS alphafrog_agent_run_tool_call_budget;

DELETE FROM alphafrog_config_type WHERE name = 'agent-role-capabilities';

DROP INDEX IF EXISTS idx_user_role_key;

ALTER TABLE alphafrog_user DROP COLUMN IF EXISTS permission_overrides_json;
ALTER TABLE alphafrog_user DROP COLUMN IF EXISTS role_key;

COMMIT;
