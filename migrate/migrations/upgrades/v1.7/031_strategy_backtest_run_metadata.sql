-- 策略回测运行表补决策时间、引擎版本、数据快照、冻结输入等元数据列。
-- 列允许为空，旧 pending 任务升级后仍可被消费端读取并按缺失字段记失败。

ALTER TABLE alphafrog_strategy_backtest_run
    ADD COLUMN IF NOT EXISTS decision_at TIMESTAMPTZ,
    ADD COLUMN IF NOT EXISTS decision_timezone VARCHAR(64),
    ADD COLUMN IF NOT EXISTS engine_version VARCHAR(64),
    ADD COLUMN IF NOT EXISTS data_snapshot_id VARCHAR(128),
    ADD COLUMN IF NOT EXISTS data_cutoff_at TIMESTAMPTZ,
    ADD COLUMN IF NOT EXISTS input_version VARCHAR(128),
    ADD COLUMN IF NOT EXISTS result_hash VARCHAR(64),
    ADD COLUMN IF NOT EXISTS attempt_no INT,
    ADD COLUMN IF NOT EXISTS frozen_input_json TEXT;

CREATE INDEX IF NOT EXISTS idx_strategy_backtest_strategy_status_decision
    ON alphafrog_strategy_backtest_run (strategy_id, status, decision_at);

CREATE INDEX IF NOT EXISTS idx_strategy_backtest_decision_at
    ON alphafrog_strategy_backtest_run (decision_at);
