-- 模型调用成本明细表：每次逻辑模型调用结束时写入一行。
-- 成功、未定价、词元缺失、服务商失败、超时都保存；不设外键，运行删除后成本行保留到清理任务处理。
--
-- 本脚本全部语句幂等（IF NOT EXISTS），重复执行不报错、不产生重复结构。
-- 不写事务控制语句：迁移执行器把整份文件交给一次执行，由执行器统一提交或回退。
-- 手工回退用 rollbacks/v1.7/070_agent_run_llm_call_cost_down.sql。

CREATE TABLE IF NOT EXISTS alphafrog_agent_run_llm_call_cost (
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
    CONSTRAINT uq_agent_llm_call_cost_run_trace UNIQUE (run_id, trace_id),
    CONSTRAINT chk_agent_llm_call_cost_input_tokens CHECK (input_tokens >= 0),
    CONSTRAINT chk_agent_llm_call_cost_output_tokens CHECK (output_tokens >= 0),
    CONSTRAINT chk_agent_llm_call_cost_cached_tokens CHECK (cached_tokens >= 0),
    CONSTRAINT chk_agent_llm_call_cost_input_unit_price CHECK (input_unit_price >= 0),
    CONSTRAINT chk_agent_llm_call_cost_output_unit_price CHECK (output_unit_price >= 0),
    CONSTRAINT chk_agent_llm_call_cost_cached_input_unit_price CHECK (cached_input_unit_price >= 0),
    CONSTRAINT chk_agent_llm_call_cost_cost_amount CHECK (cost_amount >= 0),
    CONSTRAINT chk_agent_llm_call_cost_billing_status
        CHECK (billing_status IN ('OK','UNPRICED','TOKENS_MISSING','PROVIDER_ERROR','TIMEOUT')),
    CONSTRAINT chk_agent_llm_call_cost_attempt_count CHECK (attempt_count >= 1)
);

-- 同一运行下非空请求编号唯一；空字符串当作没有请求编号，不进入本约束。
CREATE UNIQUE INDEX IF NOT EXISTS uq_agent_llm_call_cost_run_request
    ON alphafrog_agent_run_llm_call_cost (run_id, request_id)
    WHERE request_id IS NOT NULL AND btrim(request_id) <> '';

-- 按运行取回成本行，新调用在前。
CREATE INDEX IF NOT EXISTS idx_agent_llm_call_cost_run_called
    ON alphafrog_agent_run_llm_call_cost (run_id, called_at DESC);

-- 按用户取回成本行，新调用在前。
CREATE INDEX IF NOT EXISTS idx_agent_llm_call_cost_user_called
    ON alphafrog_agent_run_llm_call_cost (user_id, called_at DESC);

-- 按模型名与调用完成时间筛选。
CREATE INDEX IF NOT EXISTS idx_agent_llm_call_cost_model_called
    ON alphafrog_agent_run_llm_call_cost (model_name, called_at);

-- 清理任务按调用完成时间定位并分批归档，id 用于同一时刻的稳定排序。
CREATE INDEX IF NOT EXISTS idx_agent_llm_call_cost_called_cleanup
    ON alphafrog_agent_run_llm_call_cost (called_at, id);

-- 按服务商请求编号对账；空字符串不进入本索引。
CREATE INDEX IF NOT EXISTS idx_agent_llm_call_cost_request
    ON alphafrog_agent_run_llm_call_cost (request_id)
    WHERE request_id IS NOT NULL AND btrim(request_id) <> '';

COMMENT ON TABLE alphafrog_agent_run_llm_call_cost IS
    '模型调用成本明细：一次逻辑调用一行，按 (run_id, trace_id) 幂等；不设外键，运行删除后行保留到清理任务处理。';
COMMENT ON COLUMN alphafrog_agent_run_llm_call_cost.id IS
    '自增主键。';
COMMENT ON COLUMN alphafrog_agent_run_llm_call_cost.record_id IS
    '写入接口返回的稳定业务编号，UUID 去掉横线。';
COMMENT ON COLUMN alphafrog_agent_run_llm_call_cost.run_id IS
    '运行编号，与 alphafrog_agent_run.id 同宽；不设外键，运行删除后成本行保留到清理。';
