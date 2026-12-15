package world.willfrog.agentlangchain.tooljob;

import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlocked;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlockedException;

/** 后台读取正文时仅恢复持久调用身份；正文读取器继续按该运行的原根选择读取。 */
final class BackgroundPromptContext implements AutoCloseable {
    private final AgentContext.ContextSnapshot previous;
    private final String todoId;
    private final Integer sequence;
    private final String toolCallId;

    static BackgroundPromptContext open(AgentRun run, String todo, Integer sequence, String call) {
        if (run == null || run.getId() == null || run.getId().isBlank()
                || run.getUserId() == null || run.getUserId().isBlank()) {
            throw new ModelSendBlockedException(ModelSendBlocked.PROMPT_SOURCE_MISSING, "background-run-context");
        }
        return new BackgroundPromptContext(run, todo, sequence, call);
    }
    private BackgroundPromptContext(AgentRun run, String todo, Integer seq, String call) {
        // 完整快照包含网页搜索与智能检索的来源限制，关闭时原样恢复，避免后台线程丢失本轮限制。
        previous = AgentContext.captureRunContext();
        todoId = AgentContext.getTodoId(); sequence = AgentContext.getTodoSequence();
        toolCallId = AgentContext.getToolCallId();
        AgentContext.setRunId(run.getId()); AgentContext.setUserId(run.getUserId());
        AgentContext.setTodoContext(todo, seq); AgentContext.setToolCallId(call);
        AgentContext.clearPromptRunSelection(); AgentContext.clearDataFreshness();
    }
    @Override public void close() {
        // 快照不含 todo/toolCallId，恢复完整快照后单独补回调用身份；runId/userId 随快照恢复。
        AgentContext.restoreRunContext(previous);
        AgentContext.setTodoContext(todoId, sequence); AgentContext.setToolCallId(toolCallId);
    }
}
