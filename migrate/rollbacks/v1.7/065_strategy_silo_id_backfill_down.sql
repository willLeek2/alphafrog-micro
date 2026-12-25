-- 回退 065_strategy_silo_id_backfill.sql：把策略定义上的 silo_id 置空。
-- 需要人工执行。必须先回退 067 去掉外键。
-- 无法区分 065 回填值和之后新建规则写入的值，一律置空。

BEGIN;

UPDATE alphafrog_strategy_definition
SET silo_id = NULL
WHERE silo_id IS NOT NULL;

COMMIT;
