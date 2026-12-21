package world.willfrog.agentlangchain.execution;

import com.fasterxml.jackson.databind.ObjectMapper;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlocks;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.invocation.InvocationParameters;
import dev.langchain4j.service.tool.ToolExecutor;
import dev.langchain4j.service.tool.ToolProvider;
import dev.langchain4j.service.tool.ToolProviderRequest;
import dev.langchain4j.service.tool.ToolProviderResult;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.agent.platform.dataanalysis.DataAnalysisOperationIdentity;
import world.willfrog.agent.platform.asynctask.AsyncToolTaskKind;
import world.willfrog.agent.platform.service.AgentRunTraceDetailWriter;
import world.willfrog.agent.platform.service.ToolTraceDetailIdContext;
import world.willfrog.agent.tools.registry.AgentToolRegistry;
import world.willfrog.agent.platform.wait.WaitGroupMemberExecutionContext;
import world.willfrog.agent.platform.wait.WaitGroupMemberPendingException;
import world.willfrog.agent.platform.wait.WaitMemberDispatchProof;
import world.willfrog.agent.platform.workitem.NodeWorkItemIdentity;
import world.willfrog.agentlangchain.tools.DurableToolCallIds;
import world.willfrog.agentlangchain.tools.LangchainToolInvocationKeys;
import world.willfrog.agentlangchain.tools.ToolRouterToolExecutor;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * 用生产环境的工具目录派发一次工具调用。
 *
 * <p>它拿的是和 LangChain4j 自动工具循环同一份目录：同一条 {@code ToolProvider}、同一个执行器，
 * 所以工具体验（事件、限流、重复调用拦截、数据引用登记、长工具身份）没有第二套实现。区别只在
 * 「谁决定什么时候执行」——这里由节点执行器在整组落库之后显式调用。</p>
 *
 * <p>会转后台的工具（{@code executePython}）在派发前先装上成员上下文，工具层据此把这次调用建成
 * 等待成员的一次后台作业；作业交出去之后工具层抛出挂起信号，这里把它翻成
 * {@link DispatchOutcome.Pending}，由调用方把派发证明写进成员行。</p>
 *
 * <p>子代理工具只交给持久父子 Run 桥接处理；无桥接、开关关闭或当前 Run 是子 Run 时直接拒绝，
 * 不让它落到旧进程内工具路由器上。</p>
 */
@Component
@Slf4j
public class LangchainNodeToolDispatcher implements NodeToolDispatcher {

    private static final String SPAWN_SUB_AGENT = "spawnSubAgent";
    private static final String WAIT_SUB_AGENT = "waitForSubAgent";
    /** 子代理工具名；创建走内联，等待仍写等待成员。 */
    private static final List<String> SUB_AGENT_TOOL_NAMES = List.of(SPAWN_SUB_AGENT, WAIT_SUB_AGENT);
    /** 长工具后台任务的尝试轮次：与 {@code PythonSandboxTools} 建任务时用的值保持一致。 */
    private static final int DURABLE_ATTEMPT = 1;
    /** 现有流程在模型未给编号时生成的合成调用编号：waitcall-<序号> 或 inlinecall-<序号>。 */
    private static final Pattern SYNTHETIC_INLINE_CALL_ID = Pattern.compile("(?:waitcall|inlinecall)-\\d+");

    private final ObjectProvider<ToolProvider> toolProvider;
    private final ObjectMapper objectMapper;
    private final ObjectProvider<PersistentSubAgentToolBridge> subAgentBridge;
    @Autowired
    private RootTreeCallBudget rootTreeCallBudget;

    @Autowired
    public LangchainNodeToolDispatcher(ObjectProvider<ToolProvider> toolProvider,
                                       ObjectMapper objectMapper,
                                       ObjectProvider<PersistentSubAgentToolBridge> subAgentBridge) {
        this.toolProvider = toolProvider;
        this.objectMapper = objectMapper;
        this.subAgentBridge = subAgentBridge;
    }

