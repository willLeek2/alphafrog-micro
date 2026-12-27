-- 组合 02：给当前版本指针和分仓主键加外键。
--
-- current_version_id 允许空，指向 alphafrog_strategy_rule_version(id)。
-- silo_id 指向 alphafrog_portfolio_silo(id)，依赖 065 回填和组合 01 的分仓表。
--
-- 生产执行本脚本之前，先跑下面的只读核查。这些语句只查询，不写数据。
--
-- 确认版本表、分仓表存在：
-- SELECT to_regclass('public.alphafrog_strategy_rule_version');
-- SELECT to_regclass('public.alphafrog_portfolio_silo');
--
-- 确认没有指向不存在版本或分仓的行（返回空才加外键）：
-- SELECT COUNT(*) FROM alphafrog_strategy_definition d
--  WHERE d.current_version_id IS NOT NULL
--    AND NOT EXISTS (SELECT 1 FROM alphafrog_strategy_rule_version v WHERE v.id = d.current_version_id);
-- SELECT COUNT(*) FROM alphafrog_strategy_definition d
--  WHERE d.silo_id IS NOT NULL
--    AND NOT EXISTS (SELECT 1 FROM alphafrog_portfolio_silo s WHERE s.id = d.silo_id);
--
-- 幂等说明：先按约束名删除再添加，重复执行不会报错。

ALTER TABLE alphafrog_strategy_definition
    DROP CONSTRAINT IF EXISTS fk_strategy_current_version;

ALTER TABLE alphafrog_strategy_definition
    ADD CONSTRAINT fk_strategy_current_version
        FOREIGN KEY (current_version_id)
        REFERENCES alphafrog_strategy_rule_version (id);

ALTER TABLE alphafrog_strategy_definition
    DROP CONSTRAINT IF EXISTS fk_strategy_silo;

ALTER TABLE alphafrog_strategy_definition
    ADD CONSTRAINT fk_strategy_silo
        FOREIGN KEY (silo_id)
        REFERENCES alphafrog_portfolio_silo (id);