COMMENT ON COLUMN alphafrog_agent_run_llm_call_cost.user_id IS
    '从运行表 alphafrog_agent_run.user_id 取得的用户编号。';
COMMENT ON COLUMN alphafrog_agent_run_llm_call_cost.trace_id IS
    '与 LlmTrace.traceId 一致，作为逻辑调用归并键。';
COMMENT ON COLUMN alphafrog_agent_run_llm_call_cost.request_id IS
    '服务商请求编号，与 trace_id 分列；空字符串当作没有请求编号。';
COMMENT ON COLUMN alphafrog_agent_run_llm_call_cost.endpoint_name IS
    '入口名。';
COMMENT ON COLUMN alphafrog_agent_run_llm_call_cost.model_name IS
    '实际模型名。';
COMMENT ON COLUMN alphafrog_agent_run_llm_call_cost.phase IS
    '运行阶段。';
COMMENT ON COLUMN alphafrog_agent_run_llm_call_cost.todo_id IS
    '与轨迹对应的待办编号。';
COMMENT ON COLUMN alphafrog_agent_run_llm_call_cost.input_tokens IS
    '输入词元；未取到留空，0 表示计数为零。';
COMMENT ON COLUMN alphafrog_agent_run_llm_call_cost.output_tokens IS
    '输出词元；未取到留空，0 表示计数为零。';
COMMENT ON COLUMN alphafrog_agent_run_llm_call_cost.cached_tokens IS
    '缓存命中词元；未取到留空。';
COMMENT ON COLUMN alphafrog_agent_run_llm_call_cost.price_version IS
    '计价使用的单价版本；未定价为空。';
COMMENT ON COLUMN alphafrog_agent_run_llm_call_cost.price_unit IS
    '有价时为 PER_MILLION_TOKENS。';
COMMENT ON COLUMN alphafrog_agent_run_llm_call_cost.input_unit_price IS
    '计算时输入单价快照。';
COMMENT ON COLUMN alphafrog_agent_run_llm_call_cost.output_unit_price IS
    '计算时输出单价快照。';
COMMENT ON COLUMN alphafrog_agent_run_llm_call_cost.cached_input_unit_price IS
    '计算时缓存输入单价快照。';
COMMENT ON COLUMN alphafrog_agent_run_llm_call_cost.provider_actual_cost IS
    '服务商实际费用，供对账使用，不写入主成本。';
COMMENT ON COLUMN alphafrog_agent_run_llm_call_cost.provider_upstream_cost IS
    '服务商上游费用。';
COMMENT ON COLUMN alphafrog_agent_run_llm_call_cost.provider_cache_discount IS
    '服务商缓存折扣。';
COMMENT ON COLUMN alphafrog_agent_run_llm_call_cost.is_byok IS
    '是否使用调用方自带密钥（BYOK）。';
COMMENT ON COLUMN alphafrog_agent_run_llm_call_cost.cost_amount IS
    '主成本；未定价或词元缺失为空。';
COMMENT ON COLUMN alphafrog_agent_run_llm_call_cost.cost_source IS
    '有金额时为 PRICE_TABLE，其余留空。';
COMMENT ON COLUMN alphafrog_agent_run_llm_call_cost.billing_status IS
    '计费状态，一次调用一个主状态：OK / UNPRICED / TOKENS_MISSING / PROVIDER_ERROR / TIMEOUT。';
COMMENT ON COLUMN alphafrog_agent_run_llm_call_cost.currency IS
    '币种，默认 USD。';
COMMENT ON COLUMN alphafrog_agent_run_llm_call_cost.called_at IS
    '调用完成时间；匹配单价和清理扫描使用本列。';
COMMENT ON COLUMN alphafrog_agent_run_llm_call_cost.attempt_count IS
    '逻辑调用内 HTTP 尝试次数。';
COMMENT ON COLUMN alphafrog_agent_run_llm_call_cost.error_message IS
    '失败摘要。';
COMMENT ON COLUMN alphafrog_agent_run_llm_call_cost.created_at IS
    '入库时间。匹配单价使用 called_at。';
COMMENT ON COLUMN alphafrog_agent_run_llm_call_cost.ext IS
    '附加字段，例如 durationMs。词元、金额、billing_status、called_at 使用表内列。';
