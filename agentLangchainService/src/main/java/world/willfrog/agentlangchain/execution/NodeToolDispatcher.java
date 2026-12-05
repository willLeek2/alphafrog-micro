package world.willfrog.agentlangchain.execution;

import world.willfrog.agent.platform.workitem.NodeWorkItemIdentity;
import world.willfrog.alphafrogmicro.common.racing.prompt.PromptText;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlocked;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlockedException;

import java.util.Optional;

/**
 * 派发一次工具调用：新调度器版本的节点执行器在整组落库之后、交还节点执行名额之前，通过它执行这一次工具。
 *
 * <p>它与 LangChain4j 自动工具循环（框架拿到模型回复就直接执行工具）的区别，在于「谁决定什么时候执行」。
 * 这里必须先由调用方把整组请求、检查点与下一条等待分段写进数据库，再逐个派发；否则进程在外部副作用
 * 发生之后退出时，没人知道那一次调用本该属于哪个节点、哪一段、第几个成员。</p>
 *
 * <p>这一层只回答一个问题：这一次工具调用是当场有了结果，还是交给了后台作业。至于结果怎么写进数据库，
 * 由调用方按自己的存储接口处理，派发层不碰等待组与成员行。</p>
 */
public interface NodeToolDispatcher {

    /** 执行一次工具调用。控制信号（额度、取消、挂起）必须原样抛出，不能转成普通失败文本。 */
    DispatchOutcome dispatch(DispatchRequest request);

    /**
     * 当场执行一次普通工具调用。
     *
     * <p>内联调用不写等待成员、不切换分段，所以没有组与成员行。按工具名拒绝的只有两个子智能体
     * 工具；声明为会转后台却进入这条路径的沙箱工具不会被运行期守卫拦下，而是走无成员上下文分支，
     * 所以「沙箱工具不进内联」靠的是注册表合同测试钉住的执行方式集合，不是运行期检查。调用身份由
     * 分段身份、模型回合与调用序号（或模型给出的调用编号）共同确定，用于预算去重。</p>
     */
    DispatchOutcome dispatchInline(InlineDispatchRequest request);

    /**
     * 一次内联工具调用的输入。
     *
     * @param runId         这条 Run
     * @param segment       当前执行分段的五字段身份
     * @param modelTurn     当前模型回合
     * @param callIndex     它在这次模型回复里的原始序号
     * @param toolCallId    模型给出的工具调用身份，可能为空
     * @param toolName      工具名
     * @param argumentsJson 模型给出的参数 JSON
     */
    record InlineDispatchRequest(String runId,
                                 NodeWorkItemIdentity segment,
                                 int modelTurn,
                                 int callIndex,
                                 String toolCallId,
                                 String toolName,
                                 String argumentsJson) {
    }

    /**
     * 会转后台的工具在派发之前的稳定外部作业身份；其他工具返回空。
     *
     * <p>整组落库时就把这个身份写进成员行，进程在任何时刻退出都能凭它找回同一个外部作业，不用等派发完成
     * 再补写。它由工具名、模型给出的工具调用身份与节点分段身份共同决定，同一段重复计算永远得到同一个值。</p>
     */
    Optional<String> stableOperationId(String toolName, String rawToolCallId, NodeWorkItemIdentity segment);

    /**
     * 这次工具调用是不是必须先有稳定外部作业身份。
     *
     * <p>转后台的工具如果没有模型给出的工具调用身份，就算不出稳定身份，也就没法在进程退出后找回
     * 同一个外部作业。这种情况整组落库之前就要停下，不能先存一组没有身份的成员。</p>
     */
    default boolean requiresStableOperationId(String toolName) {
        return false;
    }

    /**
     * 一次工具调用的输入。
     *
     * @param runId          这条 Run
     * @param segment        当前执行分段的五字段身份
     * @param groupId        这次调用所属的等待组
     * @param memberSeq      它在整组请求里的原始序号
     * @param memberIdentity 成员稳定身份，供工具层写日志与排查时使用
     * @param toolCallId     模型给出的工具调用身份，可能为空
     * @param toolName       工具名
     * @param argumentsJson  模型给出的参数 JSON
     */
    record DispatchRequest(String runId,
                           NodeWorkItemIdentity segment,
                           long groupId,
                           int memberSeq,
                           String memberIdentity,
                           String toolCallId,
                           String toolName,
                           String argumentsJson) {
    }

    /** 一次工具调用的结果。 */
    sealed interface DispatchOutcome {

        /** 当场拿到结果：结果正文原样交给调用方写进成员行。 */
        record Completed(String output, PromptText outputPrompt) implements DispatchOutcome {
            public Completed(String output) { this(output, null); }
            public Completed {
                if (outputPrompt != null && !outputPrompt.text().equals(output)) {
                    throw new ModelSendBlockedException(ModelSendBlocked.PROMPT_SOURCE_MISSING,
                            "工具结果正文与来源载体不一致");
                }
            }
        }

        /**
         * 已经交给后台作业：外部作业身份、后台任务编号与派发证明一并返回。
         *
         * @param operationId      外部作业身份；必须与整组落库时写进成员行的值一致
         * @param taskId           后台任务编号；为空表示建任务的结果还没被证实，接收侧按外部作业身份回查
         * @param dispatchProofJson 派发证明正文，写进成员行
         */
        record Pending(String operationId, String taskId, String dispatchProofJson) implements DispatchOutcome {

            public Pending {
                if (operationId == null || operationId.isBlank()) {
                    throw new IllegalArgumentException("转后台的结果必须带外部作业身份");
                }
                if (dispatchProofJson == null || dispatchProofJson.isBlank()) {
                    throw new IllegalArgumentException("转后台的结果必须带派发证明");
                }
                taskId = taskId == null || taskId.isBlank() ? null : taskId.trim();
            }
        }

        /** 工具自己报了失败：失败文本交给调用方写进成员行，恢复后由模型决定下一步。 */
        record Failed(String reason, PromptText reasonPrompt) implements DispatchOutcome {
            public Failed(String reason) { this(reason, null); }
            public Failed {
                if (reasonPrompt != null && !reasonPrompt.text().equals(reason)) {
                    throw new ModelSendBlockedException(ModelSendBlocked.PROMPT_SOURCE_MISSING,
                            "工具失败正文与来源载体不一致");
                }
            }
        }
    }
}
