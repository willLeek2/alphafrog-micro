-- 回退 080_result_snapshot_table.sql。
-- 回退顺序：085 → 084 → 083 → 082 → 081 → 080。必须先回退 082、081。
-- DROP TABLE 会删掉已保存快照，不可恢复。

BEGIN;

DROP TABLE IF EXISTS alphafrog_result_snapshot;

COMMIT;
