-- Tiingo Power 套餐：美股/共同基金/外汇/加密日线、英文新闻、公司行为空表、采集游标。
-- 交易日历不改建表，只允许写入 NYSE / NASDAQ 行（由采集任务按 SPY.US 日线生成）。
--
-- 使用方式：停写库采集后，用 psql 执行：
--     psql -v ON_ERROR_STOP=1 -f 004_tiingo_us_multi_asset.sql
-- 必须带 ON_ERROR_STOP=1。本脚本不在 migrate.py 的自动迁移序列里。
-- 可重复执行：表已存在时 CREATE IF NOT EXISTS 不改已有列。

BEGIN;

CREATE TABLE IF NOT EXISTS alphafrog_us_stock_info (
    id BIGSERIAL PRIMARY KEY,
    ts_code VARCHAR(64) NOT NULL,
    ticker VARCHAR(32) NOT NULL,
    perma_ticker VARCHAR(64),
    open_figi VARCHAR(32),
    name VARCHAR(255),
    exchange_code VARCHAR(32),
    asset_type VARCHAR(16) NOT NULL,
    price_currency VARCHAR(16) NOT NULL DEFAULT 'USD',
    description TEXT,
    start_date DATE,
    end_date DATE,
    is_active BOOLEAN,
    CONSTRAINT uq_us_stock_info_ts_code UNIQUE (ts_code),
    CONSTRAINT uq_us_stock_info_ticker UNIQUE (ticker),
    CONSTRAINT chk_us_stock_info_asset_type CHECK (asset_type IN ('Stock', 'ETF'))
);

CREATE TABLE IF NOT EXISTS alphafrog_us_stock_daily (
    id BIGSERIAL PRIMARY KEY,
    ts_code VARCHAR(64) NOT NULL,
    trade_date DATE NOT NULL,
    open NUMERIC(20, 6),
    high NUMERIC(20, 6),
    low NUMERIC(20, 6),
    close NUMERIC(20, 6),
    volume BIGINT,
    adj_open NUMERIC(20, 6),
    adj_high NUMERIC(20, 6),
    adj_low NUMERIC(20, 6),
    adj_close NUMERIC(20, 6),
    adj_volume BIGINT,
    div_cash NUMERIC(20, 6),
    split_factor NUMERIC(20, 6),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_us_stock_daily_ts_code_trade_date UNIQUE (ts_code, trade_date)
);

CREATE TABLE IF NOT EXISTS alphafrog_us_fund_info (
    id BIGSERIAL PRIMARY KEY,
    ts_code VARCHAR(64) NOT NULL,
    ticker VARCHAR(32) NOT NULL,
    perma_ticker VARCHAR(64),
    open_figi VARCHAR(32),
    name VARCHAR(255),
    exchange_code VARCHAR(32),
    asset_type VARCHAR(16) NOT NULL DEFAULT 'Mutual Fund',
    price_currency VARCHAR(16) NOT NULL DEFAULT 'USD',
    description TEXT,
    start_date DATE,
    end_date DATE,
    is_active BOOLEAN,
    CONSTRAINT uq_us_fund_info_ts_code UNIQUE (ts_code),
    CONSTRAINT uq_us_fund_info_ticker UNIQUE (ticker),
    CONSTRAINT chk_us_fund_info_asset_type CHECK (asset_type = 'Mutual Fund')
);

CREATE TABLE IF NOT EXISTS alphafrog_us_fund_nav (
    id BIGSERIAL PRIMARY KEY,
    ts_code VARCHAR(64) NOT NULL,
    nav_date DATE NOT NULL,
    unit_nav NUMERIC(20, 6),
    adj_nav NUMERIC(20, 6),
    div_cash NUMERIC(20, 6),
    split_factor NUMERIC(20, 6),
    volume BIGINT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_us_fund_nav_ts_code_nav_date UNIQUE (ts_code, nav_date)
);

