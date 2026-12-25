-- 回退 074 之前跑这条只读查询。它列出带轨迹不完整标记的运行，以及归档表行数。
-- 结果不要求为空；操作者用来确认回退会丢掉哪些归档和标记。

SELECT id AS run_id, trace_incomplete_at, trace_incomplete_reason
  FROM alphafrog_agent_run
 WHERE trace_incomplete_at IS NOT NULL
    OR (trace_incomplete_reason IS NOT NULL AND btrim(trace_incomplete_reason) <> '');

SELECT COUNT(*) AS archive_row_count
  FROM alphafrog_agent_run_trace_event;
