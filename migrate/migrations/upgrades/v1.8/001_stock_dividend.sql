-- 核查（只读，不在本脚本执行）：
--   SELECT COUNT(*) FROM information_schema.tables
--    WHERE table_schema = current_schema() AND table_name = 'alphafrog_stock_dividend';
--   SELECT indexname FROM pg_indexes
--    WHERE tablename = 'alphafrog_stock_dividend';
--
-- 列与挖地兔 dividend 接口 16 个输出字段对应，另加 written_at、data_revision。
-- 唯一性不能写进 PRIMARY KEY：COALESCE 表达式只允许出现在 CREATE UNIQUE INDEX。

CREATE TABLE IF NOT EXISTS alphafrog_stock_dividend (
    ts_code VARCHAR(32) NOT NULL,
    end_date BIGINT NOT NULL,
    ann_date BIGINT NOT NULL,
    div_proc VARCHAR(32) NOT NULL,
    stk_div DOUBLE PRECISION,
    stk_bo_rate DOUBLE PRECISION,
    stk_co_rate DOUBLE PRECISION,
    cash_div DOUBLE PRECISION,
    cash_div_tax DOUBLE PRECISION,
    record_date BIGINT,
    ex_date BIGINT,
    pay_date BIGINT,
    div_listdate BIGINT,
    imp_ann_date BIGINT,
    base_date BIGINT,
    base_share DOUBLE PRECISION,
    written_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    data_revision BIGINT NOT NULL DEFAULT 0
);

CREATE UNIQUE INDEX IF NOT EXISTS alphafrog_stock_dividend_uniq
    ON alphafrog_stock_dividend (
        ts_code,
        end_date,
        ann_date,
        div_proc,
        COALESCE(ex_date, 0),
        COALESCE(imp_ann_date, 0)
    );

CREATE INDEX IF NOT EXISTS alphafrog_stock_dividend_ex_date_ts_code
    ON alphafrog_stock_dividend (ex_date, ts_code);
