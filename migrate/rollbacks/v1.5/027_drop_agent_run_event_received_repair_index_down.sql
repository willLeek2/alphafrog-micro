-- 把 027 删掉的接收事实扫描索引建回来。
--
-- 使用方式：停服务，用 psql 执行本脚本（整份在一个事务里）：
--     psql -v ON_ERROR_STOP=1 -f 027_drop_agent_run_event_received_repair_index_down.sql
-- 必须带 ON_ERROR_STOP=1：不带它时，某条语句出错后 psql 不会停下来，退出码仍然是 0。
-- 本脚本不在 migrate.py 的自动迁移序列里，必须由操作者显式执行。
-- 建索引用普通 CREATE：迁移工具把升级脚本放在一个事务里跑，并发建索引在事务块里会直接报错；
-- 回退脚本同样放在一个事务里，所以这里也不用并发建索引。
-- 已经存在同名索引时 IF NOT EXISTS 直接跳过，可以重复执行。

BEGIN;

CREATE INDEX IF NOT EXISTS idx_agent_run_event_received_created
    ON alphafrog_agent_run_event (created_at, id)
    WHERE event_type = 'RUN_RECEIVED';

COMMIT;
