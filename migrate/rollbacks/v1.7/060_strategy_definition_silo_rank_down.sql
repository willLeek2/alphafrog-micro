-- 回退 060_strategy_definition_silo_rank.sql：去掉策略定义新增列。
-- 需要人工执行。必须先回退 069 注释、067 外键、066 唯一索引、065 回填。
-- 幂等说明：DROP COLUMN IF EXISTS，重复执行安全。

BEGIN;

ALTER TABLE alphafrog_strategy_definition
    DROP COLUMN IF EXISTS current_version_id,
    DROP COLUMN IF EXISTS enabled,
    DROP COLUMN IF EXISTS rank,
    DROP COLUMN IF EXISTS silo_id;

COMMIT;
