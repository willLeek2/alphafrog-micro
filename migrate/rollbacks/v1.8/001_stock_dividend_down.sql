-- 回退分红送股表。
--
-- 使用方式：停服务，用 psql 执行本脚本：
--     psql -v ON_ERROR_STOP=1 -f 001_stock_dividend_down.sql
-- 必须带 ON_ERROR_STOP=1。本脚本不在 migrate.py 的自动迁移序列里，必须由操作者显式执行。
-- 可重复执行：对象不存在时对应语句不会报错。
-- 回退会丢掉已经写入的分红行。

BEGIN;

DROP INDEX IF EXISTS alphafrog_stock_dividend_ex_date_ts_code;
DROP INDEX IF EXISTS alphafrog_stock_dividend_uniq;
DROP TABLE IF EXISTS alphafrog_stock_dividend;

COMMIT;
