-- 回退 084_backtest_run_calculation_rules.sql：删除运行表三列计算时副本。
-- 回退顺序：085 → 084 → 083 → 082 → 081 → 080。
--
-- 使用方式：停服务，用 psql 执行本脚本：
--     psql -v ON_ERROR_STOP=1 -f 084_backtest_run_calculation_rules_down.sql
-- 必须带 ON_ERROR_STOP=1。本脚本不在自动迁移序列里，需由操作者显式执行。可重复执行。

BEGIN;

ALTER TABLE IF EXISTS alphafrog_strategy_backtest_run
    DROP COLUMN IF EXISTS calculation_benchmark_symbol,
    DROP COLUMN IF EXISTS calculation_rebalance_rule,
    DROP COLUMN IF EXISTS calculation_rule_json;

COMMIT;
