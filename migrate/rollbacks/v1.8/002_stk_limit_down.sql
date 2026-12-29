-- 回退每日涨跌停价表。
--
-- 使用方式：停服务，用 psql 执行本脚本：
--     psql -v ON_ERROR_STOP=1 -f 002_stk_limit_down.sql
-- 必须带 ON_ERROR_STOP=1。本脚本不在 migrate.py 的自动迁移序列里，必须由操作者显式执行。
-- 可重复执行：表不存在时对应语句不会报错。
-- 回退会丢掉已经写入的涨跌停价行。

BEGIN;

DROP TABLE IF EXISTS alphafrog_stk_limit;

COMMIT;
