-- 回退 085_result_snapshot_indexes.sql。
-- 回退顺序：085 → 084 → 083 → 082 → 081 → 080。
-- 需要人工执行；不在自动迁移序列里。

BEGIN;

DROP INDEX IF EXISTS uq_result_snapshot_chain_available;
DROP INDEX IF EXISTS uq_result_snapshot_chain_seq;
DROP INDEX IF EXISTS uq_result_snapshot_idempotency;
DROP INDEX IF EXISTS uq_result_snapshot_result_no;

COMMIT;
