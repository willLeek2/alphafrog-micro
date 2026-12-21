-- 自建组合账本升级 001 的回退脚本。
-- 不在自动迁移序列里，必须由操作者显式执行。
--
-- 空表可以完整退回升级前的列类型和类别约束。
-- 表里已经有数据时，只有同时满足下面三条才可以执行：
-- 1. 流水的数量、价格、费用、滑点，以及持仓的数量、成本，小数位都不超过 2 位。
--    只要出现第 3 位及以后的小数，缩回 numeric(20,2) 会四舍五入丢掉尾数，脚本会中止。
-- 2. 流水和持仓都没有 us_stock、us_fund，币种只有人民币。
--    旧持仓类别只允许 stock、etf、index、fund，多出来的类别和币种退不回去。
-- 3. 升级时如果删过重复持仓行，那些行本脚本找不回来。空表没有被删的行。
--
-- 执行：psql -v ON_ERROR_STOP=1 -f 001_portfolio_v16_ledger_down.sql
-- 脚本自带事务。中途失败会整段回滚。只在升级脚本已经执行之后运行一次。

BEGIN;

-- 先锁住两张表，避免检查通过之后、缩列之前又写入更细的小数或美股记录。
LOCK TABLE alphafrog_portfolio_trade IN SHARE MODE;
LOCK TABLE alphafrog_portfolio_holding IN SHARE MODE;

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1
        FROM information_schema.columns
        WHERE table_schema = 'public'
          AND table_name = 'alphafrog_portfolio_trade'
          AND column_name = 'symbol_type'
    ) THEN
        RAISE EXCEPTION '流水表还没有 symbol_type，升级脚本尚未执行，不能回退';
    END IF;

    IF EXISTS (
        SELECT 1
        FROM alphafrog_portfolio_trade
        WHERE quantity IS DISTINCT FROM round(quantity, 2)
           OR price IS DISTINCT FROM round(price, 2)
           OR fee IS DISTINCT FROM round(fee, 2)
           OR slippage IS DISTINCT FROM round(slippage, 2)
    ) OR EXISTS (
        SELECT 1
        FROM alphafrog_portfolio_holding
        WHERE quantity IS DISTINCT FROM round(quantity, 2)
           OR avg_cost IS DISTINCT FROM round(avg_cost, 2)
    ) THEN
        RAISE EXCEPTION '存在超过 2 位小数的数量或价格，不能缩回 numeric(20,2)';
    END IF;

    IF EXISTS (
        SELECT 1
        FROM alphafrog_portfolio_trade
        WHERE symbol_type IN ('us_stock', 'us_fund')
           OR currency IS DISTINCT FROM 'CNY'
    ) OR EXISTS (
        SELECT 1
        FROM alphafrog_portfolio_holding
        WHERE symbol_type IN ('us_stock', 'us_fund')
           OR currency IS DISTINCT FROM 'CNY'
    ) THEN
        RAISE EXCEPTION '存在美股、美股基金或非人民币记录，旧结构无法保留这些值';
    END IF;
END $$;

DROP INDEX IF EXISTS uq_portfolio_holding_symbol;
DROP INDEX IF EXISTS idx_portfolio_trade_replay;

ALTER TABLE alphafrog_portfolio_trade
    DROP CONSTRAINT IF EXISTS alphafrog_portfolio_trade_symbol_type_check;

ALTER TABLE alphafrog_portfolio_holding
    DROP CONSTRAINT IF EXISTS alphafrog_portfolio_holding_symbol_type_check;

ALTER TABLE alphafrog_portfolio_trade
    DROP COLUMN IF EXISTS symbol_type,
    DROP COLUMN IF EXISTS currency,
    DROP COLUMN IF EXISTS trade_date,
    DROP COLUMN IF EXISTS updated_at;

ALTER TABLE alphafrog_portfolio_holding
    DROP COLUMN IF EXISTS currency;

ALTER TABLE alphafrog_portfolio_holding
    ADD CONSTRAINT alphafrog_portfolio_holding_symbol_type_check
        CHECK (symbol_type IN ('stock', 'etf', 'index', 'fund'));

ALTER TABLE alphafrog_portfolio_trade
    ALTER COLUMN quantity TYPE NUMERIC(20, 2),
    ALTER COLUMN price TYPE NUMERIC(20, 2),
    ALTER COLUMN fee TYPE NUMERIC(20, 2),
    ALTER COLUMN slippage TYPE NUMERIC(20, 2);

ALTER TABLE alphafrog_portfolio_holding
    ALTER COLUMN quantity TYPE NUMERIC(20, 2),
    ALTER COLUMN avg_cost TYPE NUMERIC(20, 2);

COMMIT;
