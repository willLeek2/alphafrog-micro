-- 组合计算输入版本。同一组合下相同 input_hash 复用 version_no。
--
-- 生产执行前只读核查：
-- SELECT to_regclass('public.alphafrog_portfolio');
-- SELECT to_regclass('public.alphafrog_portfolio_input_version');

CREATE TABLE IF NOT EXISTS alphafrog_portfolio_input_version (
    id BIGSERIAL PRIMARY KEY,
    portfolio_id BIGINT NOT NULL REFERENCES alphafrog_portfolio (id),
    user_id VARCHAR(64) NOT NULL,
    version_no INT NOT NULL,
    input_hash VARCHAR(64) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE UNIQUE INDEX IF NOT EXISTS uq_portfolio_input_version_hash
    ON alphafrog_portfolio_input_version (portfolio_id, input_hash);

CREATE UNIQUE INDEX IF NOT EXISTS uq_portfolio_input_version_no
    ON alphafrog_portfolio_input_version (portfolio_id, version_no);

COMMENT ON TABLE alphafrog_portfolio_input_version IS
    '组合回测输入版本。哈希相同则复用 version_no，不同则加一。';
