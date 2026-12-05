-- 第五步回退：删除未绑定等待成员的账本行，恢复意图表的旧约束。
-- 回退是破坏性的：这些行对应的子运行主记录不会被删除，回退后旧代码看不到它们的父子关系，
-- 只能按运维记录人工处理。只在确认没有在途子运行时执行。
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
        DEFERRABLE INITIALLY DEFERRED,
    ADD CONSTRAINT agent_run_child_intent_member_fk
        FOREIGN KEY (parent_wait_group_id, parent_member_identity)
        REFERENCES alphafrog_agent_run_wait_member(group_id, member_identity)
        DEFERRABLE INITIALLY DEFERRED;

ALTER TABLE alphafrog_agent_run_child_intent
    DROP COLUMN IF EXISTS work_item_id,
    DROP COLUMN IF EXISTS segment_sequence,
    DROP COLUMN IF EXISTS model_turn,
    DROP COLUMN IF EXISTS member_seq;

COMMIT;
