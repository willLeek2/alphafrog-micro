-- 子运行内联改造：子运行改为在创建调用当场开一个短事务直接创建。
--
-- 这张意图表不再承担「待投递队列」职责：新路径只在同一个短事务里写一行已受理的账本记录，
-- 用来保持根树身份、子运行容量与取消收尾的既有读法；不再写 child_outbox，也不再要求
-- 父等待组成员。旧路径产生的行保持不变，等待成员两列仍可用于历史行核对。
--
-- 新行的父等待组、父成员身份为空；历史行两列仍有值。约束改为「两列同时为空或同时非空」，
-- 删除指向等待组的外键与按等待成员唯一的旧约束。指向等待成员表的外键已由 026 删除，
-- 本脚本不再重复处理；这两条约束由 018 必然建立，缺失说明目标库不对，不加 IF EXISTS。
ALTER TABLE alphafrog_agent_run_child_intent
    ADD COLUMN segment_sequence INT,
    ADD COLUMN model_turn INT,
    ADD COLUMN member_seq INT;

ALTER TABLE alphafrog_agent_run_child_intent
    DROP CONSTRAINT agent_run_child_intent_group_fk,
    DROP CONSTRAINT agent_run_child_intent_call_key;

ALTER TABLE alphafrog_agent_run_child_intent
    ALTER COLUMN parent_wait_group_id DROP NOT NULL,
    ALTER COLUMN parent_member_identity DROP NOT NULL;

ALTER TABLE alphafrog_agent_run_child_intent
    ADD CONSTRAINT agent_run_child_intent_wait_binding_check
    CHECK ((parent_wait_group_id IS NULL) = (parent_member_identity IS NULL));

-- 新路径的幂等键：同一个父运行、计划代际、节点、节点尝试、分段、模型回合与工具调用编号
-- 只对应一个子运行。分段与模型回合必须一起进索引：子运行编号的计算也用了它们，两者不一致时，
-- 同一节点尝试的不同分段会被并成一次创建，同一分段的下一个模型回合会被误判成重放。
-- 历史行（父等待组非空）不参与这条索引，仍由 operation_id 与 child_run_id 的唯一约束去重；
-- 原先按父等待成员唯一的约束已删除，新路径不再按等待成员去重。
CREATE UNIQUE INDEX idx_agent_run_child_intent_inline_call
    ON alphafrog_agent_run_child_intent
       (parent_run_id, plan_generation, parent_node_id, node_attempt,
        segment_sequence, model_turn, tool_call_id)
    WHERE parent_wait_group_id IS NULL;

COMMENT ON COLUMN alphafrog_agent_run_child_intent.segment_sequence IS
    '子运行内联改造子运行创建时的父分段序号；历史行为空。';
COMMENT ON COLUMN alphafrog_agent_run_child_intent.model_turn IS
    '子运行内联改造子运行创建时的父模型回合；历史行为空。';
COMMENT ON COLUMN alphafrog_agent_run_child_intent.member_seq IS
    '子运行内联改造子运行创建时在模型回复里的工具调用序号；历史行为空。';
