-- 自建组合分仓 01：新建分仓表 alphafrog_portfolio_silo。
--
-- 目的：每个组合固定拆成 MANUAL（手工仓）和 DISCIPLINE（纪律仓）两个分仓，
-- 后续的交易、持仓和现金流都会归属到其中一个分仓上。
-- 本脚本只建表，不写数据；给存量组合补分仓记录在 051。
--
-- 生产执行本脚本之前，先跑下面的只读核查。这些语句只查询，不写数据。
--
-- 确认组合表存在（分仓表的外键依赖它，返回空就先别执行）：
-- SELECT to_regclass('public.alphafrog_portfolio');
--
-- 确认分仓表还不存在（返回非空说明本脚本已执行过，直接跳过）：
-- SELECT to_regclass('public.alphafrog_portfolio_silo');
--
-- 幂等说明：建表带 IF NOT EXISTS，重复执行不会报错。
-- 表上有两个唯一键：
-- uq_portfolio_silo (portfolio_id, silo)：保证每个组合最多一条 MANUAL、一条 DISCIPLINE；
-- uq_portfolio_silo_portfolio_id (portfolio_id, id)：给交易表、持仓表、现金流表的
-- (portfolio_id, silo_id) 组合外键当目标用，PostgreSQL 要求外键目标列上有唯一索引。

CREATE TABLE IF NOT EXISTS alphafrog_portfolio_silo (
    id BIGSERIAL PRIMARY KEY,
    portfolio_id BIGINT NOT NULL REFERENCES alphafrog_portfolio(id) ON DELETE CASCADE,
    user_id VARCHAR(64) NOT NULL,
    silo VARCHAR(16) NOT NULL CHECK (silo IN ('MANUAL', 'DISCIPLINE')),
    payload JSONB NOT NULL DEFAULT '{}'::jsonb,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_portfolio_silo UNIQUE (portfolio_id, silo),
    CONSTRAINT uq_portfolio_silo_portfolio_id UNIQUE (portfolio_id, id)
);

CREATE INDEX IF NOT EXISTS idx_portfolio_silo_user_portfolio
    ON alphafrog_portfolio_silo (user_id, portfolio_id);
