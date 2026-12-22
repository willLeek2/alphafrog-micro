-- 模型调用成本归档表：清理任务把到期成本行原样迁入本表，保留原 id 与 record_id。
-- 列、类型、CHECK、唯一约束与 alphafrog_agent_run_llm_call_cost 相同，另加 archived_at。
-- 重复归档按 record_id 冲突跳过；本版不对归档表做到期清理。
--
-- 本脚本全部语句幂等（IF NOT EXISTS），重复执行不报错、不产生重复结构。
-- 不写事务控制语句：迁移执行器把整份文件交给一次执行，由执行器统一提交或回退。
-- 手工回退用 rollbacks/v1.7/072_agent_llm_call_cost_archive_down.sql。

CREATE TABLE IF NOT EXISTS alphafrog_agent_run_llm_call_cost_archive (
    id BIGSERIAL PRIMARY KEY,
    record_id VARCHAR(64) NOT NULL UNIQUE,
    run_id VARCHAR(64) NOT NULL,
    user_id VARCHAR(64) NOT NULL,
    trace_id VARCHAR(256) NOT NULL,
    request_id VARCHAR(256),
    endpoint_name VARCHAR(64),
    model_name VARCHAR(160) NOT NULL,
    phase VARCHAR(64),
    todo_id VARCHAR(64),
    input_tokens BIGINT,
    output_tokens BIGINT,
    cached_tokens BIGINT,
    price_version VARCHAR(64),
    price_unit VARCHAR(32),
    input_unit_price NUMERIC(20,8),
    output_unit_price NUMERIC(20,8),
    cached_input_unit_price NUMERIC(20,8),
    provider_actual_cost NUMERIC(20,8),
    provider_upstream_cost NUMERIC(20,8),
    provider_cache_discount NUMERIC(20,8),
    is_byok BOOLEAN,
    cost_amount NUMERIC(20,8),
    cost_source VARCHAR(32),
    billing_status VARCHAR(32) NOT NULL,
    currency VARCHAR(8) NOT NULL DEFAULT 'USD',
    called_at TIMESTAMPTZ NOT NULL,
    attempt_count INTEGER,
    error_message VARCHAR(1000),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    ext JSONB,
    archived_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_agent_llm_call_cost_archive_run_trace UNIQUE (run_id, trace_id),
    CONSTRAINT chk_agent_llm_call_cost_archive_input_tokens CHECK (input_tokens >= 0),
    CONSTRAINT chk_agent_llm_call_cost_archive_output_tokens CHECK (output_tokens >= 0),
    CONSTRAINT chk_agent_llm_call_cost_archive_cached_tokens CHECK (cached_tokens >= 0),
    CONSTRAINT chk_agent_llm_call_cost_archive_input_unit_price CHECK (input_unit_price >= 0),
    CONSTRAINT chk_agent_llm_call_cost_archive_output_unit_price CHECK (output_unit_price >= 0),
    CONSTRAINT chk_agent_llm_call_cost_archive_cached_input_unit_price CHECK (cached_input_unit_price >= 0),
    CONSTRAINT chk_agent_llm_call_cost_archive_cost_amount CHECK (cost_amount >= 0),
    CONSTRAINT chk_agent_llm_call_cost_archive_billing_status
        CHECK (billing_status IN ('OK','UNPRICED','TOKENS_MISSING','PROVIDER_ERROR','TIMEOUT')),
    CONSTRAINT chk_agent_llm_call_cost_archive_attempt_count CHECK (attempt_count >= 1)
);

-- 与成本表相同：同一运行下非空请求编号唯一；空字符串不进入本约束。
CREATE UNIQUE INDEX IF NOT EXISTS uq_agent_llm_call_cost_archive_run_request
    ON alphafrog_agent_run_llm_call_cost_archive (run_id, request_id)
    WHERE request_id IS NOT NULL AND btrim(request_id) <> '';

COMMENT ON TABLE alphafrog_agent_run_llm_call_cost_archive IS
    '模型调用成本归档：列与成本表一致并增加 archived_at；插入时保留原 id 与 record_id，按 record_id 去重。';
COMMENT ON COLUMN alphafrog_agent_run_llm_call_cost_archive.id IS
    '主键，归档插入时保留成本表原 id。';
COMMENT ON COLUMN alphafrog_agent_run_llm_call_cost_archive.record_id IS
    '写入接口返回的稳定业务编号；归档去重键，UUID 去掉横线。';
COMMENT ON COLUMN alphafrog_agent_run_llm_call_cost_archive.run_id IS
    '运行编号，与 alphafrog_agent_run.id 同宽；不设外键。';
