-- 回退 057_portfolio_cash_flow_table.sql：删除现金流表 alphafrog_portfolio_cash_flow。
-- 需要人工执行；不在自动迁移序列里，必须由操作者显式执行。
--
-- 顺序要求：本脚本在 058 的回退之后执行（058 回退只删迁移补记的现金流水）。整个分仓升级的回退顺序要整体倒过来：
-- 058 → 057 → 056 → 055 → 054 → 053 → 052 → 051 → 050。
--
-- 数据说明：DROP TABLE 会把已经写入的现金流记录一起删掉，不可恢复，
-- 回退前先把需要保留的数据导出。
-- 幂等说明：DROP TABLE IF EXISTS，重复执行安全。

BEGIN;

DROP TABLE IF EXISTS alphafrog_portfolio_cash_flow;

COMMIT;
