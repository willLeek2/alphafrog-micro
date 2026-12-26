-- 回退 081_result_snapshot_status_log.sql。
-- 回退顺序：085 → 084 → 083 → 082 → 081 → 080。
--
-- 使用方式：停服务，用 psql 执行本脚本：
--     psql -v ON_ERROR_STOP=1 -f 081_result_snapshot_status_log_down.sql
-- 必须带 ON_ERROR_STOP=1。本脚本不在自动迁移序列里，需由操作者显式执行。可重复执行。

BEGIN;

DROP TABLE IF EXISTS alphafrog_result_snapshot_status_log;

COMMIT;
