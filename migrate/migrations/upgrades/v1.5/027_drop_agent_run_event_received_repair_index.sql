-- 接收事实修补任务已经下线，这条扫描索引没有查询再使用。
-- 010 已经在 v1.5 升级链里建过索引；已经跑过 010 的库用本脚本删掉它。
DROP INDEX IF EXISTS idx_agent_run_event_received_created;
