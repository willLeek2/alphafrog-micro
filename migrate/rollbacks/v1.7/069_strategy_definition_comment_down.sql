-- 回退 069_strategy_definition_comment.sql：去掉策略定义新增列的注释。
-- 需要人工执行。回退顺序：069 → 068 → 067 → 066 → 065 → 064 → 063 → 062 → 061 → 060。

BEGIN;

COMMENT ON COLUMN alphafrog_strategy_definition.silo_id IS NULL;
COMMENT ON COLUMN alphafrog_strategy_definition.rank IS NULL;
COMMENT ON COLUMN alphafrog_strategy_definition.enabled IS NULL;
COMMENT ON COLUMN alphafrog_strategy_definition.current_version_id IS NULL;

COMMIT;
