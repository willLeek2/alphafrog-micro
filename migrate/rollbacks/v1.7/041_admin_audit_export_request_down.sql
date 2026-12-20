-- 回退平台 05 审计导出申请表。
--
-- 使用方式：停服务，用 psql 执行本脚本：
--     psql -v ON_ERROR_STOP=1 -f 041_admin_audit_export_request_down.sql
-- 必须带 ON_ERROR_STOP=1。本脚本不在自动迁移序列里，需由操作者显式执行。可重复执行。

BEGIN;

DROP TABLE IF EXISTS alphafrog_admin_audit_export_request;

COMMIT;
