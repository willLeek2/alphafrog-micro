-- 回退 054_portfolio_silo_backfill_trade_holding.sql：把回填的 silo_id 置空。
-- 需要人工执行；不在自动迁移序列里，必须由操作者显式执行。
--
-- 做什么：只把指向 MANUAL 分仓的 silo_id 置回 NULL，不删除任何交易和持仓数据；
-- 指向 DISCIPLINE 分仓的行不动。已知影响：升级之后应用写入、也指向 MANUAL 分仓的行
-- 会被一起置空——回填和正常写入指向的是同一个 MANUAL 分仓，区分不开。
--
-- 顺序要求：必须在回退 055 之前执行（055 的回退要重建旧唯一索引，
-- 先置空会让 MANUAL 和 DISCIPLINE 的持仓变成相同的 NULL 键，旧索引更建不起来，
-- 详见 055 回退脚本的说明）；必须在回退 051、050 之前执行（本脚本还要查分仓表）。
-- 整个分仓升级的回退顺序要整体倒过来：057 → … → 050。
--
-- 幂等说明：第二次执行时已经没有指向 MANUAL 分仓的非空 silo_id，重复执行安全。

BEGIN;

UPDATE alphafrog_portfolio_trade AS t
SET silo_id = NULL
FROM alphafrog_portfolio_silo AS s
WHERE t.silo_id = s.id
  AND s.portfolio_id = t.portfolio_id
  AND s.silo = 'MANUAL';

UPDATE alphafrog_portfolio_holding AS h
SET silo_id = NULL
FROM alphafrog_portfolio_silo AS s
WHERE h.silo_id = s.id
  AND s.portfolio_id = h.portfolio_id
  AND s.silo = 'MANUAL';

COMMIT;
