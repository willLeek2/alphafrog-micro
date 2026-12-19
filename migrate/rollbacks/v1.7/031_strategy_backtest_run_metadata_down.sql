-- 回退策略回测运行表的元数据列与索引。
--
-- 使用方式：停服务，用 psql 执行本脚本：
--     psql -v ON_ERROR_STOP=1 -f 031_strategy_backtest_run_metadata_down.sql
-- 必须带 ON_ERROR_STOP=1。本脚本不在 migrate.py 的自动迁移序列里，必须由操作者显式执行。
-- 可重复执行：列或索引不存在时对应语句不会报错。
-- 回退会丢掉这些列上已经写入的决策时间、冻结输入和结果摘要。

BEGIN;

DROP INDEX IF EXISTS idx_strategy_backtest_strategy_status_decision;
DROP INDEX IF EXISTS idx_strategy_backtest_decision_at;

ALTER TABLE alphafrog_strategy_backtest_run
    DROP COLUMN IF EXISTS decision_at,
    DROP COLUMN IF EXISTS decision_timezone,
    DROP COLUMN IF EXISTS engine_version,
    DROP COLUMN IF EXISTS data_snapshot_id,
    DROP COLUMN IF EXISTS data_cutoff_at,
    DROP COLUMN IF EXISTS input_version,
    DROP COLUMN IF EXISTS result_hash,
    DROP COLUMN IF EXISTS attempt_no,
    DROP COLUMN IF EXISTS frozen_input_json;

COMMIT;
