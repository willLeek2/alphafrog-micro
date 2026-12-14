-- 自建组合账本：数量和价格扩到 6 位小数，交易补上类别、币种和业务日期。
-- 持仓仍由交易流水重算，本脚本只调整表结构，不改历史流水的买卖含义。
--
-- 生产执行本脚本之前，先跑下面的只读核查。这些语句只查询，不写数据。
-- 任一结果行数大于 0 时，先清理再执行本脚本。
--
-- 小数位超过 6 位：
-- SELECT 'trade' AS source, id, portfolio_id, symbol
-- FROM alphafrog_portfolio_trade
-- WHERE scale(quantity) > 6 OR scale(price) > 6 OR scale(fee) > 6 OR scale(COALESCE(slippage, 0)) > 6
-- UNION ALL
-- SELECT 'holding', id, portfolio_id, symbol
-- FROM alphafrog_portfolio_holding
-- WHERE scale(quantity) > 6 OR scale(avg_cost) > 6;
--
-- 持仓键重复（币种按即将回填的 CNY 计算）：
-- SELECT portfolio_id, symbol, symbol_type, COUNT(*)
-- FROM alphafrog_portfolio_holding
-- GROUP BY portfolio_id, symbol, symbol_type
-- HAVING COUNT(*) > 1;
--
-- 同一代码在持仓里对应多种类别，流水不能自动回填，会保持默认 stock：
-- SELECT portfolio_id, symbol, COUNT(DISTINCT symbol_type)
-- FROM alphafrog_portfolio_holding
-- GROUP BY portfolio_id, symbol
-- HAVING COUNT(DISTINCT symbol_type) > 1;
--
-- 买入后持仓已清空、代码以 .OF 结尾的旧流水。这条查询不依赖即将新增的类别列，加列之前就能对生产库只读运行。有结果时不必事先手工清理，脚本会在回填后把它们标成 fund：
-- SELECT t.id, t.portfolio_id, t.symbol
-- FROM alphafrog_portfolio_trade t
-- LEFT JOIN alphafrog_portfolio_holding h
--   ON h.portfolio_id = t.portfolio_id AND h.symbol = t.symbol
-- WHERE t.symbol ILIKE '%.OF' AND h.id IS NULL;
--
-- 持仓类别不在六类之内：
-- SELECT id, portfolio_id, symbol, symbol_type
-- FROM alphafrog_portfolio_holding
-- WHERE symbol_type NOT IN ('stock', 'etf', 'index', 'fund', 'us_stock', 'us_fund');
--
-- 同一组合里，按时间重放后出现过负持仓的流水（只看买入和卖出）：
-- WITH ordered AS (
--     SELECT portfolio_id, symbol, event_type, quantity, trade_time, id,
--            SUM(CASE WHEN event_type = 'BUY' THEN quantity
--                     WHEN event_type = 'SELL' THEN -quantity
--                     ELSE 0 END)
--              OVER (PARTITION BY portfolio_id, symbol
--                    ORDER BY trade_time, id
--                    ROWS UNBOUNDED PRECEDING) AS running_qty
--     FROM alphafrog_portfolio_trade
-- )
-- SELECT portfolio_id, symbol, id, running_qty
-- FROM ordered
-- WHERE running_qty < 0;

ALTER TABLE alphafrog_portfolio_trade
    ALTER COLUMN quantity TYPE NUMERIC(24, 6),
    ALTER COLUMN price TYPE NUMERIC(24, 6),
    ALTER COLUMN fee TYPE NUMERIC(24, 6),
    ALTER COLUMN slippage TYPE NUMERIC(24, 6);

ALTER TABLE alphafrog_portfolio_holding
    ALTER COLUMN quantity TYPE NUMERIC(24, 6),
    ALTER COLUMN avg_cost TYPE NUMERIC(24, 6);

ALTER TABLE alphafrog_portfolio_trade
    ADD COLUMN IF NOT EXISTS symbol_type VARCHAR(32) NOT NULL DEFAULT 'stock',
    ADD COLUMN IF NOT EXISTS currency VARCHAR(16) NOT NULL DEFAULT 'CNY',
    ADD COLUMN IF NOT EXISTS trade_date VARCHAR(10),
    ADD COLUMN IF NOT EXISTS updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP;

