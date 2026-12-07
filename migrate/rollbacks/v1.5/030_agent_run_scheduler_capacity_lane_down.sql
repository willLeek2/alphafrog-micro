-- 此前改造回退脚本。
--
-- 本脚本不在 migrate.py 的自动迁移序列里，必须由操作者显式执行。
-- 使用方式：停服务后显式执行：
--     psql -v ON_ERROR_STOP=1 -f 030_agent_run_scheduler_capacity_lane_down.sql
-- 收窄 scope_key 只有在不存在 LANE 行、且所有作用域键都不超过 32 字符时可行；
-- 否则直接报错，不静默截断（截断会让主键冲突或让旧版本读到错误的作用域）。
-- 升级脚本给 capacity_state.scope_key 加的注释也要清掉，回退后列上没有与新结构不符的说明。

BEGIN;

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM alphafrog_agent_scheduler_capacity_state
               WHERE scope_key NOT IN ('GLOBAL') OR length(scope_key) > 32)
       OR EXISTS (SELECT 1 FROM alphafrog_agent_scheduler_round
                  WHERE scope_key NOT IN ('RUN_COORDINATION', 'NODE_DISPATCH')
                     OR length(scope_key) > 32) THEN
        RAISE EXCEPTION '存在 LANE 作用域行或超过 32 字符的作用域键，不能收窄回 VARCHAR(32)';
    END IF;
END $$;

ALTER TABLE alphafrog_agent_scheduler_capacity_state
    DROP COLUMN IF EXISTS last_flip;

ALTER TABLE alphafrog_agent_scheduler_capacity_state
    ALTER COLUMN scope_key TYPE VARCHAR(32);

ALTER TABLE alphafrog_agent_scheduler_round
    ALTER COLUMN scope_key TYPE VARCHAR(32);

COMMENT ON COLUMN alphafrog_agent_scheduler_capacity_state.scope_key IS NULL;

COMMIT;
