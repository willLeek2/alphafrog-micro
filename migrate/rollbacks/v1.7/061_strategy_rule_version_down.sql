-- 回退 061_strategy_rule_version.sql：删除规则版本表。
-- 需要人工执行。必须先回退 067 去掉 current_version_id 外键，以及 063 触发事件表对版本的引用。
-- 版本快照不可恢复。幂等说明：DROP TABLE IF EXISTS，重复执行安全。

BEGIN;

DROP TABLE IF EXISTS alphafrog_strategy_rule_version;

COMMIT;
