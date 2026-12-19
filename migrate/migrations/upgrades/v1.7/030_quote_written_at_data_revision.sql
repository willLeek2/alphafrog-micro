-- 行情、净值与复权因子表补写入时刻和数据修订号，供查询按决策时点过滤当时已可见的行。
-- written_at 允许为空：旧行升级后保持空，查询时按「没有可用时刻、不过滤」处理。
-- data_revision 新写入固定为 1；本切片不回填旧行。
-- 部署本切片对应的资产服务之前必须先执行本脚本。

ALTER TABLE alphafrog_stock_daily
    ADD COLUMN IF NOT EXISTS written_at TIMESTAMP,
    ADD COLUMN IF NOT EXISTS data_revision BIGINT;

ALTER TABLE alphafrog_domestic_etf_daily
    ADD COLUMN IF NOT EXISTS written_at TIMESTAMP,
    ADD COLUMN IF NOT EXISTS data_revision BIGINT;

ALTER TABLE alphafrog_index_daily
    ADD COLUMN IF NOT EXISTS written_at TIMESTAMP,
    ADD COLUMN IF NOT EXISTS data_revision BIGINT;

ALTER TABLE alphafrog_fund_nav
    ADD COLUMN IF NOT EXISTS written_at TIMESTAMP,
    ADD COLUMN IF NOT EXISTS data_revision BIGINT;

ALTER TABLE alphafrog_domestic_etf_adj_factor
    ADD COLUMN IF NOT EXISTS written_at TIMESTAMP,
    ADD COLUMN IF NOT EXISTS data_revision BIGINT;

ALTER TABLE alphafrog_us_stock_daily
    ADD COLUMN IF NOT EXISTS written_at TIMESTAMP,
    ADD COLUMN IF NOT EXISTS data_revision BIGINT;

ALTER TABLE alphafrog_us_fund_nav
    ADD COLUMN IF NOT EXISTS written_at TIMESTAMP,
    ADD COLUMN IF NOT EXISTS data_revision BIGINT;