    LangchainNodeToolDispatcher(ObjectProvider<ToolProvider> toolProvider, ObjectMapper objectMapper) {
        this(toolProvider, objectMapper, null);
    }

    @Override
    public DispatchOutcome dispatch(DispatchRequest request) {
        if (SUB_AGENT_TOOL_NAMES.contains(request.toolName())) {
            PersistentSubAgentToolBridge bridge = subAgentBridge == null ? null : subAgentBridge.getIfAvailable();
            if (bridge == null || !bridge.availableForRun(request.runId())) {
                return failureData("sub_agent_tool_not_available:" + request.toolName());
            }
            countToolCall(request);
            return bridge.dispatch(request);
        }
        ToolExecutor executor = executorFor(request.toolName());
        if (executor == null) {
            return failureData("unknown_tool:" + request.toolName());
        }
        ToolExecutionRequest executionRequest = ToolExecutionRequest.builder()
                .id(request.toolCallId() == null || request.toolCallId().isBlank()
                        ? "waitcall-" + request.memberSeq()
                        : request.toolCallId())
                .name(request.toolName())
                .arguments(request.argumentsJson() == null || request.argumentsJson().isBlank()
                        ? "{}" : request.argumentsJson())
                .build();
        Optional<WaitGroupMemberExecutionContext.Snapshot> waitGroup = waitGroupContext(request);
        if (isAsyncTool(request.toolName()) && waitGroup.isEmpty()) {
            // 会转后台的工具必须有预先算好的外部作业身份，否则工具层建出来的作业没人认得回来。
            return failureData("wait_group_member_without_operation_id:" + request.toolName());
        }
        countToolCall(request);
        try (WaitGroupMemberExecutionContext.Scope ignored = waitGroup
                .map(WaitGroupMemberExecutionContext::install).orElse(null)) {
            if (executor instanceof ToolRouterToolExecutor routerExecutor) {
                ToolRouterToolExecutor.InvocationResult result =
                        routerExecutor.executeWithResult(executionRequest, null);
                String output = result.output() == null ? "" : result.output();
                // 业务拒绝无需创建沙箱任务；原失败正文进入成员结果，不能因同步返回而改成成功。
                return result.success() ? new DispatchOutcome.Completed(output)
                        : new DispatchOutcome.Failed(output);
            }
            var result = executor.executeWithContext(executionRequest, null);
            String output = result.resultText() == null ? "" : result.resultText();
            return new DispatchOutcome.Completed(output);
        } catch (WaitGroupMemberPendingException pending) {
            return toPending(request, pending);
        } catch (RuntimeException e) {
            // 工具读取提示词失败或输入留存未确认时要停止本次模型发送。批量工具的异常可能被
            // CompletableFuture.join() 包成 CompletionException，按原因链识别后再原样上抛。
            ModelSendBlocks.rethrowIfBlocked(e);
            if (LangchainTerminalToolErrorHandler.isTerminalSignal(e)) {
                // 取消、暂停、额度不足都是控制信号：它们要求当前 Worker 松开调用栈，
                // 不能在这里变成一次普通的工具失败文本。
                throw e;
            }
            log.warn("新版本节点执行期间工具失败：tool={} member={} segment={}",
                    request.toolName(), request.memberSeq(), request.segment().describe(), e);
            String message = e.getMessage();
            return failureData(message == null || message.isBlank()
                    ? e.getClass().getSimpleName() : message);
        }
    }

