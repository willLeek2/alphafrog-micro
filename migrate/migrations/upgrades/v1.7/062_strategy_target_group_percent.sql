-- 组合 02：目标表增加目标组，并把 0–1 小数按策略整体改成百分比。
--
-- 判定规则：同一策略任一行 target_weight 大于 1，则整条策略不再乘 100；
-- 全部行都不大于 1，则整条策略乘 100。禁止逐行判定。
-- 同一策略内既有大于 1 又有不大于 1 的歧义策略跳过，并写入 NOTICE，不部分转换。
--
-- 生产执行本脚本之前，先跑下面的只读核查，列出歧义策略供人工核对：
-- SELECT strategy_id
--   FROM alphafrog_strategy_target
--  GROUP BY strategy_id
-- HAVING BOOL_OR(target_weight > 1) AND BOOL_OR(target_weight <= 1);
--
-- 确认目标表存在：
-- SELECT to_regclass('public.alphafrog_strategy_target');
--
-- 幂等说明：加列 IF NOT EXISTS；转换按「全部不大于 1」才乘 100，
-- 已转成百分比的策略再次执行时因存在大于 1 的行而跳过，不会连乘。

ALTER TABLE alphafrog_strategy_target
    ADD COLUMN IF NOT EXISTS target_group VARCHAR(16) NOT NULL DEFAULT 'DEFAULT';

ALTER TABLE alphafrog_strategy_target
    DROP CONSTRAINT IF EXISTS chk_strategy_target_group;

ALTER TABLE alphafrog_strategy_target
    ADD CONSTRAINT chk_strategy_target_group
        CHECK (target_group IN ('DEFAULT', 'ON_TRUE', 'ON_FALSE'));

DO $$
DECLARE
    rec RECORD;
    has_gt_one BOOLEAN;
    has_le_one BOOLEAN;
BEGIN
    FOR rec IN
        SELECT strategy_id
        FROM alphafrog_strategy_target
        GROUP BY strategy_id
    LOOP
        SELECT EXISTS (
                   SELECT 1
                   FROM alphafrog_strategy_target
                   WHERE strategy_id = rec.strategy_id
                     AND target_weight > 1
               ),
               EXISTS (
                   SELECT 1
                   FROM alphafrog_strategy_target
                   WHERE strategy_id = rec.strategy_id
                     AND target_weight <= 1
               )
        INTO has_gt_one, has_le_one;

        IF has_gt_one AND has_le_one THEN
            RAISE NOTICE 'skip mixed-weight strategy_id=%', rec.strategy_id;
            CONTINUE;
        END IF;

        IF NOT has_gt_one THEN
            UPDATE alphafrog_strategy_target
            SET target_weight = target_weight * 100
            WHERE strategy_id = rec.strategy_id;
        END IF;
    END LOOP;
END $$;

CREATE UNIQUE INDEX IF NOT EXISTS uq_strategy_target_group_symbol
    ON alphafrog_strategy_target (strategy_id, target_group, symbol);
