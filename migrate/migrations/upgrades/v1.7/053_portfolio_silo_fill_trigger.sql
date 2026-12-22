-- 自建组合分仓 04：插入交易、持仓时自动补默认分仓。
--
-- 目的：新建一个函数 alphafrog_portfolio_fill_silo_id()，在交易表和持仓表上各挂一个
-- BEFORE INSERT 触发器。插入时如果 silo_id 还是 NULL，就查这个组合的 MANUAL 分仓，
-- 把它的 id 填进 silo_id。也就是说，应用没有指定分仓的新数据一律记到手工仓。
-- 触发器只挂在 INSERT 上，UPDATE、DELETE 不做任何事；
-- 函数里再判断一次 TG_OP，防止以后有人把它误挂到 UPDATE 触发器上改动已有数据。
-- 组合查不到 MANUAL 分仓（例如孤儿数据）时 silo_id 保持 NULL 不报错，
-- 和 052 头部说明的孤儿行为一致。
--
-- 生产执行本脚本之前，先跑下面的只读核查。这些语句只查询，不写数据。
--
-- 确认每个组合都有 MANUAL 分仓。下面的查询返回了组合 id，说明该组合缺 MANUAL 分仓，
-- 插入流水时 silo_id 会被留成 NULL，先回 051 补齐再执行：
-- SELECT p.id
-- FROM alphafrog_portfolio p
-- WHERE NOT EXISTS (
--     SELECT 1
--     FROM alphafrog_portfolio_silo s
--     WHERE s.portfolio_id = p.id AND s.silo = 'MANUAL'
-- );
--
-- 确认两个触发器名当前没有被别的触发器占用（返回行说明已存在同名触发器，
-- 先确认来源再执行；本脚本会用同名触发器覆盖）：
-- SELECT tgname, tgrelid::regclass AS table_name
-- FROM pg_trigger
-- WHERE tgname IN ('trg_portfolio_trade_silo_fill', 'trg_portfolio_holding_silo_fill')
--   AND NOT tgisinternal;
--
-- 幂等说明：函数用 CREATE OR REPLACE FUNCTION，触发器先 DROP TRIGGER IF EXISTS
-- 再 CREATE TRIGGER，重复执行安全。

CREATE OR REPLACE FUNCTION alphafrog_portfolio_fill_silo_id()
RETURNS trigger
LANGUAGE plpgsql
AS $fill_silo$
BEGIN
    IF TG_OP = 'INSERT' AND NEW.silo_id IS NULL THEN
        NEW.silo_id := (
            SELECT s.id
            FROM alphafrog_portfolio_silo AS s
            WHERE s.portfolio_id = NEW.portfolio_id
              AND s.silo = 'MANUAL'
        );
    END IF;
    RETURN NEW;
END;
$fill_silo$;

DROP TRIGGER IF EXISTS trg_portfolio_trade_silo_fill
    ON alphafrog_portfolio_trade;
CREATE TRIGGER trg_portfolio_trade_silo_fill
    BEFORE INSERT ON alphafrog_portfolio_trade
    FOR EACH ROW
    EXECUTE FUNCTION alphafrog_portfolio_fill_silo_id();

DROP TRIGGER IF EXISTS trg_portfolio_holding_silo_fill
    ON alphafrog_portfolio_holding;
CREATE TRIGGER trg_portfolio_holding_silo_fill
    BEFORE INSERT ON alphafrog_portfolio_holding
    FOR EACH ROW
    EXECUTE FUNCTION alphafrog_portfolio_fill_silo_id();
