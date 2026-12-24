-- 回退 053_portfolio_silo_fill_trigger.sql：删掉自动补分仓的触发器和函数。
-- 需要人工执行；不在自动迁移序列里，必须由操作者显式执行。
--
-- 顺序要求：必须在回退 052 之前执行（052 会删掉 silo_id 列，
-- 列没了之后触发器只剩给 NEW.silo_id 赋值报错一个作用）。
-- 回退之后新插入的交易、持仓不会再自动填 silo_id，会保持 NULL。
-- 幂等说明：DROP TRIGGER IF EXISTS、DROP FUNCTION IF EXISTS，重复执行安全。

BEGIN;

DROP TRIGGER IF EXISTS trg_portfolio_trade_silo_fill
    ON alphafrog_portfolio_trade;
DROP TRIGGER IF EXISTS trg_portfolio_holding_silo_fill
    ON alphafrog_portfolio_holding;

DROP FUNCTION IF EXISTS alphafrog_portfolio_fill_silo_id();

COMMIT;
