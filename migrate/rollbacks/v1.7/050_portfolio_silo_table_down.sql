-- 回退 050_portfolio_silo_table.sql：删除分仓表 alphafrog_portfolio_silo。
-- 需要人工执行；不在自动迁移序列里，必须由操作者显式执行。
--
-- 顺序要求：本脚本必须最后执行。整个分仓升级的回退顺序要整体倒过来：
-- 057 → 056 → 055 → 054 → 053 → 052 → 051 → 050。
-- 原因：交易表和持仓表（052 加的组合外键 fk_portfolio_trade_silo、
-- fk_portfolio_holding_silo）以及现金流表（057 的组合外键 fk_portfolio_cash_flow_silo）
-- 都引用本表。这些引用还在时直接 DROP TABLE 会报依赖错误；
-- 必须先回退 057 删掉现金流表、再回退 052 删掉两张表的 silo_id 列和外键，本表才删得掉。
--
-- 数据说明：DROP TABLE 会把分仓记录连同 payload 一起删掉，不可恢复，
-- 回退前先确认数据已导出或不再需要。
-- 幂等说明：DROP TABLE IF EXISTS，重复执行安全。

BEGIN;

DROP TABLE IF EXISTS alphafrog_portfolio_silo;

COMMIT;
