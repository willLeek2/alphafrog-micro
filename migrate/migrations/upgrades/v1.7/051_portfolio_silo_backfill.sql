-- 自建组合分仓 02：给每一个已有组合补齐两条分仓记录。
--
-- 目的：MANUAL 和 DISCIPLINE 各插一条，user_id 抄组合表上的 user_id。
-- 覆盖所有状态（active、archived）和所有类型（REAL、STRATEGY、MODEL）的组合，
-- 不做任何筛选。
--
-- 生产执行本脚本之前，先跑下面的只读核查。这些语句只查询，不写数据。
--
-- 确认分仓表里已有的行和组合表对得上（返回行说明有指向不存在组合的分仓，先处理再执行）：
-- SELECT s.id, s.portfolio_id, s.silo
-- FROM alphafrog_portfolio_silo s
-- LEFT JOIN alphafrog_portfolio p ON p.id = s.portfolio_id
-- WHERE p.id IS NULL;
--
-- 生产执行本脚本之后，跑下面的只读复查。
--
-- 复查一：每个组合必须恰好两条分仓记录，下面的查询必须返回 0 行：
-- SELECT portfolio_id, COUNT(*)
-- FROM alphafrog_portfolio_silo
-- GROUP BY portfolio_id
-- HAVING COUNT(*) <> 2;
--
-- 复查二：分仓总行数必须正好是组合数的两倍：
-- SELECT (SELECT COUNT(*) FROM alphafrog_portfolio) AS portfolio_count,
--        (SELECT COUNT(*) FROM alphafrog_portfolio_silo) AS silo_count;
--
-- 幂等说明：ON CONFLICT (portfolio_id, silo) DO NOTHING，
-- 重复执行不会产生重复行，也不会改已存在分仓的 user_id。

INSERT INTO alphafrog_portfolio_silo (portfolio_id, user_id, silo)
SELECT p.id, p.user_id, 'MANUAL'
FROM alphafrog_portfolio AS p
ON CONFLICT (portfolio_id, silo) DO NOTHING;

INSERT INTO alphafrog_portfolio_silo (portfolio_id, user_id, silo)
SELECT p.id, p.user_id, 'DISCIPLINE'
FROM alphafrog_portfolio AS p
ON CONFLICT (portfolio_id, silo) DO NOTHING;
