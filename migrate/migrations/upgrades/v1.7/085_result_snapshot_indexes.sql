-- 结果快照唯一索引。四条都用 CREATE UNIQUE INDEX IF NOT EXISTS，含两条带 WHERE 的部分索引。
--
-- 生产执行前只读核查：
-- SELECT to_regclass('public.alphafrog_result_snapshot');

CREATE UNIQUE INDEX IF NOT EXISTS uq_result_snapshot_result_no
    ON alphafrog_result_snapshot (result_no);

CREATE UNIQUE INDEX IF NOT EXISTS uq_result_snapshot_idempotency
    ON alphafrog_result_snapshot (user_id, portfolio_id, idempotency_key)
    WHERE idempotency_key IS NOT NULL;

CREATE UNIQUE INDEX IF NOT EXISTS uq_result_snapshot_chain_seq
    ON alphafrog_result_snapshot (version_chain_id, version_seq);

CREATE UNIQUE INDEX IF NOT EXISTS uq_result_snapshot_chain_available
    ON alphafrog_result_snapshot (version_chain_id)
    WHERE status = 'AVAILABLE';
