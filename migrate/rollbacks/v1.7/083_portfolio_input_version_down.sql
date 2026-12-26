-- 回退 083_portfolio_input_version.sql。
-- 回退顺序：085 → 084 → 083 → 082 → 081 → 080。
-- DROP TABLE 会删掉已有版本行，不可恢复。

BEGIN;

DROP TABLE IF EXISTS alphafrog_portfolio_input_version;

COMMIT;
