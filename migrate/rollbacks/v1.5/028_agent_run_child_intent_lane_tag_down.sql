-- 子运行意图表父泳道列的回退脚本。
--
-- 使用方式：停服务，用 psql 执行本脚本：
--     psql -v ON_ERROR_STOP=1 -f 028_agent_run_child_intent_lane_tag_down.sql
-- 必须带 ON_ERROR_STOP=1：不带它时，某条语句出错后 psql 不会停下来，退出码仍然是 0。
-- 执行完部署上一个版本。上一版程序按 parent_deployment_generation_id 比对父级身份，
-- 该列在升级后继续写入，回退后仍能读到新产生的意图行。
-- 本脚本不在 migrate.py 的自动迁移序列里，必须由操作者显式执行。
--
-- 删列之前先确认没有程序还在写这一列：停服务后执行即可。

BEGIN;

ALTER TABLE alphafrog_agent_run_child_intent
    DROP COLUMN IF EXISTS parent_lane_tag;

COMMIT;
