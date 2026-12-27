-- 回退 073 之前跑这条只读查询。返回空才能重建「归档行也占名次」的旧唯一索引。
-- 把归档行也算进去：同一分仓、同一名次出现两行时，旧索引会创建失败。

SELECT silo_id, rank, COUNT(*) AS row_count
  FROM alphafrog_strategy_definition
 WHERE silo_id IS NOT NULL
   AND rank IS NOT NULL
 GROUP BY silo_id, rank
HAVING COUNT(*) > 1;
