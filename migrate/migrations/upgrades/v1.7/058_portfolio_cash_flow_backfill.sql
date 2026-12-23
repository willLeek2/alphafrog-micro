-- 自建组合分仓 09：给存量成交补现金流水，并补一条期初入金。
--
-- 目的：迁移之后现金余额 = 现金流水按业务日期累计。存量组合只有历史成交、没有现金流水，
-- 不补的话现金余额是 0：迁移后第一笔手工买入会被判「现金不足」拒绝，而用户无论怎么入金
-- 都补不回历史买入花掉的钱（历史成交永远不扣现金），估值里的净值也会把历史成本漏掉。
-- 所以本脚本做两件事：
--   1. 每一笔还没有现金流水的买入、卖出，补一条 source = TRADE 的现金流水，
--      方向按买卖（买入 CASH_OUT、卖出 CASH_IN），金额 = 数量 × 成交价，业务日期 = 成交日期，
--      并挂到那笔成交上（修改、删除成交时和迁移后的成交一样处理）。
--   2. 每个组合、分仓、币种各补最多一条 source = DEPOSIT 的期初入金，金额等于历史成交现金曲线
--      按日期累计时出现过的最大缺口，业务日期比该组第一笔成交早一天，保证它排在第一笔成交之前。
--      这样存量组合迁移后的现金余额就是它真实的滚动现金，而且曲线任何位置都不为负。
-- 只持有持仓、没有任何成交的组合没有可补的现金效果，现金仍从 0 开始，由用户入金。
--
-- 前置条件：050、052、053、054、057 已执行；成交的 silo_id 已回填（054 复查为 0 行 NULL）。
--
-- 生产执行本脚本之前，先跑下面的只读核查：
--   还没有分仓的成交数，必须为 0：
--   SELECT COUNT(*) FROM alphafrog_portfolio_trade WHERE silo_id IS NULL;
--   将被补现金流水的成交数（预览）：
--   SELECT t.portfolio_id, t.silo_id, t.currency, COUNT(*)
--   FROM alphafrog_portfolio_trade t
--   WHERE t.event_type IN ('BUY','SELL') AND t.silo_id IS NOT NULL
--     AND NOT EXISTS (SELECT 1 FROM alphafrog_portfolio_cash_flow f
--                     WHERE f.portfolio_id = t.portfolio_id AND f.trade_id = t.id)
--   GROUP BY 1,2,3 ORDER BY 1,2,3;
--
-- 幂等说明：第 1 步用 NOT EXISTS 判断；第 2 步只统计本脚本补出来的成交流水（payload 带标记），
-- 只给还没有期初入金的组合、分仓、币种补一条，已经补过的一律不动。重复执行安全，而且迁移之后
-- 用户新产生的成交、修改过的历史成交都不会改变期初入金。迁移管理器把整份文件包在一个事务里提交。
-- 补出来的行 payload 都带 "backfill":"v1.7-058"，回退脚本按这个标记删除。

-- 第 1 步：补成交的现金流水。按成交日期、成交编号的顺序插入，流水编号的先后就和成交先后一致，
-- 与持仓重放（按成交日期、成交编号排序）保持同一顺序。
INSERT INTO alphafrog_portfolio_cash_flow
    (portfolio_id, user_id, silo_id, direction, amount, currency, business_date, trade_id, source, note, payload)
SELECT t.portfolio_id, t.user_id, t.silo_id,
       CASE WHEN t.event_type = 'BUY' THEN 'CASH_OUT' ELSE 'CASH_IN' END,
       t.quantity * t.price,
       t.currency, t.trade_date, t.id, 'TRADE', NULL, '{"backfill":"v1.7-058"}'::jsonb
FROM alphafrog_portfolio_trade t
WHERE t.event_type IN ('BUY', 'SELL')
  AND t.silo_id IS NOT NULL
  AND t.quantity IS NOT NULL AND t.price IS NOT NULL
  AND NOT EXISTS (
      SELECT 1 FROM alphafrog_portfolio_cash_flow f
      WHERE f.portfolio_id = t.portfolio_id AND f.trade_id = t.id
  )
ORDER BY t.trade_date, t.id;

-- 第 2 步：按组合、分仓、币种补期初入金。只看本脚本补出来的成交流水，窗口按成交日期、成交编号排序。
WITH curve AS (
    SELECT f.portfolio_id, f.user_id, f.silo_id, f.currency, t.trade_date, t.id AS trade_key,
           CASE WHEN f.direction = 'CASH_OUT' THEN -f.amount ELSE f.amount END AS signed
    FROM alphafrog_portfolio_cash_flow f
    JOIN alphafrog_portfolio_trade t ON t.id = f.trade_id
    WHERE f.source = 'TRADE'
      AND f.trade_id IS NOT NULL
      AND f.payload @> '{"backfill":"v1.7-058"}'::jsonb
), running AS (
    SELECT c.*,
           SUM(c.signed) OVER (PARTITION BY c.portfolio_id, c.silo_id, c.currency
                               ORDER BY c.trade_date, c.trade_key) AS balance
    FROM curve c
), deficit AS (
    SELECT portfolio_id, user_id, silo_id, currency,
           MIN(balance) AS lowest,
           MIN(trade_date) AS first_date
    FROM running
    GROUP BY portfolio_id, user_id, silo_id, currency
)
INSERT INTO alphafrog_portfolio_cash_flow
    (portfolio_id, user_id, silo_id, direction, amount, currency, business_date, trade_id, source, note, payload)
SELECT d.portfolio_id, d.user_id, d.silo_id,
       'CASH_IN', -d.lowest, d.currency,
       TO_CHAR(d.first_date::date - INTERVAL '1 day', 'YYYY-MM-DD'),
       NULL, 'DEPOSIT', '迁移补记的期初现金：覆盖历史成交出现过的最大现金缺口',
       '{"backfill":"v1.7-058"}'::jsonb
FROM deficit d
WHERE d.lowest < 0
  AND NOT EXISTS (
      SELECT 1 FROM alphafrog_portfolio_cash_flow x
      WHERE x.portfolio_id = d.portfolio_id AND x.silo_id = d.silo_id AND x.currency = d.currency
        AND x.source = 'DEPOSIT' AND x.payload @> '{"backfill":"v1.7-058"}'::jsonb
  );
