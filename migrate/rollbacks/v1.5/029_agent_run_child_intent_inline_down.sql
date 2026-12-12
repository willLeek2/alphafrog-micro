-- 子运行内联改造回退：删除未绑定等待成员的账本行，恢复意图表的旧约束。
-- 回退是破坏性的：这些行对应的子运行主记录不会被删除。回退后有三点后果，需要运维按记录处理：
--   1. 这些子运行占用的根树名额计数仍留在容量表里，不会随账本行删除而归还；
--   2. 它们的根调用树身份解析为空（根身份按账本行查父运行）；
--   3. 整树删除与取消链路按账本行找子运行，找不到它们。
-- 因此只在确认没有在途子运行时执行。
--
-- 本脚本不补回指向旧等待成员表的外键：那条外键已由 026 删除，029 之前的库里本来就没有它，
-- 补回来会让回退后的旧代码在提交新建子运行意图时被拒绝（新成员只写异步任务表）。
BEGIN;

DELETE FROM alphafrog_agent_run_child_intent
 WHERE parent_wait_group_id IS NULL;

ALTER TABLE alphafrog_agent_run_child_intent
    DROP CONSTRAINT IF EXISTS agent_run_child_intent_wait_binding_check;

DROP INDEX IF EXISTS idx_agent_run_child_intent_inline_call;

ALTER TABLE alphafrog_agent_run_child_intent
    ALTER COLUMN parent_wait_group_id SET NOT NULL,
    ALTER COLUMN parent_member_identity SET NOT NULL;

ALTER TABLE alphafrog_agent_run_child_intent
    ADD CONSTRAINT agent_run_child_intent_call_key
        UNIQUE (parent_wait_group_id, parent_member_identity),
    ADD CONSTRAINT agent_run_child_intent_group_fk
        FOREIGN KEY (parent_wait_group_id, parent_run_id)
        REFERENCES alphafrog_agent_run_wait_group(id, run_id)
        DEFERRABLE INITIALLY DEFERRED;

ALTER TABLE alphafrog_agent_run_child_intent
    DROP COLUMN IF EXISTS segment_sequence,
    DROP COLUMN IF EXISTS model_turn,
    DROP COLUMN IF EXISTS member_seq;

COMMIT;
