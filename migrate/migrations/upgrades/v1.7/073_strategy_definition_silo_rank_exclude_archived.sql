-- 纪律分仓名次唯一索引改为不包含已归档行，归档后该名次可以再分配给未归档规则。
-- 停用（enabled = false）的规则仍占名次，不顺延。
--
-- 归档行仍保留原来的 rank 值，但不再进入本索引。以后如果增加「取消归档」，
-- 必须先检查同一分仓里未归档规则是否已占用该名次，占用时不能直接恢复。
--
-- 生产执行本脚本之前，先跑下面的只读核查。这些语句只查询，不写数据。
-- 旧索引已经禁止未归档行之间的重复名次，这条查询预期返回空：
-- SELECT silo_id, rank, COUNT(*)
--   FROM alphafrog_strategy_definition
--  WHERE silo_id IS NOT NULL AND rank IS NOT NULL AND status != 'archived'
--  GROUP BY silo_id, rank
-- HAVING COUNT(*) > 1;
--
-- 回退前的预检查（把归档行也算进去）见 migrate/ops/precheck_073_strategy_definition_silo_rank.sql。
-- 回退脚本：migrate/rollbacks/v1.7/073_strategy_definition_silo_rank_exclude_archived_down.sql。

DROP INDEX IF EXISTS uq_strategy_definition_silo_rank;

CREATE UNIQUE INDEX IF NOT EXISTS uq_strategy_definition_silo_rank
    ON alphafrog_strategy_definition (silo_id, rank)
    WHERE silo_id IS NOT NULL AND status != 'archived';
