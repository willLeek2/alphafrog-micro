-- 回退模型单价表及禁止改删触发器。
--
-- 使用方式：停服务，用 psql 执行本脚本：
--     psql -v ON_ERROR_STOP=1 -f 071_agent_model_price_down.sql
-- 必须带 ON_ERROR_STOP=1。本脚本不在自动迁移序列里，需由操作者显式执行。可重复执行。

BEGIN;

DROP TRIGGER IF EXISTS trg_agent_model_price_no_update_delete
    ON alphafrog_agent_model_price;
DROP FUNCTION IF EXISTS alphafrog_agent_model_price_guard();
DROP INDEX IF EXISTS idx_agent_model_price_model_effective;
DROP TABLE IF EXISTS alphafrog_agent_model_price;

COMMIT;
