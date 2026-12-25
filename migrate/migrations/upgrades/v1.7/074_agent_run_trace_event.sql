-- 运行事件归档表：保存现有事件裁剪前、凭据替换后的文本；运行表增加轨迹不完整标记。
-- 归档行按 (run_id, seq) 去重，自带 expires_at，不设运行外键。
--
-- 本脚本全部语句幂等（IF NOT EXISTS），重复执行不报错、不产生重复结构。
-- 不写事务控制语句：迁移执行器把整份文件交给一次执行，由执行器统一提交或回退。
-- 手工回退用 rollbacks/v1.7/074_agent_run_trace_event_down.sql。
-- 回退前只读核查见 migrate/ops/precheck_074_agent_run_trace_event.sql。

SET LOCAL lock_timeout = '5s';

CREATE TABLE IF NOT EXISTS alphafrog_agent_run_trace_event (
    id BIGSERIAL PRIMARY KEY,
    run_id VARCHAR(64) NOT NULL,
    user_id VARCHAR(64) NOT NULL,
    seq INTEGER NOT NULL,
    event_type VARCHAR(64) NOT NULL,
    payload_json TEXT NOT NULL,
    payload_truncated BOOLEAN NOT NULL,
    payload_digest CHAR(64) NOT NULL,
    trace_id VARCHAR(256),
    source VARCHAR(16) NOT NULL,
    dedupe_key VARCHAR(255),
    occurred_at TIMESTAMPTZ NOT NULL,
    archived_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    expires_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT alphafrog_agent_run_trace_event_run_id_seq_key UNIQUE (run_id, seq)
);

CREATE INDEX IF NOT EXISTS idx_agent_run_trace_event_run_trace
    ON alphafrog_agent_run_trace_event (run_id, trace_id, seq)
    WHERE trace_id IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_agent_run_trace_event_expires
    ON alphafrog_agent_run_trace_event (expires_at, id);

ALTER TABLE alphafrog_agent_run
    ADD COLUMN IF NOT EXISTS trace_incomplete_at TIMESTAMPTZ;

ALTER TABLE alphafrog_agent_run
    ADD COLUMN IF NOT EXISTS trace_incomplete_reason VARCHAR(64);

COMMENT ON TABLE alphafrog_agent_run_trace_event IS
    '运行事件归档：保存裁剪前并完成凭据替换的事件文本，按 (run_id, seq) 去重，按 expires_at 到期清理，不设外键。';
COMMENT ON COLUMN alphafrog_agent_run_trace_event.id IS
    '自增主键。';
COMMENT ON COLUMN alphafrog_agent_run_trace_event.run_id IS
    '运行编号，与现有事件表同宽；不设外键，运行删除后归档保留到到期。';
COMMENT ON COLUMN alphafrog_agent_run_trace_event.user_id IS
    '写入时的运行发起人副本，只用于展示和核对。';
COMMENT ON COLUMN alphafrog_agent_run_trace_event.seq IS
    '现有事件实际提交的序号，不重新分配。';
COMMENT ON COLUMN alphafrog_agent_run_trace_event.event_type IS
    '与现有持久事件一致的类型。';
COMMENT ON COLUMN alphafrog_agent_run_trace_event.payload_json IS
    '裁剪前文本，写库前按现有规则替换凭据；不一定仍是合法 JSON。';
COMMENT ON COLUMN alphafrog_agent_run_trace_event.payload_truncated IS
    '正常写入固定为 false，表示此行不是现有大小规则生成的摘要。';
COMMENT ON COLUMN alphafrog_agent_run_trace_event.payload_digest IS
    '归档文本的 SHA-256 小写十六进制。';
COMMENT ON COLUMN alphafrog_agent_run_trace_event.trace_id IS
    '从裁剪前原始 JSON 提取的调用编号；无效时为空。';
COMMENT ON COLUMN alphafrog_agent_run_trace_event.source IS
    '本版固定为 LIVE。';
COMMENT ON COLUMN alphafrog_agent_run_trace_event.dedupe_key IS
    '规范行的逻辑去重键；普通追加为空。';
COMMENT ON COLUMN alphafrog_agent_run_trace_event.occurred_at IS
    '现有事件规范行的 created_at。';
COMMENT ON COLUMN alphafrog_agent_run_trace_event.archived_at IS
    '归档写入事务的数据库时间。';
COMMENT ON COLUMN alphafrog_agent_run_trace_event.expires_at IS
    '记录到期时间，等于 occurred_at 加上写入时保留天数。';
COMMENT ON COLUMN alphafrog_agent_run.trace_incomplete_at IS
    '首次归档专用失败时间；后续成功不清除。';
COMMENT ON COLUMN alphafrog_agent_run.trace_incomplete_reason IS
    '首次归档专用失败原因码，宽度 64。';
