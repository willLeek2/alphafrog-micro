-- 在尚未执行 062 的库上，先跑这条只读查询。返回空才执行 062。
-- 共享测试库已经执行过 062（schema_migrations 记录了脚本校验和），不能再改 062 文件本身。
-- 旧表没有组内唯一约束，同一策略同一标的多行会让 062 末尾的唯一索引创建失败。

SELECT strategy_id, COALESCE(target_group, 'DEFAULT') AS target_group, symbol, COUNT(*) AS row_count
  FROM alphafrog_strategy_target
 GROUP BY strategy_id, COALESCE(target_group, 'DEFAULT'), symbol
HAVING COUNT(*) > 1;
