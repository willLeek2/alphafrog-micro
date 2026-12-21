-- 回退 002_admin_fetch_attempt_dispatched_at.sql：删除尝试表的 dispatched_at 列。
-- 使用方式：停服务后用 psql 执行本脚本；
--     psql -v ON_ERROR_STOP=1 -f 002_admin_fetch_attempt_dispatched_at_down.sql
-- 回退后旧版本代码不再使用该列；回退前请确认没有依赖 dispatched_at 的排障/统计查询。

BEGIN;

ALTER TABLE alphafrog_admin_fetch_attempt
    DROP COLUMN IF EXISTS dispatched_at;

COMMIT;
