-- 重算产生的临时结果。未点保存前不进快照表。
-- 到期任务按 expires_at 条件删除，不写快照状态日志。
--
-- 生产执行前只读核查：
-- SELECT to_regclass('public.alphafrog_portfolio');
-- SELECT to_regclass('public.alphafrog_temporary_result');

CREATE TABLE IF NOT EXISTS alphafrog_temporary_result (
    id BIGSERIAL PRIMARY KEY,
    user_id VARCHAR(64) NOT NULL,
    portfolio_id BIGINT NOT NULL REFERENCES alphafrog_portfolio (id),
    source_snapshot_id BIGINT REFERENCES alphafrog_result_snapshot (id),
    run_id BIGINT,
    status VARCHAR(16) NOT NULL CHECK (status IN ('pending', 'completed', 'blocked', 'failed')),
    payload TEXT,
    message VARCHAR(500),
    expires_at TIMESTAMPTZ NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_temporary_result_user_portfolio
    ON alphafrog_temporary_result (user_id, portfolio_id, created_at DESC);

CREATE INDEX IF NOT EXISTS idx_temporary_result_expires
    ON alphafrog_temporary_result (expires_at);

CREATE INDEX IF NOT EXISTS idx_temporary_result_run
    ON alphafrog_temporary_result (run_id);

COMMENT ON TABLE alphafrog_temporary_result IS
    '按最新数据重算得到的临时结果。status=completed 才允许保存为快照。';
COMMENT ON COLUMN alphafrog_temporary_result.expires_at IS
    '创建时写入，默认创建时刻加 30 个自然日。到期任务按 id 与 expires_at 条件删除。';
