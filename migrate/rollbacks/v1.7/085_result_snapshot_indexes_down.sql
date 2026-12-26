-- 回退 085_result_snapshot_indexes.sql。
-- 回退顺序：085 → 084 → 083 → 082 → 081 → 080。
-- 需要人工执行；不在自动迁移序列里。
--
-- 使用方式：停服务，用 psql 执行本脚本：
--     psql -v ON_ERROR_STOP=1 -f 085_result_snapshot_indexes_down.sql
-- 必须带 ON_ERROR_STOP=1。本脚本不在自动迁移序列里，需由操作者显式执行。可重复执行。

BEGIN;

DROP INDEX IF EXISTS uq_result_snapshot_chain_available;
DROP INDEX IF EXISTS uq_result_snapshot_chain_seq;
DROP INDEX IF EXISTS uq_result_snapshot_idempotency;
DROP INDEX IF EXISTS uq_result_snapshot_result_no;

COMMIT;
