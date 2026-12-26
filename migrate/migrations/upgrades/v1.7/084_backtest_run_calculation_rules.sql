-- 回测运行表补计算时规则副本。创建运行时从当时策略和组合复制，不进入现有 input_version。
-- Java 写入时把 null 归一成空字符串；迁移前旧行保持 SQL NULL，表示没有冻结。
-- 现有完成/失败更新不得改写这三列。
--
-- 生产执行前只读核查：
-- SELECT to_regclass('public.alphafrog_strategy_backtest_run');

ALTER TABLE alphafrog_strategy_backtest_run
    ADD COLUMN IF NOT EXISTS calculation_rule_json TEXT,
    ADD COLUMN IF NOT EXISTS calculation_rebalance_rule TEXT,
    ADD COLUMN IF NOT EXISTS calculation_benchmark_symbol VARCHAR(32);

COMMENT ON COLUMN alphafrog_strategy_backtest_run.calculation_rule_json IS
    '创建运行当时策略 rule_json 的文本副本。空字符串表示当时为空；SQL NULL 表示迁移前旧行未冻结。';
COMMENT ON COLUMN alphafrog_strategy_backtest_run.calculation_rebalance_rule IS
    '创建运行当时策略 rebalance_rule 的副本。';
COMMENT ON COLUMN alphafrog_strategy_backtest_run.calculation_benchmark_symbol IS
    '创建运行当时组合 benchmark_symbol 的副本。';
