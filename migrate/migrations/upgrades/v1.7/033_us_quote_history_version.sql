-- 美股日线和美国场外基金净值覆盖写时把旧行归档到历史表。
-- 历史表自建主键，不复制活表 id；旧行修订号按 COALESCE(data_revision, 0) 写入。
-- 活表唯一键仍是 (ts_code, trade_date) / (ts_code, nav_date)，本脚本不改活表唯一键。

CREATE TABLE IF NOT EXISTS alphafrog_us_stock_daily_history (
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
    written_at TIMESTAMP,
    created_at TIMESTAMPTZ,
    updated_at TIMESTAMPTZ,
    data_revision BIGINT NOT NULL DEFAULT 0,
    archived_at TIMESTAMP NOT NULL,
    UNIQUE (ts_code, trade_date, data_revision)
);

CREATE TABLE IF NOT EXISTS alphafrog_us_fund_nav_history (
    id BIGSERIAL PRIMARY KEY,
    ts_code VARCHAR(64) NOT NULL,
    nav_date DATE NOT NULL,
    unit_nav NUMERIC(20, 6),
    adj_nav NUMERIC(20, 6),
    div_cash NUMERIC(20, 6),
    split_factor NUMERIC(20, 6),
    volume BIGINT,
    written_at TIMESTAMP,
    created_at TIMESTAMPTZ,
    updated_at TIMESTAMPTZ,
    data_revision BIGINT NOT NULL DEFAULT 0,
    archived_at TIMESTAMP NOT NULL,
    UNIQUE (ts_code, nav_date, data_revision)
);
