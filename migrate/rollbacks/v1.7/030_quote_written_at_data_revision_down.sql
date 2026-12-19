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
