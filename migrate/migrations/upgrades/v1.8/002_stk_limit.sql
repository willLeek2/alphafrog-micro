-- 核查（只读，不在本脚本执行）：
--   SELECT COUNT(*) FROM information_schema.tables
--    WHERE table_schema = current_schema() AND table_name = 'alphafrog_stk_limit';
--
-- 每日涨跌停价。主键 (ts_code, trade_date)。

CREATE TABLE IF NOT EXISTS alphafrog_stk_limit (
    ts_code VARCHAR(32) NOT NULL,
    trade_date BIGINT NOT NULL,
    pre_close DOUBLE PRECISION,
    up_limit DOUBLE PRECISION,
    down_limit DOUBLE PRECISION,
    asset_type VARCHAR(16),
    exchange VARCHAR(16),
    written_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    data_revision BIGINT NOT NULL DEFAULT 0,
    PRIMARY KEY (ts_code, trade_date)
);
