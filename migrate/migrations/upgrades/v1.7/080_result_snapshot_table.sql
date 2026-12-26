-- 组合计算结果快照表。保存用户认可的回测结果原文，保存后内容不再改写。
-- portfolio_id 引用组合，不加级联删除：组合归档后快照行仍保留。
--
-- 生产执行前只读核查：
-- SELECT to_regclass('public.alphafrog_portfolio');
-- SELECT to_regclass('public.alphafrog_result_snapshot');
--
-- 幂等说明：建表带 IF NOT EXISTS，重复执行不会报错。

CREATE TABLE IF NOT EXISTS alphafrog_result_snapshot (
    id BIGSERIAL PRIMARY KEY,
    user_id VARCHAR(64) NOT NULL,
    portfolio_id BIGINT NOT NULL REFERENCES alphafrog_portfolio (id),
    result_no VARCHAR(64) NOT NULL,
    result_category VARCHAR(64) NOT NULL,
    result_kind VARCHAR(64) NOT NULL,
    version_chain_id VARCHAR(128) NOT NULL,
    version_seq INT NOT NULL,
    status VARCHAR(16) NOT NULL CHECK (status IN ('AVAILABLE', 'EXPIRED', 'SUPERSEDED', 'ARCHIVED')),
    status_changed_at TIMESTAMPTZ NOT NULL,
    attempt_no INT NOT NULL,
    portfolio_version INT NOT NULL,
    portfolio_input_hash VARCHAR(64) NOT NULL,
    content_canonical TEXT NOT NULL,
    content_sha256 VARCHAR(64) NOT NULL,
    source_result_hash VARCHAR(64),
    source_run_id BIGINT,
    temporary_result_id BIGINT,
    idempotency_key VARCHAR(128),
    superseded_by_snapshot_id BIGINT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_result_snapshot_user_portfolio
    ON alphafrog_result_snapshot (user_id, portfolio_id, created_at DESC);

CREATE INDEX IF NOT EXISTS idx_result_snapshot_chain
    ON alphafrog_result_snapshot (version_chain_id, version_seq);

COMMENT ON TABLE alphafrog_result_snapshot IS
    '用户认可的组合计算结果快照。content_canonical 保存规范化原文，读取时只读本行。';
COMMENT ON COLUMN alphafrog_result_snapshot.content_canonical IS
    '无空白、键有序的冻结 JSON 原文，用 TEXT 保持字节不变。';
COMMENT ON COLUMN alphafrog_result_snapshot.content_sha256 IS
    'content_canonical UTF-8 字节的 SHA-256 小写十六进制。';
