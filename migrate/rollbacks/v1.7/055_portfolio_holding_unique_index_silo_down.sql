-- 回退 055_portfolio_holding_unique_index_silo.sql：删掉带分仓维度的唯一索引，
-- 重建旧唯一索引 uq_portfolio_holding_symbol (portfolio_id, symbol, symbol_type, currency)。
-- 需要人工执行；回退 055 会重建旧唯一索引 uq_portfolio_holding_symbol（仅在所有 silo_id 为 NULL 或每组合只有一个分仓有数据时才可行）。
--
-- 原因：旧索引里没有 silo_id。只要同一个组合里 MANUAL 和 DISCIPLINE 两个分仓
-- 持有同一只代码（symbol、symbol_type、currency 都相同），重建就会因唯一冲突失败。
-- 只有两种情况能重建成功：所有行的 silo_id 都是 NULL（分仓还没启用），
-- 或者每个 (portfolio_id, symbol, symbol_type, currency) 组合只有一个分仓有数据。
-- 下面的 DO 块会先做只读检查，发现这种冲突就中止整段脚本（DROP 也会一起回滚），
-- 不会留下删了新索引、旧索引又建不起来的中间状态。
--
-- 顺序要求：必须在回退 054 之前执行。先回退 054 会把指向 MANUAL 分仓的 silo_id 置空，
-- MANUAL 和 DISCIPLINE 的持仓就变成完全相同的 NULL 键，旧索引更建不起来。
-- 整个分仓升级的回退顺序要整体倒过来：057 → … → 050。
--
-- 幂等说明：DROP INDEX IF EXISTS、CREATE UNIQUE INDEX IF NOT EXISTS，重复执行安全。

BEGIN;

DROP INDEX IF EXISTS uq_portfolio_holding_symbol_silo;

DO $$
BEGIN
    IF EXISTS (
        SELECT 1
        FROM alphafrog_portfolio_holding
        GROUP BY portfolio_id, symbol, symbol_type, currency
        HAVING COUNT(*) > 1
    ) THEN
        RAISE EXCEPTION '同一组合下有多个分仓持有同一代码，旧唯一索引 uq_portfolio_holding_symbol 重建不了，请先人工合并持仓';
    END IF;
END $$;

CREATE UNIQUE INDEX IF NOT EXISTS uq_portfolio_holding_symbol
    ON alphafrog_portfolio_holding (portfolio_id, symbol, symbol_type, currency);

COMMIT;
