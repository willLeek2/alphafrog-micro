-- 自建组合分仓 06：持仓唯一键加入分仓维度。
--
-- 目的：把旧唯一索引 uq_portfolio_holding_symbol (portfolio_id, symbol, symbol_type, currency)
-- 换成 uq_portfolio_holding_symbol_silo (portfolio_id, silo_id, symbol, symbol_type, currency)。
-- 为什么旧索引必须删掉：旧索引里没有 silo_id，同一个组合的两个分仓
-- （MANUAL 和 DISCIPLINE）永远不能持有同一只代码，纪律仓根本没有办法建仓；
-- 新索引把 silo_id 纳入唯一键之后，两个分仓可以各自持有同一只代码，互不影响。
--
-- 前置条件：必须先执行 054，并且 054 头部复查显示两张表 silo_id 为 NULL 的行数都是 0。
-- 唯一索引里如果还有 NULL 的 silo_id，PostgreSQL 会把不同的 NULL 行当成互不冲突，
-- 这个唯一约束等于没有生效。
--
-- 生产执行本脚本之前，先跑下面的只读核查。这条必须返回 0：
-- SELECT COUNT(*) FROM alphafrog_portfolio_holding WHERE silo_id IS NULL;
--
-- 幂等说明：DROP INDEX IF EXISTS 加 CREATE UNIQUE INDEX IF NOT EXISTS，
-- 重复执行安全。迁移管理器把整份文件包在一个事务里提交，
-- 删旧索引和建新索引之间不会有别的写入插进来。

DROP INDEX IF EXISTS uq_portfolio_holding_symbol;

CREATE UNIQUE INDEX IF NOT EXISTS uq_portfolio_holding_symbol_silo
    ON alphafrog_portfolio_holding (portfolio_id, silo_id, symbol, symbol_type, currency);
