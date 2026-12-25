-- 组合 02：新建规则版本表 alphafrog_strategy_rule_version。
--
-- 每次保存规则插入一行不可改快照。(strategy_id, version_no) 唯一。
-- 本脚本不为旧策略插入伪造的已校验版本。
--
-- 生产执行本脚本之前，先跑下面的只读核查。这些语句只查询，不写数据。
--
-- 确认策略定义表存在：
-- SELECT to_regclass('public.alphafrog_strategy_definition');
--
-- 确认版本表还不存在（返回非空说明本脚本已执行过，直接跳过）：
-- SELECT to_regclass('public.alphafrog_strategy_rule_version');
--
-- 幂等说明：建表带 IF NOT EXISTS，重复执行不会报错。

CREATE TABLE IF NOT EXISTS alphafrog_strategy_rule_version (
    id BIGSERIAL PRIMARY KEY,
    strategy_id BIGINT NOT NULL REFERENCES alphafrog_strategy_definition(id) ON DELETE CASCADE,
    version_no INT NOT NULL,
    snapshot_json JSONB NOT NULL,
    user_id VARCHAR(64) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_strategy_rule_version UNIQUE (strategy_id, version_no)
);

CREATE INDEX IF NOT EXISTS idx_strategy_rule_version_strategy
    ON alphafrog_strategy_rule_version (strategy_id, version_no DESC);
