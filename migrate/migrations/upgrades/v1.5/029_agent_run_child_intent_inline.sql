-- 第五步：子运行改为在父分段事务内直接创建。
--
-- 这张意图表不再承担「待投递队列」职责：新路径只在同一事务里写一行已受理的账本记录，
-- 用来保持根树身份、子运行容量与取消收尾的既有读法；不再写 child_outbox，也不再要求
-- 父等待组成员。旧路径产生的行保持不变，等待成员两列仍可用于历史行核对。
--
-- 新行的父等待组、父成员身份为空；历史行两列仍有值。约束改为「两列同时为空或同时非空」，
-- 并删掉指向等待组/等待成员的两条外键与按等待成员唯一的旧约束，避免新行被旧结构挡住。
ALTER TABLE alphafrog_agent_run_child_intent
    ADD COLUMN IF NOT EXISTS work_item_id BIGINT,
    ADD COLUMN IF NOT EXISTS segment_sequence INT,
    ADD COLUMN IF NOT EXISTS model_turn INT,
    ADD COLUMN IF NOT EXISTS member_seq INT;

ALTER TABLE alphafrog_agent_run_child_intent
    DROP CONSTRAINT IF EXISTS agent_run_child_intent_group_fk,
    DROP CONSTRAINT IF EXISTS agent_run_child_intent_member_fk,
    DROP CONSTRAINT IF EXISTS agent_run_child_intent_call_key;

ALTER TABLE alphafrog_agent_run_child_intent
    ALTER COLUMN parent_wait_group_id DROP NOT NULL,
    ALTER COLUMN parent_member_identity DROP NOT NULL;

ALTER TABLE alphafrog_agent_run_child_intent
    ADD CONSTRAINT agent_run_child_intent_wait_binding_check
    CHECK ((parent_wait_group_id IS NULL) = (parent_member_identity IS NULL));

-- 新路径的幂等键：同一个父运行、计划代际、节点、节点尝试与工具调用编号只对应一个子运行。
-- 历史行（父等待组非空）不参与这条索引，仍由 operation_id 与 child_run_id 的唯一约束去重；
-- 原先按父等待成员唯一的约束已删除，避免内联行的两个空列被当成同一次创建。
CREATE UNIQUE INDEX IF NOT EXISTS idx_agent_run_child_intent_inline_call
    ON alphafrog_agent_run_child_intent
       (parent_run_id, plan_generation, parent_node_id, node_attempt, tool_call_id)
    WHERE parent_wait_group_id IS NULL;

COMMENT ON COLUMN alphafrog_agent_run_child_intent.work_item_id IS
    '第五步子运行创建时的工作项编号；历史行为空。';
COMMENT ON COLUMN alphafrog_agent_run_child_intent.segment_sequence IS
    '第五步子运行创建时的父分段序号；历史行为空。';
COMMENT ON COLUMN alphafrog_agent_run_child_intent.model_turn IS
    '第五步子运行创建时的父模型回合；历史行为空。';
COMMENT ON COLUMN alphafrog_agent_run_child_intent.member_seq IS
    '第五步子运行创建时在模型回复里的工具调用序号；历史行为空。';
