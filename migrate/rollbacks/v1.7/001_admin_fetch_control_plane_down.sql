-- 回退平台 01 抓取任务控制面升级（001_admin_fetch_control_plane.sql）。
-- 回退内容：删除任务事件表与尝试表、删除批次表新增索引、删除批次表新增的 11 个字段。
--
-- 警告：删除 alphafrog_admin_fetch_task_event 与 alphafrog_admin_fetch_attempt 两张新表，
-- 会永久丢失本版本运行期间产生的全部尝试记录与事件记录，数据不可恢复。
-- 如需保留，请在执行本脚本前自行备份这两张表。
--
-- 使用方式：停服务，用 psql 执行本脚本：
--     psql -v ON_ERROR_STOP=1 -f 001_admin_fetch_control_plane_down.sql
-- 必须带 ON_ERROR_STOP=1。本脚本不在 migrate.py 的自动迁移序列里。
-- 可重复执行：表、索引、字段不存在时会被跳过。

BEGIN;

DROP TABLE IF EXISTS alphafrog_admin_fetch_task_event;
DROP TABLE IF EXISTS alphafrog_admin_fetch_attempt;
DROP INDEX IF EXISTS idx_admin_fetch_job_created_by_status;

ALTER TABLE alphafrog_admin_fetch_job
    DROP COLUMN IF EXISTS cancelled_count,
    DROP COLUMN IF EXISTS timeout_count,
    DROP COLUMN IF EXISTS cancel_requested_at,
    DROP COLUMN IF EXISTS cancel_mode,
    DROP COLUMN IF EXISTS cancel_requested_by,
    DROP COLUMN IF EXISTS stop_reason,
    DROP COLUMN IF EXISTS stop_trigger,
    DROP COLUMN IF EXISTS consecutive_failures,
    DROP COLUMN IF EXISTS total_failures,
    DROP COLUMN IF EXISTS stopped_at,
    DROP COLUMN IF EXISTS preview_limit;

COMMIT;
