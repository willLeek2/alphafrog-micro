-- 组合 02：新建触发事件表 alphafrog_strategy_trigger_event。
--
-- 一次「检查一次」里，每套启用且有结构化版本的规则写一行。
-- (check_batch_id, strategy_id) 唯一。没到点也写未触发。
--
-- 生产执行本脚本之前，先跑下面的只读核查。这些语句只查询，不写数据。
--
-- 确认策略定义表存在：
-- SELECT to_regclass('public.alphafrog_strategy_definition');
--
-- 确认触发事件表还不存在：
-- SELECT to_regclass('public.alphafrog_strategy_trigger_event');
--
-- 幂等说明：建表带 IF NOT EXISTS，重复执行不会报错。

CREATE TABLE IF NOT EXISTS alphafrog_strategy_trigger_event (
    id BIGSERIAL PRIMARY KEY,
    check_batch_id VARCHAR(64) NOT NULL,
    portfolio_id BIGINT NOT NULL REFERENCES alphafrog_portfolio(id) ON DELETE CASCADE,
    silo_id BIGINT,
    strategy_id BIGINT NOT NULL REFERENCES alphafrog_strategy_definition(id) ON DELETE CASCADE,
    rule_version_id BIGINT REFERENCES alphafrog_strategy_rule_version(id) ON DELETE SET NULL,
    rank INT,
    checked_at TIMESTAMPTZ NOT NULL,
    trigger_mode VARCHAR(32),
    fired BOOLEAN NOT NULL DEFAULT FALSE,
    target_group_used VARCHAR(16),
    reason_code VARCHAR(64),
    reason_text VARCHAR(500),
    price_status VARCHAR(32),
    target_weights_json JSONB NOT NULL DEFAULT '{}'::jsonb,
    order_summary_json JSONB NOT NULL DEFAULT '[]'::jsonb,
    rule_snapshot_json JSONB NOT NULL DEFAULT '{}'::jsonb,
    user_id VARCHAR(64) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_strategy_trigger_event_batch_strategy UNIQUE (check_batch_id, strategy_id)
);
