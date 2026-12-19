-- 平台 01 抓取任务控制面补充：为尝试表增加「实际派发时间」列 dispatched_at。
--
-- 背景：worker_threads 限制的是「已经派发出去但还没结束」的尝试数，尚未派发的人工重试尝试
-- 不应该提前占用并发名额；task_interval_ms 需要记录跨轮次、跨实例共享的上一次实际派发时间。
-- 普通派发 / 自动重试在认领事务里写入 dispatched_at；人工重试先创建 PENDING 尝试并让
-- dispatched_at 保持 NULL（表示等待派发），拿到并发名额和派发间隔后再在同一事务里写入
-- dispatched_at 并清空等待状态。历史数据（本列出现之前创建的尝试）默认都是已派发尝试，
-- 这里用列默认值 CURRENT_TIMESTAMP 填充；如需要更精确的历史派发时间，可在维护窗口按 created_at 回填。
--
-- 幂等说明：ADD COLUMN IF NOT EXISTS 可以重复执行；DEFAULT CURRENT_TIMESTAMP 只在新增列时
-- 填充一次已有行，不会覆盖后续人工重试写入的 NULL（显式插入 NULL 不受默认值影响）。
ALTER TABLE alphafrog_admin_fetch_attempt
    ADD COLUMN IF NOT EXISTS dispatched_at TIMESTAMPTZ DEFAULT CURRENT_TIMESTAMP;

COMMENT ON COLUMN alphafrog_admin_fetch_attempt.dispatched_at IS
    '实际派发时间（普通派发/自动重试/人工重试真正入队的时刻；NULL 表示人工重试已创建但尚未派发）';
