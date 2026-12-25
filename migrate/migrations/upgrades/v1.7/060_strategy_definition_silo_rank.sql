-- 组合 02：策略定义表增加纪律分仓主键、名次、启用开关和当前版本指针。
--
-- silo_id、current_version_id 本步可空：旧策略还没有结构化版本，也不先加外键。
-- 外键在 067；按纪律分仓回填 silo_id 在 065。
--
-- 生产执行本脚本之前，先跑下面的只读核查。这些语句只查询，不写数据。
--
-- 确认策略定义表存在：
-- SELECT to_regclass('public.alphafrog_strategy_definition');
--
-- 确认这四列还不存在（返回空才执行）：
-- SELECT column_name FROM information_schema.columns
--  WHERE table_name = 'alphafrog_strategy_definition'
--    AND column_name IN ('silo_id', 'rank', 'enabled', 'current_version_id');
--
-- 幂等说明：ADD COLUMN IF NOT EXISTS，重复执行不会报错。

ALTER TABLE alphafrog_strategy_definition
    ADD COLUMN IF NOT EXISTS silo_id BIGINT,
    ADD COLUMN IF NOT EXISTS rank INT,
    ADD COLUMN IF NOT EXISTS enabled BOOLEAN NOT NULL DEFAULT TRUE,
    ADD COLUMN IF NOT EXISTS current_version_id BIGINT;
