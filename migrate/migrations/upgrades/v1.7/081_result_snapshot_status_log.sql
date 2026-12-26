-- 快照状态转换日志。每次状态变化与快照更新同一事务写入。
--
-- 生产执行前只读核查：
-- SELECT to_regclass('public.alphafrog_result_snapshot');
-- SELECT to_regclass('public.alphafrog_result_snapshot_status_log');

CREATE TABLE IF NOT EXISTS alphafrog_result_snapshot_status_log (
    id BIGSERIAL PRIMARY KEY,
    snapshot_id BIGINT NOT NULL REFERENCES alphafrog_result_snapshot (id),
    user_id VARCHAR(64) NOT NULL,
    from_status VARCHAR(16),
    to_status VARCHAR(16) NOT NULL,
    reason VARCHAR(64) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_result_snapshot_status_log_snapshot
    ON alphafrog_result_snapshot_status_log (snapshot_id, created_at);

COMMENT ON TABLE alphafrog_result_snapshot_status_log IS
    '结果快照状态转换记录。from_status 为空表示新建插入。';
