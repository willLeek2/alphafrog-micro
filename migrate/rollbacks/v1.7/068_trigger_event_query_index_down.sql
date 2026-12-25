-- 回退 068_trigger_event_query_index.sql：删除触发事件查询索引。
-- 需要人工执行。回退顺序：069 → 068 → 067 → 066 → 065 → 064 → 063 → 062 → 061 → 060。
-- 幂等说明：DROP INDEX IF EXISTS，重复执行安全。

BEGIN;

DROP INDEX IF EXISTS idx_strategy_trigger_event_silo_fired_checked;
DROP INDEX IF EXISTS idx_strategy_trigger_event_portfolio_checked;

COMMIT;
