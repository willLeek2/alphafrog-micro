-- 组合 02：触发事件查询索引。
--
-- (portfolio_id, checked_at DESC) 用于按时间倒序列出某组合的检查结果。
-- (silo_id, fired, checked_at) 用于按分仓和是否触发筛选。
--
-- 生产执行本脚本之前，先跑下面的只读核查。这些语句只查询，不写数据。
--
-- 确认触发事件表存在：
-- SELECT to_regclass('public.alphafrog_strategy_trigger_event');
--
-- 幂等说明：CREATE INDEX IF NOT EXISTS，重复执行不会报错。

CREATE INDEX IF NOT EXISTS idx_strategy_trigger_event_portfolio_checked
    ON alphafrog_strategy_trigger_event (portfolio_id, checked_at DESC);

CREATE INDEX IF NOT EXISTS idx_strategy_trigger_event_silo_fired_checked
    ON alphafrog_strategy_trigger_event (silo_id, fired, checked_at);
