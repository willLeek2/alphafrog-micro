-- 回退 056_portfolio_trade_replay_index_silo.sql：删掉按分仓重放的索引。
-- 需要人工执行；不在自动迁移序列里，必须由操作者显式执行。
--
-- 本脚本只删 idx_portfolio_trade_replay_silo，不动旧索引 idx_portfolio_trade_replay。
-- 只影响查询计划，不删任何数据。
-- 幂等说明：DROP INDEX IF EXISTS，重复执行安全。

BEGIN;

DROP INDEX IF EXISTS idx_portfolio_trade_replay_silo;

COMMIT;
