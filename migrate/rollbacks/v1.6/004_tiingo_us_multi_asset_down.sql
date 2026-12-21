-- 回退 Tiingo 多品种日线与英文新闻表。
-- 日历只删除 NYSE / NASDAQ 行，不动沪深日历。
--
-- 使用方式：停服务，用 psql 执行：
--     psql -v ON_ERROR_STOP=1 -f 004_tiingo_us_multi_asset_down.sql
-- 必须带 ON_ERROR_STOP=1。可重复执行。

BEGIN;

DROP TABLE IF EXISTS alphafrog_tiingo_fetch_cursor;
DROP TABLE IF EXISTS alphafrog_us_corporate_action;
DROP TABLE IF EXISTS alphafrog_us_market_news;
DROP TABLE IF EXISTS alphafrog_crypto_daily;
DROP TABLE IF EXISTS alphafrog_fx_daily;
DROP TABLE IF EXISTS alphafrog_us_fund_nav;
DROP TABLE IF EXISTS alphafrog_us_fund_info;
DROP TABLE IF EXISTS alphafrog_us_stock_daily;
DROP TABLE IF EXISTS alphafrog_us_stock_info;

DELETE FROM alphafrog_trade_calendar WHERE exchange IN ('NYSE', 'NASDAQ');

COMMIT;
