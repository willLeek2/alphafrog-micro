-- 回退 064_backtest_rule_snapshot.sql：删除回测表 rule_snapshot_json 列。
-- 需要人工执行。列里的快照会一起删掉，不可恢复。
-- 幂等说明：DROP COLUMN IF EXISTS，重复执行安全。

BEGIN;

ALTER TABLE alphafrog_strategy_backtest_run
    DROP COLUMN IF EXISTS rule_snapshot_json;

COMMIT;
