-- 回退 073：恢复「归档行也占名次」的唯一索引。
-- 需要人工执行。执行前先跑 migrate/ops/precheck_073_strategy_definition_silo_rank.sql，
-- 把归档行也算进去，同一分仓同一名次不能有两行。

BEGIN;

DROP INDEX IF EXISTS uq_strategy_definition_silo_rank;

CREATE UNIQUE INDEX IF NOT EXISTS uq_strategy_definition_silo_rank
    ON alphafrog_strategy_definition (silo_id, rank)
    WHERE silo_id IS NOT NULL;

COMMIT;
