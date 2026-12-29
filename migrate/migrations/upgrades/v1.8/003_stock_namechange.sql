-- 核查（只读，不在本脚本执行）：
--   SELECT COUNT(*) FROM information_schema.tables
--    WHERE table_schema = current_schema() AND table_name = 'alphafrog_stock_namechange';
--
-- 股票曾用名。主键 (ts_code, start_date, name)。

CREATE TABLE IF NOT EXISTS alphafrog_stock_namechange (
    ts_code VARCHAR(32) NOT NULL,
    name VARCHAR(64) NOT NULL,
    start_date BIGINT NOT NULL,
    end_date BIGINT,
    ann_date BIGINT,
    change_reason VARCHAR(128),
    written_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    data_revision BIGINT NOT NULL DEFAULT 0,
    PRIMARY KEY (ts_code, start_date, name)
);
