-- 回退 084_backtest_run_calculation_rules.sql：删除运行表三列计算时副本。
-- 回退顺序：085 → 084 → 083 → 082 → 081 → 080。

BEGIN;

ALTER TABLE IF EXISTS alphafrog_strategy_backtest_run
    DROP COLUMN IF EXISTS calculation_benchmark_symbol,
    DROP COLUMN IF EXISTS calculation_rebalance_rule,
    DROP COLUMN IF EXISTS calculation_rule_json;

COMMIT;
