-- 自建组合分仓 05：给存量交易和持仓回填 silo_id。
--
-- 目的：把两张表里 silo_id 还是 NULL 的行，统一指到各自组合的 MANUAL 分仓上。
-- 历史流水和持仓全部归属手工仓；纪律仓的数据从升级之后由业务另行写入。
--
-- 生产执行本脚本之前，先跑下面的只读核查。这些语句只查询，不写数据。
--
-- 确认没有孤儿流水和孤儿持仓（组合表里查不到的组合）。
-- 有结果行时这些行回填不了，silo_id 会留在 NULL，先清理或找回组合再执行：
-- SELECT t.id, t.portfolio_id
-- FROM alphafrog_portfolio_trade t
-- LEFT JOIN alphafrog_portfolio p ON p.id = t.portfolio_id
-- WHERE p.id IS NULL;
-- SELECT h.id, h.portfolio_id
-- FROM alphafrog_portfolio_holding h
-- LEFT JOIN alphafrog_portfolio p ON p.id = h.portfolio_id
-- WHERE p.id IS NULL;
--
-- 确认每个组合都有 MANUAL 分仓（051 复查一没过就会出现在这里）：
-- SELECT p.id
-- FROM alphafrog_portfolio p
-- WHERE NOT EXISTS (
--     SELECT 1
--     FROM alphafrog_portfolio_silo s
--     WHERE s.portfolio_id = p.id AND s.silo = 'MANUAL'
-- );
--
-- 生产执行本脚本之后，跑下面的只读复查。两个数字都必须是 0，
-- 确认是 0 之后才能执行 055（055 会把 silo_id 放进唯一索引，还有 NULL 的话约束就不生效）：
-- SELECT COUNT(*) FROM alphafrog_portfolio_trade WHERE silo_id IS NULL;
-- SELECT COUNT(*) FROM alphafrog_portfolio_holding WHERE silo_id IS NULL;
--
-- 幂等说明：只更新 silo_id IS NULL 的行，重复执行不会改动已经回填的行。

UPDATE alphafrog_portfolio_trade AS t
SET silo_id = (
    SELECT s.id
    FROM alphafrog_portfolio_silo AS s
    WHERE s.portfolio_id = t.portfolio_id
      AND s.silo = 'MANUAL'
)
WHERE t.silo_id IS NULL;

UPDATE alphafrog_portfolio_holding AS h
SET silo_id = (
    SELECT s.id
    FROM alphafrog_portfolio_silo AS s
    WHERE s.portfolio_id = h.portfolio_id
      AND s.silo = 'MANUAL'
)
WHERE h.silo_id IS NULL;
