-- 回退 062_strategy_target_group_percent.sql：去掉目标组列和组内唯一索引。
-- 需要人工执行。百分比转换不能安全还原（无法区分原本就是百分比的行），本脚本不把数值除以 100。
-- 幂等说明：DROP INDEX / DROP COLUMN IF EXISTS，重复执行安全。

BEGIN;

DROP INDEX IF EXISTS uq_strategy_target_group_symbol;

ALTER TABLE alphafrog_strategy_target
    DROP CONSTRAINT IF EXISTS chk_strategy_target_group;

ALTER TABLE alphafrog_strategy_target
    DROP COLUMN IF EXISTS target_group;

COMMIT;
