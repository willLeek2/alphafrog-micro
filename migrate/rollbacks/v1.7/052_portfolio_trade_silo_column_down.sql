-- 回退 052_portfolio_trade_silo_column.sql：删掉交易表和持仓表的 silo_id 列与组合外键。
-- 需要人工执行；不在自动迁移序列里，必须由操作者显式执行。
--
-- 顺序要求：
-- 1. 必须先回退 053（删掉自动补分仓的触发器和函数）。触发器还在时删掉 silo_id 列，
--    之后每一次插入都会因为触发器给不存在的 NEW.silo_id 赋值而报错。
-- 2. 建议先回退 056。即使不回退，删除 silo_id 列时数据库也会把
--    idx_portfolio_trade_replay_silo 一并删掉，只是那样删除是隐式的。
-- 3. 整个分仓升级的回退顺序要整体倒过来：057 → … → 050。
--
-- 数据说明：删列会把 silo_id 里已经回填的值一起删掉，不可恢复；
-- 交易和持仓本身不受影响。
-- 幂等说明：DROP CONSTRAINT IF EXISTS、DROP COLUMN IF EXISTS，重复执行安全。

BEGIN;

ALTER TABLE alphafrog_portfolio_trade
    DROP CONSTRAINT IF EXISTS fk_portfolio_trade_silo;

ALTER TABLE alphafrog_portfolio_holding
    DROP CONSTRAINT IF EXISTS fk_portfolio_holding_silo;

ALTER TABLE alphafrog_portfolio_trade
    DROP COLUMN IF EXISTS silo_id;

ALTER TABLE alphafrog_portfolio_holding
    DROP COLUMN IF EXISTS silo_id;

COMMIT;
