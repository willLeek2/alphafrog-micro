-- 回退 063_strategy_trigger_event.sql：删除触发事件表。
-- 需要人工执行。必须先回退 068 删索引。表数据不可恢复。
-- 幂等说明：DROP TABLE IF EXISTS，重复执行安全。

BEGIN;

DROP TABLE IF EXISTS alphafrog_strategy_trigger_event;

COMMIT;
