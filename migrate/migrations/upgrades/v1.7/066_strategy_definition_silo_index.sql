-- 组合 02：同一纪律分仓内名次唯一。
--
-- 只约束 silo_id 非空的行。停用规则仍占原名次，不顺延。
-- 旧策略 silo_id 已回填但 rank 仍为空时，PostgreSQL 默认把 NULL 视为互不相同，允许多行。
--
-- 生产执行本脚本之前，先跑下面的只读核查。这些语句只查询，不写数据。
--
-- 确认会与唯一索引冲突的重复名次（返回空才执行）：
-- SELECT silo_id, rank, COUNT(*)
--   FROM alphafrog_strategy_definition
--  WHERE silo_id IS NOT NULL AND rank IS NOT NULL
--  GROUP BY silo_id, rank
-- HAVING COUNT(*) > 1;
--
-- 幂等说明：CREATE UNIQUE INDEX IF NOT EXISTS，重复执行不会报错。

CREATE UNIQUE INDEX IF NOT EXISTS uq_strategy_definition_silo_rank
    ON alphafrog_strategy_definition (silo_id, rank)
    WHERE silo_id IS NOT NULL;
