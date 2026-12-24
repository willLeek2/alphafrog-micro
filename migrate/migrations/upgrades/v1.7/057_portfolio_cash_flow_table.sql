-- 自建组合分仓 08：现金流表 alphafrog_portfolio_cash_flow。
--
-- 目的：记录分仓级的现金流（出入金、交易产生、纪律规则产生）。
-- 金额只存正值，方向用 direction 区分 CASH_IN（入金）和 CASH_OUT（出金）。
-- 每条现金流必须挂在某个组合的某个分仓上：silo_id 非空，
-- 组合外键 (portfolio_id, silo_id) 指向 alphafrog_portfolio_silo (portfolio_id, id)，
-- 锁死归属关系。由交易产生的现金流用 trade_id 关联到具体流水，
-- 交易被删除时 trade_id 置空、现金流记录本身保留。
--
-- 生产执行本脚本之前，先跑下面的只读核查。这些语句只查询，不写数据。
--
-- 确认依赖的表都已就绪（分仓表来自 050，交易表一直存在）：
-- SELECT to_regclass('public.alphafrog_portfolio_silo');
-- SELECT to_regclass('public.alphafrog_portfolio_trade');
--
-- 确认现金流表还不存在（返回非空说明本脚本已执行过，直接跳过）：
-- SELECT to_regclass('public.alphafrog_portfolio_cash_flow');
--
-- 幂等说明：建表、建索引都带 IF NOT EXISTS，重复执行安全。

CREATE TABLE IF NOT EXISTS alphafrog_portfolio_cash_flow (
    id BIGSERIAL PRIMARY KEY,
    portfolio_id BIGINT NOT NULL REFERENCES alphafrog_portfolio(id) ON DELETE CASCADE,
    user_id VARCHAR(64) NOT NULL,
    silo_id BIGINT NOT NULL,
    direction VARCHAR(16) NOT NULL CHECK (direction IN ('CASH_IN', 'CASH_OUT')),
    amount NUMERIC(24, 6) NOT NULL CHECK (amount > 0),
    currency VARCHAR(16) NOT NULL DEFAULT 'CNY',
    business_date VARCHAR(10) NOT NULL,
    trade_id BIGINT REFERENCES alphafrog_portfolio_trade(id) ON DELETE SET NULL,
    source VARCHAR(32) NOT NULL CHECK (source IN ('DEPOSIT', 'TRADE', 'DISCIPLINE_RULE')),
    note VARCHAR(500),
    payload JSONB NOT NULL DEFAULT '{}'::jsonb,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT fk_portfolio_cash_flow_silo
        FOREIGN KEY (portfolio_id, silo_id)
        REFERENCES alphafrog_portfolio_silo (portfolio_id, id)
);

CREATE INDEX IF NOT EXISTS idx_portfolio_cash_flow_silo
    ON alphafrog_portfolio_cash_flow (portfolio_id, silo_id, business_date, id);
