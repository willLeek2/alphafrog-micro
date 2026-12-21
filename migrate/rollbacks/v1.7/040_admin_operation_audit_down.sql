-- 回退平台 05 人工操作审计表。
--
-- 使用方式：停服务，用 psql 执行本脚本：
--     psql -v ON_ERROR_STOP=1 -f 040_admin_operation_audit_down.sql
-- 必须带 ON_ERROR_STOP=1。本脚本不在自动迁移序列里，需由操作者显式执行。可重复执行。

BEGIN;

DROP TRIGGER IF EXISTS trg_admin_operation_audit_no_update_delete
    ON alphafrog_admin_operation_audit;
DROP TRIGGER IF EXISTS trg_admin_operation_audit_no_truncate
    ON alphafrog_admin_operation_audit;
DROP FUNCTION IF EXISTS alphafrog_admin_operation_audit_guard();
DROP TABLE IF EXISTS alphafrog_admin_operation_audit;

COMMIT;
