-- 组合 02：回测运行表增加 rule_snapshot_json，保存发起回测时的规则快照。
--
-- 组合 03 已增加 frozen_input_json。本列由组合 02 添加，允许为空。
--
-- 生产执行本脚本之前，先跑下面的只读核查。这些语句只查询，不写数据。
--
-- 确认回测表存在：
-- SELECT to_regclass('public.alphafrog_strategy_backtest_run');
--
-- 确认本列还不存在：
-- SELECT column_name FROM information_schema.columns
--  WHERE table_name = 'alphafrog_strategy_backtest_run'
--    AND column_name = 'rule_snapshot_json';
--
-- 幂等说明：ADD COLUMN IF NOT EXISTS，重复执行不会报错。

ALTER TABLE alphafrog_strategy_backtest_run
    ADD COLUMN IF NOT EXISTS rule_snapshot_json JSONB;
