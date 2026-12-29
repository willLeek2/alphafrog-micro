-- 平台 01 子项 A：使用上报补偿扫描的部分索引。
-- 扫描 SQL（AgentRunMapper.selectRootsWithPendingFormUsage）的根运行条件、终态条件与
-- usage_status 条件与这里逐字一致；时间过滤无法进入索引谓词（文本转时间不是不可变表达式）。

CREATE INDEX IF NOT EXISTS idx_agent_run_form_usage_pending
  ON alphafrog_agent_run ((ext -> 'form_experiment' ->> 'usage_status'))
  WHERE status IN ('COMPLETED', 'PARTIAL', 'FAILED', 'CANCELED', 'EXPIRED')
    AND ext -> 'form_experiment' IS NOT NULL
    AND ext -> 'form_experiment' ->> 'usage_status' IN ('PENDING', 'UNCONFIRMED')
    AND COALESCE(ext ->> 'child_run', '') <> 'true'
    AND (COALESCE(ext ->> 'root_run_id', '') = '' OR ext ->> 'root_run_id' = id::text);
