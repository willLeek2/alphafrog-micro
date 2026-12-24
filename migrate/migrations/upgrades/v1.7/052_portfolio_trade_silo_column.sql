-- 自建组合分仓 03：给交易表和持仓表加 silo_id 列，并用组合外键挂到分仓表。
--
-- 目的：alphafrog_portfolio_trade 和 alphafrog_portfolio_holding 各加一列
-- silo_id BIGINT（允许 NULL），并加组合外键 (portfolio_id, silo_id) 指向
-- alphafrog_portfolio_silo (portfolio_id, id)。这样既保证分仓一定属于同一个组合，
-- 也防止把 A 组合的分仓挂到 B 组合的交易上。
-- 本脚本不回填数据。silo_id 为 NULL 表示该行还没归属分仓，
-- 由 053 的触发器负责新插入的行、054 的回填负责存量行。
--
-- 生产执行本脚本之前，先跑下面的只读核查。这些语句只查询，不写数据。
--
-- 孤儿流水：portfolio_id 在组合表里已经不存在的交易。
-- 这些行找不到所属组合，也就查不到分仓，silo_id 会一直留在 NULL，
-- 054 的复查会过不去，需要先人工清理或找回组合再执行：
-- SELECT t.id, t.portfolio_id, t.symbol, t.trade_date
-- FROM alphafrog_portfolio_trade t
-- LEFT JOIN alphafrog_portfolio p ON p.id = t.portfolio_id
-- WHERE p.id IS NULL;
--
-- 孤儿持仓，含义同上：
-- SELECT h.id, h.portfolio_id, h.symbol
-- FROM alphafrog_portfolio_holding h
-- LEFT JOIN alphafrog_portfolio p ON p.id = h.portfolio_id
-- WHERE p.id IS NULL;
--
-- 确认分仓表已建好（051 已执行，每个组合有 MANUAL 和 DISCIPLINE 各一条）：
-- SELECT to_regclass('public.alphafrog_portfolio_silo');
--
-- 幂等说明：加列带 ADD COLUMN IF NOT EXISTS；外键约束先查 pg_constraint，
-- 同名约束已存在就跳过，重复执行不会报错。

ALTER TABLE alphafrog_portfolio_trade
    ADD COLUMN IF NOT EXISTS silo_id BIGINT;

ALTER TABLE alphafrog_portfolio_holding
    ADD COLUMN IF NOT EXISTS silo_id BIGINT;

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1
        FROM pg_constraint
        WHERE conname = 'fk_portfolio_trade_silo'
          AND conrelid = 'alphafrog_portfolio_trade'::regclass
          AND contype = 'f'
    ) THEN
        ALTER TABLE alphafrog_portfolio_trade
            ADD CONSTRAINT fk_portfolio_trade_silo
            FOREIGN KEY (portfolio_id, silo_id)
            REFERENCES alphafrog_portfolio_silo (portfolio_id, id);
    END IF;
END $$;

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1
        FROM pg_constraint
        WHERE conname = 'fk_portfolio_holding_silo'
          AND conrelid = 'alphafrog_portfolio_holding'::regclass
          AND contype = 'f'
    ) THEN
        ALTER TABLE alphafrog_portfolio_holding
            ADD CONSTRAINT fk_portfolio_holding_silo
            FOREIGN KEY (portfolio_id, silo_id)
            REFERENCES alphafrog_portfolio_silo (portfolio_id, id);
    END IF;
END $$;
