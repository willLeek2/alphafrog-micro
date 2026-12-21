-- 运行轨迹长期明细表：按调用保存提示词、思维链、模型输出、工具参数、工具输出与原始请求响应分片。
-- 每条记录自带到期时间 expires_at，清理任务按该列分批删除；不设外键，运行删除后明细保留到各自到期。
--
-- 本脚本全部语句幂等（IF NOT EXISTS），重复执行不报错、不产生重复结构。
-- 不写事务控制语句：迁移执行器把整份文件交给一次执行，由执行器统一提交或回退。
-- 手工回退用 rollbacks/v1.7/010_agent_run_trace_detail_down.sql。

CREATE TABLE IF NOT EXISTS alphafrog_agent_run_trace_detail (
    id BIGSERIAL PRIMARY KEY,
    run_id VARCHAR(64) NOT NULL,
    call_seq BIGINT NOT NULL,
    trace_id VARCHAR(256) NOT NULL,
    content_type VARCHAR(32) NOT NULL,
    chunk_no INTEGER NOT NULL DEFAULT 0,
    chunk_total INTEGER NOT NULL DEFAULT 1,
    content TEXT NOT NULL,
    content_truncated BOOLEAN NOT NULL DEFAULT FALSE,
    occurred_at TIMESTAMPTZ NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_agent_run_trace_detail_chunk UNIQUE (run_id, trace_id, content_type, chunk_no),
    CONSTRAINT chk_agent_run_trace_detail_content_type
        CHECK (content_type IN ('PROMPT','REASONING','MODEL_OUTPUT','TOOL_PARAMS','TOOL_OUTPUT','RAW_HTTP')),
    CONSTRAINT chk_agent_run_trace_detail_chunk_no CHECK (chunk_no >= 0),
    CONSTRAINT chk_agent_run_trace_detail_chunk_total CHECK (chunk_total >= 1),
    CONSTRAINT chk_agent_run_trace_detail_chunk_range CHECK (chunk_no < chunk_total)
);

-- 按运行取回明细时按 (call_seq, id) 顺序读取；同一 trace_id 的多类内容和分片序号并列时靠 id 兜底。
CREATE INDEX IF NOT EXISTS idx_agent_run_trace_detail_run_seq
    ON alphafrog_agent_run_trace_detail (run_id, call_seq, id);

-- 清理任务按记录自身到期时间定位并分批删除，避免全表扫描。
CREATE INDEX IF NOT EXISTS idx_agent_run_trace_detail_expires
    ON alphafrog_agent_run_trace_detail (expires_at, id);

COMMENT ON TABLE alphafrog_agent_run_trace_detail IS
    '运行轨迹长期明细：一次调用的一类内容按分片一行保存脱敏后的原文，不设外键，按 expires_at 到期清理。';
COMMENT ON COLUMN alphafrog_agent_run_trace_detail.id IS
    '自增主键；同一调用序号下分片并列时按本列排序兜底。';
COMMENT ON COLUMN alphafrog_agent_run_trace_detail.run_id IS
    '运行编号，与 alphafrog_agent_run.id 同宽；不设外键，运行删除后明细保留到到期。';
COMMENT ON COLUMN alphafrog_agent_run_trace_detail.call_seq IS
    '调用序号，只用于排序、不保证连续；同一 trace_id 的六类内容共用同一值，同一运行内不同 trace_id 不共用同一值。';
COMMENT ON COLUMN alphafrog_agent_run_trace_detail.trace_id IS
    '调用编号：模型调用用 llmTraceId，工具调用用持久化工具调用编号；幂等键组成部分，宽度对齐现有 256 字符工具编号。';
COMMENT ON COLUMN alphafrog_agent_run_trace_detail.content_type IS
    '内容类型英文短码：PROMPT/REASONING/MODEL_OUTPUT/TOOL_PARAMS/TOOL_OUTPUT/RAW_HTTP。';
COMMENT ON COLUMN alphafrog_agent_run_trace_detail.chunk_no IS
    '分片序号，从 0 开始。';
COMMENT ON COLUMN alphafrog_agent_run_trace_detail.chunk_total IS
    '该内容的总分片数；读取拼回时用于校验完整性。';
COMMENT ON COLUMN alphafrog_agent_run_trace_detail.content IS
    '分片文本，写入前已脱敏并按上限截断；单片人为上限 10 万字符，不是数据库字段上限。';
COMMENT ON COLUMN alphafrog_agent_run_trace_detail.content_truncated IS
    '该内容是否被配置上限截断；同一内容的所有分片取相同值，供只读页提示完整内容未留存。';
COMMENT ON COLUMN alphafrog_agent_run_trace_detail.occurred_at IS
    '调用完成或内容产生时的服务端时间；保留期从该时间起算。';
COMMENT ON COLUMN alphafrog_agent_run_trace_detail.expires_at IS
    '记录到期时间，等于准备负载时的热配置保留天数加到 occurred_at；清理任务只按本列判断到期。';
COMMENT ON COLUMN alphafrog_agent_run_trace_detail.created_at IS
    '写库时间。';