    @Override
    public DispatchOutcome dispatchInline(InlineDispatchRequest request) {
        if (SPAWN_SUB_AGENT.equals(request.toolName())) {
            PersistentSubAgentToolBridge bridge = subAgentBridge == null ? null : subAgentBridge.getIfAvailable();
            if (bridge == null || !bridge.availableForRun(request.runId())) {
                return failureData("sub_agent_tool_not_available:" + request.toolName());
            }
            // 创建子运行也要计入根树工具调用预算：它同样是一次工具调用，
            // 预算用尽时由执行器把 RunBudgetException 翻成预算拒绝信封交回模型。
            if (rootTreeCallBudget != null) {
                rootTreeCallBudget.beforeInlineToolCall(request.segment(), request.modelTurn(),
                        request.callIndex(), request.toolCallId());
            }
            return bridge.dispatchInlineSpawn(request);
        }
        if (WAIT_SUB_AGENT.equals(request.toolName())) {
            // 等待子运行要等外部结果，必须靠等待成员承载持久意图；走到内联路径说明执行方式分派有误。
            return failureData("sub_agent_wait_requires_wait_member:" + request.toolName());
        }
        ToolExecutor executor = executorFor(request.toolName());
        if (executor == null) {
            return failureData("unknown_tool:" + request.toolName());
        }
        ToolExecutionRequest executionRequest = ToolExecutionRequest.builder()
                .id(request.toolCallId() == null || request.toolCallId().isBlank()
                        ? "inlinecall-" + request.callIndex()
                        : request.toolCallId())
                .name(request.toolName())
                .arguments(request.argumentsJson() == null || request.argumentsJson().isBlank()
                        ? "{}" : request.argumentsJson())
                .build();
        if (rootTreeCallBudget != null) {
            rootTreeCallBudget.beforeInlineToolCall(request.segment(), request.modelTurn(),
                    request.callIndex(), request.toolCallId());
        }
        // 只有模型未给编号或拿到的是可能跨回合重号的合成编号时，才为长期明细计算稳定编号；
        // 该编号只经由线程上下文交给 ToolRouter 写长期明细，现有执行请求编号与其他写入系统保持原样。
        boolean syntheticCallId = needsStableInlineTraceDetailId(request.toolCallId());
        String stableTraceDetailId = syntheticCallId ? stableInlineTraceDetailId(request) : null;
        try (ToolTraceDetailIdContext.Scope ignored = syntheticCallId
                ? ToolTraceDetailIdContext.install(stableTraceDetailId) : null) {
            if (executor instanceof ToolRouterToolExecutor routerExecutor) {
                ToolRouterToolExecutor.InvocationResult result =
                        routerExecutor.executeWithResult(executionRequest, null);
                String output = result.output() == null ? "" : result.output();
                return result.success() ? new DispatchOutcome.Completed(output)
                        : new DispatchOutcome.Failed(output);
            }
            var result = executor.executeWithContext(executionRequest, null);
            String output = result.resultText() == null ? "" : result.resultText();
            return new DispatchOutcome.Completed(output);
        } catch (WaitGroupMemberPendingException pending) {
            // 声明为当场返回的工具却想转后台，说明工具分类与实现不一致；不能静默改成背景作业。
            throw new IllegalStateException("内联工具不能转后台作业：" + request.toolName(), pending);
        } catch (RuntimeException e) {
            // 批量工具的阻止发送异常可能被 CompletableFuture.join() 包成 CompletionException：
            // 先按原因链识别并原样上抛，不能退化成普通工具失败。
            ModelSendBlocks.rethrowIfBlocked(e);
            if (LangchainTerminalToolErrorHandler.isTerminalSignal(e)) {
                // 取消、暂停、额度不足都是控制信号：它们要求当前 Worker 松开调用栈，
                // 不能在这里变成一次普通的工具失败文本。
                throw e;
            }
            log.warn("内联工具执行失败：tool={} call={} segment={}",
                    request.toolName(), request.callIndex(),
                    request.segment() == null ? "-" : request.segment().describe(), e);
            String message = e.getMessage();
            return failureData(message == null || message.isBlank()
                    ? e.getClass().getSimpleName() : message);
        }
    }

    /**
     * 这次内联调用的编号是否不是真实模型编号：为空、空白，或是现有流程生成的
     * {@code waitcall-<序号>}/{@code inlinecall-<序号>} 合成格式。
     */
    private static boolean needsStableInlineTraceDetailId(String toolCallId) {
        return toolCallId == null || toolCallId.isBlank()
                || SYNTHETIC_INLINE_CALL_ID.matcher(toolCallId).matches();
    }

