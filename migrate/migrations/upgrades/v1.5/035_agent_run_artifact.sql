-- 沙箱收割产物元数据：文件落盘当下写入主库，列表和下载按本表读取。
-- 首版类型一律 run_output。幂等身份是 (run_id, task_id, filename)。
--
-- 本脚本全部语句幂等（IF NOT EXISTS），重复执行不报错、不产生重复结构。
-- 不写事务控制语句：迁移执行器把整份文件交给一次 cur.execute，再在同一个事务里写台账行。

CREATE TABLE IF NOT EXISTS alphafrog_agent_run_artifact (
    id BIGSERIAL PRIMARY KEY,
    artifact_id VARCHAR(128) NOT NULL,
    run_id VARCHAR(64) NOT NULL REFERENCES alphafrog_agent_run(id) ON DELETE CASCADE,
    user_id VARCHAR(64) NOT NULL,
    task_id VARCHAR(256) NOT NULL,
    tool_call_id VARCHAR(256),
    artifact_type VARCHAR(32) NOT NULL DEFAULT 'run_output',
    filename VARCHAR(256) NOT NULL,
    relative_path VARCHAR(1024) NOT NULL,
    content_type VARCHAR(128) NOT NULL,
    size_bytes BIGINT NOT NULL,
    checksum VARCHAR(64) NOT NULL,
    source VARCHAR(64) NOT NULL,
    produced_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT agent_run_artifact_type_check
        CHECK (artifact_type = 'run_output'),
    CONSTRAINT agent_run_artifact_filename_not_blank_check
        CHECK (length(btrim(filename)) > 0),
    CONSTRAINT agent_run_artifact_relative_path_not_blank_check
        CHECK (length(btrim(relative_path)) > 0),
    CONSTRAINT agent_run_artifact_size_check
        CHECK (size_bytes >= 0),
    CONSTRAINT uq_agent_run_artifact_identity
        UNIQUE (run_id, task_id, filename),
    CONSTRAINT uq_agent_run_artifact_id
        UNIQUE (artifact_id)
);

CREATE INDEX IF NOT EXISTS idx_agent_run_artifact_run
    ON alphafrog_agent_run_artifact(run_id, produced_at DESC);

COMMENT ON TABLE alphafrog_agent_run_artifact IS
    '沙箱收割产物元数据：一次任务一个文件名一行；相对路径只相对 artifactRoot。';
COMMENT ON COLUMN alphafrog_agent_run_artifact.artifact_id IS
    '列表和下载使用的稳定标识；由运行、任务、文件名确定性生成。';
COMMENT ON COLUMN alphafrog_agent_run_artifact.relative_path IS
    '文件相对 artifactRoot 的路径，正斜杠分隔，不含盘符与根前缀。';
COMMENT ON COLUMN alphafrog_agent_run_artifact.artifact_type IS
    '产物类型；首版一律 run_output。';
COMMENT ON COLUMN alphafrog_agent_run_artifact.source IS
    '写入来源，例如 sandbox_harvest。';
