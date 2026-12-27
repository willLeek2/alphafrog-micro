-- 回退 066_strategy_definition_silo_index.sql：删除 (silo_id, rank) 唯一索引。
-- 需要人工执行。幂等说明：DROP INDEX IF EXISTS，重复执行安全。

BEGIN;

DROP INDEX IF EXISTS uq_strategy_definition_silo_rank;

COMMIT;