    /**
     * 计算本次内联调用在运行轨迹长期明细里使用的稳定编号。
     *
     * <p>分段身份缺失或工具名为空时无法计算，这里不让异常打断工具执行，而是打一条 warn
     * 并返回空，让长期明细沿用 recordObservability 得到的原 traceId。</p>
     */
    private static String stableInlineTraceDetailId(InlineDispatchRequest request) {
        if (request.segment() == null || request.toolName() == null || request.toolName().isBlank()) {
            log.warn("内联工具缺少分段身份或工具名，长期明细沿用原调用编号: tool={} callIndex={} toolCallId={}",
                    request.toolName(), request.callIndex(), request.toolCallId());
            return null;
        }
        try {
            return AgentRunTraceDetailWriter.stableInlineTraceId(
                    request.segment(), request.modelTurn(), request.callIndex(), request.toolName());
        } catch (IllegalArgumentException invalid) {
            log.warn("内联工具无法计算稳定长期明细编号，沿用原调用编号: tool={} callIndex={} reason={}",
                    request.toolName(), request.callIndex(), invalid.getMessage());
            return null;
        }
    }

    /** 记录本次拒绝或异常的状态事实。 */
    private static DispatchOutcome.Failed failureData(String reason) {
        return new DispatchOutcome.Failed(reason);
    }

    private void countToolCall(DispatchRequest request) {
        if (rootTreeCallBudget != null) {
            rootTreeCallBudget.beforeToolCall(request.runId(), request.groupId(), request.memberIdentity());
        }
    }

    /**
     * 工具层把后台作业交出去之后，把它的派发证明翻成派发结果。
     *
     * <p>证明里的外部作业身份必须与成员行上的值一致：结果接收方按这个身份找回成员，
     * 身份对不上就不写进成员行，让这个成员按失败处理。</p>
     */
    private DispatchOutcome toPending(DispatchRequest request, WaitGroupMemberPendingException pending) {
        WaitMemberDispatchProof proof = pending.getProof();
        Optional<String> expected = stableOperationId(request.toolName(), request.toolCallId(), request.segment());
        if (expected.isEmpty() || !expected.get().equals(proof.operationId())) {
            log.error("等待成员的外部作业身份与成员行上的值不一致，这条后台作业按失败处理："
                            + "member={} 期望={} 实际={}",
                    request.memberIdentity(), expected.orElse("<没有>"), proof.operationId());
            return failureData("wait_group_member_operation_identity_mismatch");
        }
        return new DispatchOutcome.Pending(proof.operationId(), proof.taskId(), proof.toJson(objectMapper));
    }

    /**
     * 会转后台、需要在派发前装上成员上下文的工具。
     *
     * <p>以既有沙箱长工具描述符为准（executePython）。成员一律走
     * {@code dispatchWaitGroupMember}，不在这里再按工具名单分叉。</p>
     */
    private boolean isAsyncTool(String toolName) {
        return AgentToolRegistry.jobKind(toolName) == AsyncToolTaskKind.SANDBOX_TOOL;
    }

    /** 这次派发对应的成员上下文；不是转后台的工具或算不出身份时返回空。 */
    private Optional<WaitGroupMemberExecutionContext.Snapshot> waitGroupContext(DispatchRequest request) {
        if (!isAsyncTool(request.toolName())) {
            return Optional.empty();
        }
        return stableOperationId(request.toolName(), request.toolCallId(), request.segment())
                .map(operationId -> new WaitGroupMemberExecutionContext.Snapshot(
                        request.runId(), request.groupId(), request.memberIdentity(),
                        request.memberSeq(),
                        DurableToolCallIds.forTool(request.toolName(), request.toolCallId(), request.segment()),
                        operationId, request.segment().describe()));
    }

