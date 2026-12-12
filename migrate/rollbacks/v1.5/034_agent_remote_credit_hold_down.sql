-- 远程预扣结算防重复表的回退脚本。
--
-- 使用方式：停服务，用 psql 执行本脚本：
--     psql -v ON_ERROR_STOP=1 -f 034_agent_remote_credit_hold_down.sql
-- 必须带 ON_ERROR_STOP=1：不带它时，某条语句出错后 psql 不会停下来，退出码仍然是 0。
-- 本脚本不在 migrate.py 的自动迁移序列里，必须由操作者显式执行。
-- 执行前确认没有程序还在读写这两张表。
-- 回退会丢掉防重复记录。上一版程序没有预扣和结算入口，删表后不会留下半截扣款记录。

BEGIN;

DROP TABLE IF EXISTS alphafrog_agent_remote_credit_receipt;
DROP TABLE IF EXISTS alphafrog_agent_remote_credit_balance;

COMMIT;
