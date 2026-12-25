-- 回退 067_strategy_current_version_fk.sql：去掉当前版本和分仓外键。
-- 需要人工执行。必须先于 061（删版本表）和 050（删分仓表）执行。
-- 幂等说明：DROP CONSTRAINT IF EXISTS，重复执行安全。

BEGIN;

ALTER TABLE alphafrog_strategy_definition
    DROP CONSTRAINT IF EXISTS fk_strategy_silo;
ALTER TABLE alphafrog_strategy_definition
    DROP CONSTRAINT IF EXISTS fk_strategy_current_version;

COMMIT;
