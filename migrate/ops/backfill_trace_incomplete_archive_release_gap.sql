-- 发布回退窗口补标：窗口内有现有事件、且首次标记仍为空的运行，写入 ARCHIVE_RELEASE_GAP。
--
-- 本文件不进入自动迁移序列。数据库迁移器不会扫描 migrate/ops/。
-- 使用时机：先停止新写入实例，记录旧代码接流量的开始时间和结束时间；结束旧代码流量、
-- 切回带归档与失败标记的新代码后，立即按批执行。窗口起止必须与事件表 created_at
-- 使用同一时间源。created_at 是事件事务的开始时间。
--
-- 已有首次标记保持不变（COALESCE）。运行主记录删除后无法补标。
--
-- 分批步骤：
-- 1. 运维记录 windowStartedAt、windowEndedAt（timestamptz 文本，例如 2026-12-25 12:00:00+08）。
-- 2. 按运行编号字典序列出下一批（第一批 afterRunId 用空字符串）：
--
--    psql -v ON_ERROR_STOP=1 \
--      -v windowStartedAt='...' \
--      -v windowEndedAt='...' \
--      -v afterRunId='' \
--      -v batchSize=100 \
--      -c "SELECT r.id
--          FROM alphafrog_agent_run AS r
--          WHERE r.id > :'afterRunId'
--            AND EXISTS (
--                SELECT 1 FROM alphafrog_agent_run_event AS e
--                WHERE e.run_id = r.id
--                  AND e.created_at >= :'windowStartedAt'::timestamptz
--                  AND e.created_at < :'windowEndedAt'::timestamptz
--            )
--          ORDER BY r.id
--          LIMIT :batchSize;"
--
-- 3. 把本批编号写成带双引号的 PostgreSQL 数组字面量，例如 {"run-a","run-b"}。
-- 4. 执行本文件：
--
--    psql -v ON_ERROR_STOP=1 \
--      -v windowStartedAt='...' \
--      -v windowEndedAt='...' \
--      -v batchRunIds='{"run-a","run-b"}' \
--      -f backfill_trace_incomplete_archive_release_gap.sql
--
-- 5. 核对本批影响行数。锁超时会回滚本批，整批重试。然后把 afterRunId 设为本批最后一个
--    运行编号，重复第 2 步，直到不再返回行。

BEGIN;

SET LOCAL lock_timeout = '5s';

UPDATE alphafrog_agent_run AS r
SET trace_incomplete_at = COALESCE(
        r.trace_incomplete_at, :'windowEndedAt'::timestamptz),
    trace_incomplete_reason = COALESCE(
        r.trace_incomplete_reason, 'ARCHIVE_RELEASE_GAP')
WHERE r.id = ANY(:'batchRunIds'::varchar[])
  AND EXISTS (
      SELECT 1 FROM alphafrog_agent_run_event AS e
      WHERE e.run_id = r.id
        AND e.created_at >= :'windowStartedAt'::timestamptz
        AND e.created_at < :'windowEndedAt'::timestamptz
  );

COMMIT;
