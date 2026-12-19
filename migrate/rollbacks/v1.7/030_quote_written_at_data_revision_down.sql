-- 回退行情、净值与复权因子表上的写入时刻和数据修订号列。
--
-- 使用方式：停服务，用 psql 执行本脚本：
--     psql -v ON_ERROR_STOP=1 -f 030_quote_written_at_data_revision_down.sql
-- 必须带 ON_ERROR_STOP=1。本脚本不在 migrate.py 的自动迁移序列里，必须由操作者显式执行。
-- 可重复执行：列不存在时对应语句不会报错。
-- 回退会丢掉这些列上已经写入的写入时刻和修订号。

BEGIN;

ALTER TABLE alphafrog_stock_daily
    DROP COLUMN IF EXISTS written_at,
    DROP COLUMN IF EXISTS data_revision;

ALTER TABLE alphafrog_domestic_etf_daily
    DROP COLUMN IF EXISTS written_at,
    DROP COLUMN IF EXISTS data_revision;

ALTER TABLE alphafrog_index_daily
    DROP COLUMN IF EXISTS written_at,
    DROP COLUMN IF EXISTS data_revision;

ALTER TABLE alphafrog_fund_nav
    DROP COLUMN IF EXISTS written_at,
    DROP COLUMN IF EXISTS data_revision;

ALTER TABLE alphafrog_domestic_etf_adj_factor
    DROP COLUMN IF EXISTS written_at,
    DROP COLUMN IF EXISTS data_revision;

ALTER TABLE alphafrog_us_stock_daily
    DROP COLUMN IF EXISTS written_at,
    DROP COLUMN IF EXISTS data_revision;

ALTER TABLE alphafrog_us_fund_nav
    DROP COLUMN IF EXISTS written_at,
    DROP COLUMN IF EXISTS data_revision;

COMMIT;