CREATE TABLE IF NOT EXISTS alphafrog_fx_daily (
    id BIGSERIAL PRIMARY KEY,
    ts_code VARCHAR(64) NOT NULL,
    ticker VARCHAR(32) NOT NULL,
    trade_date DATE NOT NULL,
    open NUMERIC(20, 8),
    high NUMERIC(20, 8),
    low NUMERIC(20, 8),
    close NUMERIC(20, 8),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_fx_daily_ts_code_trade_date UNIQUE (ts_code, trade_date)
);

CREATE TABLE IF NOT EXISTS alphafrog_crypto_daily (
    id BIGSERIAL PRIMARY KEY,
    ts_code VARCHAR(64) NOT NULL,
    ticker VARCHAR(32) NOT NULL,
    base_currency VARCHAR(16),
    quote_currency VARCHAR(16),
    trade_date DATE NOT NULL,
    open NUMERIC(24, 8),
    high NUMERIC(24, 8),
    low NUMERIC(24, 8),
    close NUMERIC(24, 8),
    volume NUMERIC(28, 8),
    volume_notional NUMERIC(28, 8),
    trade_count BIGINT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_crypto_daily_ts_code_trade_date UNIQUE (ts_code, trade_date)
);

CREATE TABLE IF NOT EXISTS alphafrog_us_market_news (
    id BIGSERIAL PRIMARY KEY,
    tiingo_id BIGINT NOT NULL,
    title TEXT,
    url TEXT,
    description TEXT,
    source VARCHAR(128),
    tickers_json JSONB,
    tags_json JSONB,
    published_date TIMESTAMPTZ,
    crawl_date TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_us_market_news_tiingo_id UNIQUE (tiingo_id)
);

CREATE TABLE IF NOT EXISTS alphafrog_us_corporate_action (
    id BIGSERIAL PRIMARY KEY,
    ts_code VARCHAR(64) NOT NULL,
    action_type VARCHAR(32) NOT NULL,
    amount_or_factor NUMERIC(20, 6),
    ex_date DATE NOT NULL,
    declaration_date DATE,
    record_date DATE,
    pay_date DATE,
    raw_payload_json JSONB,
    CONSTRAINT uq_us_corporate_action_key UNIQUE (ts_code, action_type, ex_date)
);

CREATE TABLE IF NOT EXISTS alphafrog_tiingo_fetch_cursor (
    cursor_key VARCHAR(128) PRIMARY KEY,
    cursor_value TEXT,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_us_stock_info_ticker ON alphafrog_us_stock_info (ticker);
CREATE INDEX IF NOT EXISTS idx_us_stock_info_name ON alphafrog_us_stock_info (name);
CREATE INDEX IF NOT EXISTS idx_us_stock_daily_trade_date ON alphafrog_us_stock_daily (trade_date);
CREATE INDEX IF NOT EXISTS idx_us_fund_info_ticker ON alphafrog_us_fund_info (ticker);
CREATE INDEX IF NOT EXISTS idx_us_fund_info_name ON alphafrog_us_fund_info (name);
CREATE INDEX IF NOT EXISTS idx_us_fund_nav_nav_date ON alphafrog_us_fund_nav (nav_date);
CREATE INDEX IF NOT EXISTS idx_fx_daily_trade_date ON alphafrog_fx_daily (trade_date);
CREATE INDEX IF NOT EXISTS idx_crypto_daily_trade_date ON alphafrog_crypto_daily (trade_date);
CREATE INDEX IF NOT EXISTS idx_us_market_news_published_date ON alphafrog_us_market_news (published_date DESC);
CREATE INDEX IF NOT EXISTS idx_us_market_news_crawl_date ON alphafrog_us_market_news (crawl_date);
CREATE INDEX IF NOT EXISTS idx_us_market_news_tickers_gin ON alphafrog_us_market_news USING GIN (tickers_json);
CREATE INDEX IF NOT EXISTS idx_us_market_news_tags_gin ON alphafrog_us_market_news USING GIN (tags_json);

COMMIT;