COMMENT ON COLUMN alphafrog_agent_run_llm_call_cost_archive.user_id IS
    '从运行表 alphafrog_agent_run.user_id 取得的用户编号。';
COMMENT ON COLUMN alphafrog_agent_run_llm_call_cost_archive.trace_id IS
    '与 LlmTrace.traceId 一致，作为逻辑调用归并键。';
COMMENT ON COLUMN alphafrog_agent_run_llm_call_cost_archive.request_id IS
    '服务商请求编号，与 trace_id 分列；空字符串当作没有请求编号。';
COMMENT ON COLUMN alphafrog_agent_run_llm_call_cost_archive.endpoint_name IS
    '入口名。';
COMMENT ON COLUMN alphafrog_agent_run_llm_call_cost_archive.model_name IS
    '实际模型名。';
COMMENT ON COLUMN alphafrog_agent_run_llm_call_cost_archive.phase IS
    '运行阶段。';
COMMENT ON COLUMN alphafrog_agent_run_llm_call_cost_archive.todo_id IS
    '与轨迹对应的待办编号。';
COMMENT ON COLUMN alphafrog_agent_run_llm_call_cost_archive.input_tokens IS
    '输入词元；未取到留空，0 表示计数为零。';
COMMENT ON COLUMN alphafrog_agent_run_llm_call_cost_archive.output_tokens IS
    '输出词元；未取到留空，0 表示计数为零。';
COMMENT ON COLUMN alphafrog_agent_run_llm_call_cost_archive.cached_tokens IS
    '缓存命中词元；未取到留空。';
COMMENT ON COLUMN alphafrog_agent_run_llm_call_cost_archive.price_version IS
    '计价使用的单价版本；未定价为空。';
COMMENT ON COLUMN alphafrog_agent_run_llm_call_cost_archive.price_unit IS
    '有价时为 PER_MILLION_TOKENS。';
COMMENT ON COLUMN alphafrog_agent_run_llm_call_cost_archive.input_unit_price IS
    '计算时输入单价快照。';
COMMENT ON COLUMN alphafrog_agent_run_llm_call_cost_archive.output_unit_price IS
    '计算时输出单价快照。';
COMMENT ON COLUMN alphafrog_agent_run_llm_call_cost_archive.cached_input_unit_price IS
    '计算时缓存输入单价快照。';
COMMENT ON COLUMN alphafrog_agent_run_llm_call_cost_archive.provider_actual_cost IS
    '服务商实际费用，供对账使用，不写入主成本。';
COMMENT ON COLUMN alphafrog_agent_run_llm_call_cost_archive.provider_upstream_cost IS
    '服务商上游费用。';
COMMENT ON COLUMN alphafrog_agent_run_llm_call_cost_archive.provider_cache_discount IS
    '服务商缓存折扣。';
COMMENT ON COLUMN alphafrog_agent_run_llm_call_cost_archive.is_byok IS
    '是否使用调用方自带密钥（BYOK）。';
COMMENT ON COLUMN alphafrog_agent_run_llm_call_cost_archive.cost_amount IS
    '主成本；未定价或词元缺失为空。';
COMMENT ON COLUMN alphafrog_agent_run_llm_call_cost_archive.cost_source IS
    '有金额时为 PRICE_TABLE，其余留空。';
COMMENT ON COLUMN alphafrog_agent_run_llm_call_cost_archive.billing_status IS
    '计费状态，一次调用一个主状态：OK / UNPRICED / TOKENS_MISSING / PROVIDER_ERROR / TIMEOUT。';
COMMENT ON COLUMN alphafrog_agent_run_llm_call_cost_archive.currency IS
    '币种，默认 USD。';
COMMENT ON COLUMN alphafrog_agent_run_llm_call_cost_archive.called_at IS
    '调用完成时间；匹配单价和清理扫描使用本列。';
COMMENT ON COLUMN alphafrog_agent_run_llm_call_cost_archive.attempt_count IS
    '逻辑调用内 HTTP 尝试次数。';
COMMENT ON COLUMN alphafrog_agent_run_llm_call_cost_archive.error_message IS
    '失败摘要。';
COMMENT ON COLUMN alphafrog_agent_run_llm_call_cost_archive.created_at IS
    '原成本行入库时间。';
COMMENT ON COLUMN alphafrog_agent_run_llm_call_cost_archive.ext IS
    '附加字段，例如 durationMs。词元、金额、billing_status、called_at 使用表内列。';
COMMENT ON COLUMN alphafrog_agent_run_llm_call_cost_archive.archived_at IS
    '迁入归档表的时间。';
