-- 组合 02：按组合编号把纪律分仓主键回填到策略定义表。
--
-- 依赖组合 01 已写入 alphafrog_portfolio_silo（050–051）。
-- 只填 silo = DISCIPLINE 且当前 silo_id 为空的行。不为旧策略插入版本行。
--
-- 生产执行本脚本之前，先跑下面的只读核查。这些语句只查询，不写数据。
--
-- 确认分仓表存在：
-- SELECT to_regclass('public.alphafrog_portfolio_silo');
--
-- 确认策略定义表已有 silo_id 列（060）：
-- SELECT column_name FROM information_schema.columns
--  WHERE table_name = 'alphafrog_strategy_definition' AND column_name = 'silo_id';
--
-- 确认待回填行数（有组合但还没有纪律分仓的策略，回填后 silo_id 仍为空）：
-- SELECT COUNT(*) FROM alphafrog_strategy_definition d
--  WHERE d.silo_id IS NULL;
--
-- 幂等说明：只更新 silo_id IS NULL 的行，重复执行不会覆盖已填值。

UPDATE alphafrog_strategy_definition d
SET silo_id = s.id
FROM alphafrog_portfolio_silo s
WHERE d.portfolio_id = s.portfolio_id
  AND s.silo = 'DISCIPLINE'
  AND d.silo_id IS NULL;