UPDATE alphafrog_portfolio_trade
SET trade_date = to_char(trade_time AT TIME ZONE 'Asia/Shanghai', 'YYYY-MM-DD')
WHERE trade_date IS NULL;

ALTER TABLE alphafrog_portfolio_trade
    ALTER COLUMN trade_date SET NOT NULL;

ALTER TABLE alphafrog_portfolio_holding
    ADD COLUMN IF NOT EXISTS currency VARCHAR(16) NOT NULL DEFAULT 'CNY';

-- 旧流水没有类别。同一代码在持仓里只对应一种类别时，用持仓类别和币种回填。
UPDATE alphafrog_portfolio_trade AS trade
SET symbol_type = holding.symbol_type,
    currency = holding.currency
FROM alphafrog_portfolio_holding AS holding
WHERE trade.portfolio_id = holding.portfolio_id
  AND trade.symbol = holding.symbol
  AND (
      SELECT COUNT(DISTINCT other.symbol_type)
      FROM alphafrog_portfolio_holding AS other
      WHERE other.portfolio_id = trade.portfolio_id
        AND other.symbol = trade.symbol
  ) = 1;

-- 持仓里已经没有对应记录、代码以 .OF 结尾、并且仍是默认 stock 的旧流水，按基金修正。
UPDATE alphafrog_portfolio_trade AS trade
SET symbol_type = 'fund'
WHERE trade.symbol_type = 'stock'
  AND trade.symbol ILIKE '%.OF'
  AND NOT EXISTS (
      SELECT 1
      FROM alphafrog_portfolio_holding AS holding
      WHERE holding.portfolio_id = trade.portfolio_id
        AND holding.symbol = trade.symbol
  );

-- 下面这条核查在脚本加列提交之后复查。有结果表示仍有 .OF 流水被标成 stock。
-- SELECT id, portfolio_id, symbol
-- FROM alphafrog_portfolio_trade
-- WHERE symbol_type = 'stock' AND symbol ILIKE '%.OF';

DO $$
DECLARE
    constraint_row record;
BEGIN
    FOR constraint_row IN
        SELECT rel.relname AS table_name, con.conname AS constraint_name
        FROM pg_constraint con
        JOIN pg_class rel ON rel.oid = con.conrelid
        WHERE rel.relname IN ('alphafrog_portfolio_trade', 'alphafrog_portfolio_holding')
          AND con.contype = 'c'
          AND pg_get_constraintdef(con.oid) ILIKE '%symbol_type%'
    LOOP
        EXECUTE format(
            'ALTER TABLE %I DROP CONSTRAINT %I',
            constraint_row.table_name,
            constraint_row.constraint_name
        );
    END LOOP;
END $$;

ALTER TABLE alphafrog_portfolio_trade
    ADD CONSTRAINT alphafrog_portfolio_trade_symbol_type_check
        CHECK (symbol_type IN ('stock', 'etf', 'index', 'fund', 'us_stock', 'us_fund'));

ALTER TABLE alphafrog_portfolio_holding
    ADD CONSTRAINT alphafrog_portfolio_holding_symbol_type_check
        CHECK (symbol_type IN ('stock', 'etf', 'index', 'fund', 'us_stock', 'us_fund'));

DELETE FROM alphafrog_portfolio_holding older
USING alphafrog_portfolio_holding newer
WHERE older.portfolio_id = newer.portfolio_id
  AND older.symbol = newer.symbol
  AND older.symbol_type = newer.symbol_type
  AND older.currency = newer.currency
  AND older.id < newer.id;

CREATE UNIQUE INDEX IF NOT EXISTS uq_portfolio_holding_symbol
    ON alphafrog_portfolio_holding (portfolio_id, symbol, symbol_type, currency);

CREATE INDEX IF NOT EXISTS idx_portfolio_trade_replay
    ON alphafrog_portfolio_trade (portfolio_id, trade_date ASC, id ASC);
