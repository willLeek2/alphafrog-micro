-- A 股日线覆盖写时把旧行归档到历史表。
-- 活表没有 created_at / updated_at，历史表也不写这两列。
-- 历史表自建主键，不复制活表 id；旧行修订号按 COALESCE(data_revision, 0) 写入。
-- 活表唯一键仍是 (ts_code, trade_date)，本脚本不改活表唯一键。

CREATE TABLE IF NOT EXISTS alphafrog_stock_daily_history (
    id BIGSERIAL PRIMARY KEY,
    ts_code VARCHAR(64) NOT NULL,
    trade_date BIGINT NOT NULL,
    close DOUBLE PRECISION,
    open DOUBLE PRECISION,
    high DOUBLE PRECISION,
    low DOUBLE PRECISION,
    pre_close DOUBLE PRECISION,
    change DOUBLE PRECISION,
    pct_chg DOUBLE PRECISION,
    vol DOUBLE PRECISION,
    amount DOUBLE PRECISION,
    adj_factor DOUBLE PRECISION,
    valuation JSONB,
    share_turnover JSONB,
    written_at TIMESTAMP,
    data_revision BIGINT NOT NULL DEFAULT 0,
    archived_at TIMESTAMP NOT NULL,
    UNIQUE (ts_code, trade_date, data_revision)
);
