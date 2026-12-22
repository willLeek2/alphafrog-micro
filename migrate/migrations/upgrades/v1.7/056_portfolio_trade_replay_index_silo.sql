-- 自建组合分仓 07：按分仓重放交易流水的索引。
--
-- 目的：新索引 idx_portfolio_trade_replay_silo (portfolio_id, silo_id, trade_date ASC, id ASC)
-- 服务按分仓重放：同一个组合先按分仓切开，再按业务日期和流水 id 的顺序重放。
--
-- 本版本保留旧索引 idx_portfolio_trade_replay (portfolio_id, trade_date ASC, id ASC)，
-- 本脚本不删它：不分仓的整体重放查询还在用它，等下个版本确认所有查询都切换到
-- 新索引之后，再评估是否删除。
--
-- 生产执行本脚本之前，先跑下面的只读核查。返回非空说明索引已存在，直接跳过：
-- SELECT indexname FROM pg_indexes
-- WHERE schemaname = 'public'
--   AND tablename = 'alphafrog_portfolio_trade'
--   AND indexname = 'idx_portfolio_trade_replay_silo';
--
-- 幂等说明：CREATE INDEX IF NOT EXISTS，重复执行安全。

CREATE INDEX IF NOT EXISTS idx_portfolio_trade_replay_silo
    ON alphafrog_portfolio_trade (portfolio_id, silo_id, trade_date ASC, id ASC);