    @Override
    public Optional<String> stableOperationId(String toolName, String rawToolCallId, NodeWorkItemIdentity segment) {
        if (SUB_AGENT_TOOL_NAMES.contains(toolName)) {
            if (rawToolCallId == null || rawToolCallId.isBlank() || segment == null) {
                return Optional.empty();
            }
            String scope = segment.describe() + "|" + toolName + "|" + rawToolCallId;
            return Optional.of("sub-agent-tool:" + UUID.nameUUIDFromBytes(scope.getBytes(StandardCharsets.UTF_8)));
        }
        if (AgentToolRegistry.jobKind(toolName) != AsyncToolTaskKind.SANDBOX_TOOL
                || rawToolCallId == null || rawToolCallId.isBlank()) {
            return Optional.empty();
        }
        String durableCallId = DurableToolCallIds.forTool(toolName, rawToolCallId, segment);
        return Optional.of(new DataAnalysisOperationIdentity(segment.runId(), durableCallId, DURABLE_ATTEMPT)
                .operationId());
    }

    @Override
    public boolean requiresStableOperationId(String toolName) {
        // 创建子运行改走内联后不再要求稳定外部作业身份；等待工具仍要，
        // 否则没有调用编号时会被执行器提前拦成失败文本。
        return AgentToolRegistry.jobKind(toolName) == AsyncToolTaskKind.SANDBOX_TOOL
                || WAIT_SUB_AGENT.equals(toolName);
    }

    private ToolExecutor executorFor(String toolName) {
        ToolProvider provider = toolProvider.getIfAvailable();
        if (provider == null) {
            return null;
        }
        // 工具目录是动态的：每次派发前重新取一遍，run 级开关与当前上下文才会实时生效。
        ToolProviderResult result = provider.provideTools(toolProviderRequest());
        return result == null ? null : result.toolExecutorByName(toolName);
    }

    /**
     * 取工具目录时交给目录提供者的请求。
     *
     * <p>LangChain4j 要求请求里必须带调用上下文和一条用户消息，缺一个就直接报错。这里把当前 Run 与
     * 用户放进调用参数，目录提供者据此把上下文同步回 {@code AgentContext}（与规划阶段构建目录时
     * 用的是同一套参数名）；其余开关按目录提供者的回落规则从 {@code AgentContext} 取。</p>
     */
    private ToolProviderRequest toolProviderRequest() {
        Map<String, Object> params = new LinkedHashMap<>();
        String runId = AgentContext.getRunId();
        String userId = AgentContext.getUserId();
        if (runId != null && !runId.isBlank()) {
            params.put(LangchainToolInvocationKeys.RUN_ID, runId);
        }
        if (userId != null && !userId.isBlank()) {
            params.put(LangchainToolInvocationKeys.USER_ID, userId);
        }
        // 把当前线程上下文里的能力开关与来源限制显式带进目录请求，避免后台线程上下文不全时丢掉限制。
        // 代码解释器开关在线程上下文里没有独立字段，沿用目录提供者的默认开启值；关闭时规划目录不会给出该工具。
        params.put(LangchainToolInvocationKeys.WEB_SEARCH_ENABLED, AgentContext.isWebSearchEnabled());
        params.put(LangchainToolInvocationKeys.CODE_INTERPRETER_ENABLED, true);
        params.put(LangchainToolInvocationKeys.SMART_RETRIEVAL_ENABLED, AgentContext.isSmartRetrievalEnabled());
        params.put(LangchainToolInvocationKeys.WEB_SEARCH_SOURCES, List.copyOf(AgentContext.getWebSearchSources()));
        params.put(LangchainToolInvocationKeys.RETRIEVAL_SOURCES, List.copyOf(AgentContext.getRetrievalSources()));
        // 这条用户消息只用于满足目录请求的形式要求，不参与任何提示词；目录本身与它无关。
        UserMessage userMessage = UserMessage.from("dual_pool_node_tool_lookup");
        return ToolProviderRequest.builder()
                .userMessage(userMessage)
                .invocationContext(InvocationContext.builder()
                        .userMessage(userMessage)
                        .invocationParameters(InvocationParameters.from(params))
                        .timestampNow()
                        .build())
                .build();
    }
}
