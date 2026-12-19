-- 回退美股日线和美国场外基金净值历史表。
--
-- 使用方式：停服务，用 psql 执行本脚本：
--     psql -v ON_ERROR_STOP=1 -f 033_us_quote_history_version_down.sql
-- 必须带 ON_ERROR_STOP=1。本脚本不在 migrate.py 的自动迁移序列里，必须由操作者显式执行。
-- 可重复执行：表不存在时对应语句不会报错。
-- 回退会丢掉已经归档的历史行。

BEGIN;

DROP TABLE IF EXISTS alphafrog_us_fund_nav_history;
DROP TABLE IF EXISTS alphafrog_us_stock_daily_history;

COMMIT;
