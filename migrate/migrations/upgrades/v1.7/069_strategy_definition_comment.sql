-- 组合 02：给策略定义新增列加注释。不为旧策略补插版本快照。
--
-- 生产执行本脚本之前，先跑下面的只读核查。这些语句只查询，不写数据。
--
-- 确认 060 四列已存在：
-- SELECT column_name FROM information_schema.columns
--  WHERE table_name = 'alphafrog_strategy_definition'
--    AND column_name IN ('silo_id', 'rank', 'enabled', 'current_version_id');

COMMENT ON COLUMN alphafrog_strategy_definition.silo_id IS
    '纪律分仓主键，指向 alphafrog_portfolio_silo.id；旧策略由 065 回填，允许为空。';
COMMENT ON COLUMN alphafrog_strategy_definition.rank IS
    '同一纪律分仓内的执行名次，1 最先结算；停用仍占原名次。';
COMMENT ON COLUMN alphafrog_strategy_definition.enabled IS
    '是否参与「检查一次」；停用规则不写触发事件。';
COMMENT ON COLUMN alphafrog_strategy_definition.current_version_id IS
    '当前规则版本主键；旧策略没有结构化版本时为空，不伪造版本行。';
