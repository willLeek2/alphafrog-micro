-- 回退 081_result_snapshot_status_log.sql。
-- 回退顺序：085 → 084 → 083 → 082 → 081 → 080。

BEGIN;

DROP TABLE IF EXISTS alphafrog_result_snapshot_status_log;

COMMIT;
