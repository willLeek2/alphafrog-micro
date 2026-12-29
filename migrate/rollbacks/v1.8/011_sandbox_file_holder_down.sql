-- 回退平台 01 子项 A：沙箱文件占用租约表。
--
-- 使用方式：停服务，用 psql 执行：
--     psql -v ON_ERROR_STOP=1 -f 011_sandbox_file_holder_down.sql
-- 必须带 ON_ERROR_STOP=1。可重复执行。

BEGIN;

DROP TABLE IF EXISTS alphafrog_sandbox_file_holder;

COMMIT;
