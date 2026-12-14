package world.willfrog.agentlangchain.tools;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.service.tool.ToolExecutionResult;
import dev.langchain4j.service.tool.ToolExecutor;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.agent.platform.display.RuleBasedToolDisplaySummaryGenerator;
import world.willfrog.agent.platform.display.ToolDisplaySummaryContext;
import world.willfrog.agent.platform.display.ToolDisplaySummaryGenerator;
import world.willfrog.agent.platform.display.ToolDisplaySummaryResult;
import world.willfrog.agent.platform.asynctask.AsyncToolTaskKind;
import world.willfrog.agent.tools.registry.AgentToolRegistry;
import world.willfrog.agent.platform.tooljob.ToolJobDispatchStore;
import world.willfrog.agent.platform.dataanalysis.ExternalToolJobPendingException;
import world.willfrog.agent.platform.dataanalysis.ToolJobInjectedInterruption;
import world.willfrog.agent.platform.exception.RunBudgetException;
import world.willfrog.agent.platform.failure.ToolFailureCategory;
import world.willfrog.agent.platform.service.AgentRunEventService;
import world.willfrog.agent.platform.service.AgentSsePayloadSupport;
import world.willfrog.agent.platform.wait.WaitGroupMemberPendingException;
import world.willfrog.agent.workflow.DatasetRefRegistry;
import world.willfrog.agent.tools.router.ToolRouter;
import world.willfrog.agent.tools.sandboxjob.SandboxJobResponses;
import world.willfrog.agentlangchain.config.LangchainToolConcurrencyThrottle;
import world.willfrog.agentlangchain.control.dualpool.DualPoolToolJobExecutionContext;
import world.willfrog.agent.platform.capability.UserCapabilities;
import world.willfrog.agent.platform.treebudget.PerToolCallBudgetStore;
import world.willfrog.agentlangchain.execution.RootTreeCallBudget;
import world.willfrog.agentlangchain.execution.ToolThrottleResult;
import world.willfrog.agentlangchain.execution.WaitMemberResultPayload;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlocks;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * 将LangChain4j工具调用转给 {@link ToolRouter}。
 * <p>工具目录由 {@link ToolRouterToolProvider} 提供，执行时补齐调用编号、解析参数并检查重复调用。
 * 路由器统一处理预算、缓存和结果格式；本类发送开始与结束事件，并登记返回的数据集引用。</p>
 * <p>工具结果只保存正文；纠正建议与预算拒绝的措辞仍从所选指令版本读取，但只取正文。</p>
 */
@RequiredArgsConstructor
@Slf4j
public final class ToolRouterToolExecutor implements ToolExecutor {

    /** 事件 payload 中 output 预览的最大字符数，避免超大结果超出事件体大小限制。 */
    private static final int OUTPUT_PREVIEW_MAX_CHARS = 500;

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };

    private static final RuleBasedToolDisplaySummaryGenerator DISPLAY_SUMMARY_GENERATOR =
            new RuleBasedToolDisplaySummaryGenerator();

    private final ToolRouter toolRouter;
    private final ObjectMapper objectMapper;
    private final AgentRunEventService agentEventService;
    private final LangchainToolConcurrencyThrottle toolThrottle;
    private final ToolJobDispatchStore pythonSandboxDispatchStore;
    private final ToolExecutorPromptPreparation promptPreparation;
    private final RootTreeCallBudget rootTreeCallBudget;

    /** 可替换的工具展示摘要生成器；未注入时退回纯规则实现。 */
    @Autowired(required = false)
    private ToolDisplaySummaryGenerator toolDisplaySummaryGenerator;

    /** 兼容构造不带提示词正文准备组件：重复调用、数据集与预算建议退化为工具自身文本。 */
    public ToolRouterToolExecutor(ToolRouter toolRouter, ObjectMapper objectMapper,
                                  AgentRunEventService agentEventService,
                                  LangchainToolConcurrencyThrottle toolThrottle,
                                  ToolJobDispatchStore pythonSandboxDispatchStore) {
        this(toolRouter, objectMapper, agentEventService, toolThrottle, pythonSandboxDispatchStore, null, null);
    }

    public ToolRouterToolExecutor(ToolRouter toolRouter, ObjectMapper objectMapper,
                                  AgentRunEventService agentEventService,
                                  LangchainToolConcurrencyThrottle toolThrottle,
                                  ToolJobDispatchStore pythonSandboxDispatchStore,
                                  ToolExecutorPromptPreparation promptPreparation) {
        this(toolRouter, objectMapper, agentEventService, toolThrottle, pythonSandboxDispatchStore,
                promptPreparation, null);
    }

    /**
     * 执行一次 LC4j tool call 并把结果返回给模型。
     *
     * <p>处理顺序：</p>
     * <ol>
     *   <li>解析/生成 tool_call_id 并写入 {@link AgentContext}；</li>
     *   <li>解析 arguments JSON；</li>
     *   <li>{@link LangchainRepeatedToolCallGuard} 拦截重复调用；</li>
     *   <li>发射 <b>TOOL_CALL_STARTED</b> SSE 事件；</li>
     *   <li>经 {@link LangchainToolConcurrencyThrottle} 获取 permit 后调用 {@link ToolRouter}；</li>
     *   <li>发射 <b>TOOL_CALL_FINISHED</b> SSE 事件；</li>
     *   <li>注册 dataset ref 并追加 retry hint。</li>
     * </ol>
     *
     * <p>{@link #executeWithContext} 是推荐入口，会先同步 {@link InvocationContext}
     * 中的 run 上下文到 {@link AgentContext}。</p>
     */
    @Override
    public String execute(ToolExecutionRequest request, Object memoryId) {
        return executeWithResult(request, memoryId).output();
    }

    /** 同步工具的正文与已判定的业务状态，供等待成员持久化；挂起控制信号仍原样抛出。 */
    public record InvocationResult(String output, boolean success) {
    }

    /** 保留路由器的业务状态，避免返回失败正文后被等待成员当作成功。 */
    public InvocationResult executeWithResult(ToolExecutionRequest request, Object memoryId) {
        String toolCallId = durableToolCallId(request.name(), resolveToolCallId(request));
        AgentContext.setToolCallId(toolCallId);
        try {
            Map<String, Object> params = parseArguments(request.arguments());
            // 有正文准备组件时只需要计数与拦截事实，建议正文从所选版本读取；
            // 兼容构造没有该组件，直接取守卫自带的完整提示，保持字符串入口的旧行为。
            LangchainRepeatedToolCallGuard.Decision repeatDecision = promptPreparation != null
                    ? LangchainRepeatedToolCallGuard.beforeInvokeFacts(request.name(), params, objectMapper)
                    : LangchainRepeatedToolCallGuard.beforeInvoke(request.name(), params, objectMapper);
            if (repeatDecision.blocked()) {
                // 重复调用被拦截时也发射 FINISHED 事件，避免前端 UI card 一直转圈
                String output = promptPreparation != null
                        ? promptPreparation.repeatedError(repeatDecision)
                        : repeatDecision.outputOrHint();
                emitToolCallFinished(toolCallId, request.name(), params, false, output, 0L);
                return new InvocationResult(output, false);
            }

            // emit STARTED
            emitToolCallStarted(toolCallId, request.name(), params);

            if (AgentToolRegistry.jobKind(request.name()) == AsyncToolTaskKind.SANDBOX_TOOL
                    && pythonSandboxDispatchStore != null
                    && pythonSandboxDispatchStore.isInvocationBlocked(AgentContext.getRunId())) {
                String output = "DURABLE_TOOL_JOB_CONTEXT_UNAVAILABLE: " + request.name() + " requires a "
                        + "persisted node identity before creating a Sandbox task";
                emitToolCallFinished(toolCallId, request.name(), params, false, output, 0L);
                return new InvocationResult(output, false);
            }

            Instant start = Instant.now();
            String output = null;
            // 展示摘要优先用未压缩原文：工具输出被截断成引用信封时，output 里已没有代码与条数。
            String summaryOutput = null;
            boolean success = true;
            // 限流拒绝（本层 LC4j Semaphore 或下游权重限流）时工具没有真正执行，
            // FINISHED 事件只用于前端展示收尾，必须带 creditsConsumed=0 和可区分的拒绝标记
            boolean throttleRejected = false;
            String throttleLayer = null;
            long weightLimitWaitMillis = 0L;

            ToolThrottleResult throttleResult = toolThrottle.tryAcquire(request.name());
            if (!throttleResult.acquired() && throttleResult.failureReason() != null) {
                // 限流等待超时或被打断时，返回带限流类别的标准失败信封（工具没有真正执行），
                // 不把整个 run 判为失败
                String reason = throttleResult.failureReason();
                log.warn("Tool throttled: tool={} reason={}", request.name(), reason);
                output = SandboxJobResponses.fail(objectMapper, request.name(),
                        "TOOL_WEIGHT_LIMIT_EXCEEDED", reason, Map.of(),
                        ToolFailureCategory.RATE_LIMITED_OR_CAPACITY);
                success = false;
                throttleRejected = true;
                throttleLayer = "lc4j_semaphore";
            } else {
                PerToolCallBudgetStore.Decision perToolDecision = consumePerToolBudget(request.name(), toolCallId);
                if (perToolDecision == PerToolCallBudgetStore.Decision.EXCEEDED) {
                    if (throttleResult.acquired()) {
                        toolThrottle.release(throttleResult);
                    }
                    output = SandboxJobResponses.fail(objectMapper, request.name(),
                            UserCapabilities.TOOL_CALL_BUDGET_EXCEEDED,
                            "本轮该工具的调用次数已经用完", Map.of("tool", request.name()),
                            ToolFailureCategory.RATE_LIMITED_OR_CAPACITY);
                    emitToolCallFinished(toolCallId, request.name(), params, false, output, 0L);
                    return new InvocationResult(output, false);
                }
                boolean consumedPerTool = perToolDecision == PerToolCallBudgetStore.Decision.CONFIRMED;
                try {
                    // invokeWithMeta 可能直接返回结果；后台任务超时未完成时，会抛出专门的
                    // 挂起信号异常，通知上层任务已转后台、可以释放线程。
                    ToolRouter.ToolInvocationResult result = toolRouter.invokeWithMeta(request.name(), params);
                    // 只有真正的终态结果才走普通的 output/success 收尾流程。
                    output = result.getOutput();
                    summaryOutput = result.summaryOutput();
                    success = result.isSuccess();
                    if (result.isThrottleRejected()) {
                        throttleRejected = true;
                        throttleLayer = "weight_limit";
                        weightLimitWaitMillis = result.getWeightLimitWaitMillis();
                        if (consumedPerTool) {
                            releasePerToolBudget(request.name(), toolCallId);
                        }
                    } else if (!result.isExecuted()) {
                        if (consumedPerTool) {
                            releasePerToolBudget(request.name(), toolCallId);
                        }
                    } else if (result.isExecuted()) {
                        // 工具已经跑完才累加防重计数；限流拒绝、能力关闭、压测注入失败未执行的路径不算次数。
                        LangchainRepeatedToolCallGuard.afterSuccessfulInvoke(request.name(), params, objectMapper);
                    }
                } catch (ToolJobInjectedInterruption interruption) {
                    // 不发普通 FINISHED：当前 worker 要模拟在精确进程窗口退出，恢复链会接管。
                    throw interruption;
                } catch (ExternalToolJobPendingException pending) {
                    // 挂起异常表示 Sandbox 后台任务仍在运行，等待终态事件到来。
                    // 这里不能转成字符串 output，否则 LLM 会误以为工具已经完成。
                    // 这里也不能写 TOOL_CALL_FINISHED；终态事件由 reconciler/finalizer
                    //（后台任务的进度对账与终态处理组件）负责写入。
                    // 原样重抛可保留 runId/toolCallId/attempt，供上层生成可恢复的挂起结果。
                    throw pending;
                } catch (WaitGroupMemberPendingException pending) {
                    // 新调度器版本的等待成员：沙箱任务已经建好，只是这次调用不再等它。
                    // 与上面同样是控制信号，不能变成工具失败文本，也不能写 TOOL_CALL_FINISHED；
                    // 事实由派发器写进成员行，终态结果由结果接收方按派发证明写入。
                    throw pending;
                } catch (RunBudgetException budget) {
                    // Run 级预算在派发前拒绝：工具没有执行，这不是工具故障。
                    // 输出与 V2 成员渲染同款的结构化拒绝信封（dimension/used/limit 取自异常携带的
                    // 捕获时事实），模型能区分「工具坏了」和「额度用完」。
                    if (consumedPerTool) {
                        releasePerToolBudget(request.name(), toolCallId);
                    }
                    output = promptPreparation != null ? promptPreparation.budgetRejection(budget)
                            : WaitMemberResultPayload.budgetRejectionText(budget.getDimension(),
                            budget.getActual(), budget.getLimit(), objectMapper);
                    summaryOutput = null;
                    success = false;
                    log.warn("Tool invocation rejected by run budget: tool={} runId={} dimension={} {}/{}",
                            request.name(), AgentContext.getRunId(), budget.getDimension(),
                            budget.getActual(), budget.getLimit());
                } catch (Exception e) {
                    // 批量工具的阻止发送异常可能被 CompletableFuture.join() 包成 CompletionException：
                    // 先按原因链识别并原样上抛，不能退化成普通工具失败信封。
                    ModelSendBlocks.rethrowIfBlocked(e);
                    // 其余异常收敛为带上游/系统故障类别的标准失败信封，不再退化为裸文本。
                    output = SandboxJobResponses.fail(objectMapper, request.name(),
                            "TOOL_INVOCATION_ERROR", e.getMessage(), Map.of(),
                            ToolFailureCategory.UPSTREAM_OR_SYSTEM);
                    summaryOutput = null;
                    success = false;
                    log.warn("Tool invocation failed: tool={}, runId={}", request.name(), AgentContext.getRunId(), e);
                    // 异常也是执行结果，要计数
                    LangchainRepeatedToolCallGuard.afterSuccessfulInvoke(request.name(), params, objectMapper);
                } finally {
                    if (throttleResult.acquired()) {
                        toolThrottle.release(throttleResult);
                    }
                }
            }

            long durationMs = Duration.between(start, Instant.now()).toMillis();
            // 限流拒绝时工具没有真正执行，不计入执行耗时统计
            if (!throttleRejected) {
                toolThrottle.recordExecution(request.name(), durationMs);
            }
            emitToolCallFinished(toolCallId, request.name(), params, success, output, durationMs,
                    throttleRejected, throttleLayer, weightLimitWaitMillis, summaryOutput);

            Map<String, String> datasetRefs = LangchainDatasetRefContext.snapshot();
            DatasetRefRegistry.registerFromJson(output, datasetRefs);
            LangchainDatasetRefContext.set(datasetRefs);
            // 成功结果也可能包含 dataset_ids 和 error 字段；纠正提示只用于已判定失败的调用。
            if (!success && needsDatasetRetryHint(output)) {
                output = promptPreparation != null
                        ? promptPreparation.appendDatasetAdvice(output, request.name(),
                        output.toLowerCase().contains("run_level_ids_unavailable"), datasetRefs)
                        : appendDatasetRetryHintIfNeeded(request.name(), output, datasetRefs);
            }
            output = promptPreparation != null
                    ? promptPreparation.appendRepeatedAdvice(output, repeatDecision)
                    : appendRepeatedToolCallHintIfNeeded(output, repeatDecision);
            return new InvocationResult(output, success);
        } finally {
            AgentContext.clearToolCallId();
        }
    }

    /** 先通过 {@link LangchainRunContextBridge} 将调用参数放入线程上下文，再执行这次工具调用。 */
    @Override
    public ToolExecutionResult executeWithContext(ToolExecutionRequest request, InvocationContext context) {
        if (context != null) {
            LangchainRunContextBridge.apply(context.invocationParameters());
        }
        InvocationResult result = executeWithResult(request, context == null ? null : context.chatMemoryId());
        return ToolExecutionResult.builder()
                .resultText(result.output())
                .attributes(Map.of())
                .build();
    }

    /** 解析模型输出的 tool arguments JSON；解析失败时保留 raw 字段避免整次调用 NPE。 */
    private Map<String, Object> parseArguments(String arguments) {
        if (arguments == null || arguments.isBlank()) {
            return Map.of();
        }
        try {
            return objectMapper.readValue(arguments, MAP_TYPE);
        } catch (Exception ignored) {
            return Map.of("raw", arguments);
        }
    }

    /**
     * 解析或生成 tool_call_id，确保 SSE 事件与 observability trace 的归属一致。
     *
     * <p>优先级：LC4j 请求自带的 ID > 随机 UUID。
     * LC4j 在每次 tool loop 中会为 ToolExecutionRequest 分配稳定 ID（通常来自模型输出），
     * 复用该 ID 可保证前端 SSE 流中的 TOOL_CALL_STARTED/TOOL_CALL_FINISHED 与
     * observability timeline 里的 tool trace 一一对应。</p>
     *
     * @param request LC4j 的 tool 执行请求
     * @return 稳定的 tool_call_id 字符串
     */
    private String resolveToolCallId(ToolExecutionRequest request) {
        String id = request == null ? null : request.id();
        if (id != null && !id.isBlank()) {
            return id;
        }
        return UUID.randomUUID().toString();
    }

    /**
     * 模型返回的 tool call id 只保证在一轮模型回复内唯一。双池会为每个 Todo 单独调用模型，
     * 因此两个不同工作项都可能得到 {@code executePython_2}；直接拿它生成 operationId 会让
     * Sandbox 把第二个真实任务当成第一个任务的幂等重放。
     *
     * <p>沙箱后台长工具的持久身份追加节点工作项的稳定五字段摘要。同一工作项中断、重启或
     * 重新领取时摘要不变，不同计划代际、节点、节点尝试或执行分段则使用不同的摘要输入。
     * 其他工具没有跨进程持久作业，继续保留模型原始 id。</p>
     */
    private String durableToolCallId(String toolName, String rawToolCallId) {
        // 是否「会转后台」以描述符注册表为准（executePython），不再按名单硬编码。
        if (AgentToolRegistry.jobKind(toolName) != AsyncToolTaskKind.SANDBOX_TOOL) {
            return rawToolCallId;
        }
        DualPoolToolJobExecutionContext.Snapshot snapshot = DualPoolToolJobExecutionContext.current();
        if (snapshot == null || snapshot.identity() == null) {
            return rawToolCallId;
        }
        return DurableToolCallIds.forTool(toolName, rawToolCallId, snapshot.identity());
    }

    /**
     * executePython 等工具若因 dataset_ids / manifest_ids 错误失败，把当前 run 已知的 ref 列表写进 hint，
     * 引导模型先用 listMyData 解析 run-level 整数 ID，避免继续重试 raw id / path / placeholder。
     */
    private String appendDatasetRetryHintIfNeeded(String toolName, String output, Map<String, String> datasetRefs) {
        if (!needsDatasetRetryHint(output)) return output;
        String lower = output.toLowerCase();
        StringBuilder hint = new StringBuilder(output);
        // 提示按实际工具名生成：executePython 与 queryDataset 共用这套 run 级编号约定。
        hint.append("\n\n_retry_hint_: ").append(toolName).append(" failed because the run-level dataset_ids/manifest_ids are missing, invalid, or unavailable. ");
        if ("queryDataset".equals(toolName)) {
            hint.append(toolName).append(" expects current run-level integer dataset_ids, not raw dataset_id strings, paths, or scope hashes. ");
        } else {
            hint.append(toolName).append(" expects current run-level integer dataset_ids / manifest_ids, not raw dataset_id / manifest_id strings, paths, or scope hashes. ");
        }
        hint.append("Call listMyData first (query_type=dataset or query_type=manifest) to resolve the integer ids for this run before retrying. ");
        if (lower.contains("run_level_ids_unavailable")) {
            hint.append("RUN_LEVEL_IDS_UNAVAILABLE means the active run registry is not available; do not keep retrying the same raw ids. ");
        }
        if (datasetRefs != null && !datasetRefs.isEmpty()) {
            hint.append("Observed raw ids available for lookup: ");
            hint.append(String.join(",", datasetRefs.keySet()));
            hint.append(". Resolve them through listMyData instead of passing them directly.");
        } else {
            hint.append("If listMyData has no data, call a market data tool first, then listMyData, and do not use placeholders such as placeholder/data/test or hand-code market data.");
        }
        return hint.toString();
    }

    private boolean needsDatasetRetryHint(String output) {
        if (output == null || output.isBlank()) return false;
        String lower = output.toLowerCase();
        return lower.contains("missing_dataset_ids") || lower.contains("missing dataset_ids")
                || lower.contains("invalid dataset_ids") || lower.contains("missing_manifest_ids")
                || lower.contains("missing manifest_ids") || lower.contains("invalid_manifest_ids")
                || lower.contains("invalid manifest_ids") || lower.contains("run_level_ids_unavailable")
                || lower.contains("dataset_id directory not found")
                || (lower.contains("dataset_ids") && containsFailureWord(lower))
                || (lower.contains("manifest_ids") && containsFailureWord(lower));
    }

    private boolean containsFailureWord(String lowerOutput) {
        return lowerOutput.contains("error")
                || lowerOutput.contains("failed")
                || lowerOutput.contains("failure")
                || lowerOutput.contains("missing")
                || lowerOutput.contains("invalid")
                || lowerOutput.contains("not found");
    }

    /** 未 blocked 但已重复调用时，在 output 末尾追加提示，供模型下一轮改参。 */
    private String appendRepeatedToolCallHintIfNeeded(String output,
                                                      LangchainRepeatedToolCallGuard.Decision repeatDecision) {
        if (repeatDecision == null || !repeatDecision.repeated() || repeatDecision.blocked()) {
            return output;
        }
        String base = output == null ? "" : output;
        return base + "\n\n_retry_hint_: " + repeatDecision.outputOrHint();
    }

    // ── Tool call event emission helpers ──

    /**
     * 发射 TOOL_CALL_STARTED 事件，经 SSE 推送 + Redis 持久化。
     *
     * <p>payload 包含 tool_call_id（与 observability traceId 对齐）、tool_name、arguments、
     * 以及 {@link AgentSsePayloadSupport} 注入的 workflow/phase/stage/todo_id 归属信息。
     * 若 AgentContext 中缺失 runId 或 userId（如单元测试场景），则跳过发射并打 warn 日志，
     * 避免 NPE 中断 tool loop。</p>
     *
     * @param toolCallId 本次 tool call 的稳定 ID
     * @param toolName   工具名
     * @param arguments  解析后的参数映射
     */
    private ToolDisplaySummaryResult generateDisplay(ToolDisplaySummaryContext context) {
        ToolDisplaySummaryGenerator generator = toolDisplaySummaryGenerator != null
                ? toolDisplaySummaryGenerator : DISPLAY_SUMMARY_GENERATOR;
        ToolDisplaySummaryResult display = null;
        try {
            display = generator.generate(context);
        } catch (RuntimeException e) {
            log.warn("工具展示摘要生成失败，已回退规则摘要: tool={}, error={}", context.toolName(), e.getMessage());
        }
        if (display == null) {
            display = DISPLAY_SUMMARY_GENERATOR.generate(context);
        }
        return display == null ? new ToolDisplaySummaryResult(null, null) : display;
    }

    private void emitToolCallStarted(String toolCallId, String toolName, Map<String, Object> arguments) {
        String runId = AgentContext.getRunId();
        String userId = AgentContext.getUserId();
        if (runId == null || userId == null) {
            log.warn("Skip TOOL_CALL_STARTED: missing runId or userId in AgentContext. tool={}", toolName);
            return;
        }
        Map<String, Object> payload = new HashMap<>();
        payload.put("tool_call_id", toolCallId);
        payload.put("tool_name", toolName);
        payload.put("arguments", arguments);
        ToolDisplaySummaryResult display = generateDisplay(
                ToolDisplaySummaryContext.forStart(toolName, AgentToolRegistry.displayName(toolName), arguments));
        if (display.displayName() != null) {
            payload.put("tool_display_name", display.displayName());
        }
        if (display.displaySummary() != null) {
            payload.put("display_summary", display.displaySummary());
        }
        String phase = AgentContext.getPhase();
        if (phase != null && !phase.isBlank()) {
            payload.put("phase", phase);
        }
        AgentSsePayloadSupport.putExecutionAttribution(payload);
        putSourceNodeIdentity(payload, runId);
        agentEventService.append(runId, userId, "TOOL_CALL_STARTED", payload);
    }

    /**
     * 发射 TOOL_CALL_FINISHED 事件，经 SSE 推送 + Redis 持久化。
     *
     * <p>payload 包含 tool_call_id、执行结果（success/duration_ms）、result_preview（截断预览，
     * 避免超大结果超出事件体大小限制），以及 {@link AgentSsePayloadSupport} 注入的归属信息。
     * 重复调用被拦截时也会发射本事件，使前端 UI card 能从「loading」状态恢复为错误展示，
     * 不会一直转圈。</p>
     *
     * @param toolCallId  本次 tool call 的稳定 ID
     * @param toolName    工具名
     * @param arguments   解析后的参数映射
     * @param success     工具执行是否成功（ToolRouter 返回 isSuccess）
     * @param output      工具输出文本（可能为异常消息）
     * @param durationMs  工具执行耗时（毫秒）
     */
    private void emitToolCallFinished(String toolCallId, String toolName, Map<String, Object> arguments,
                                      boolean success, String output, long durationMs) {
        emitToolCallFinished(toolCallId, toolName, arguments, success, output, durationMs, false, null, 0L);
    }

    private void emitToolCallFinished(String toolCallId, String toolName, Map<String, Object> arguments,
                                      boolean success, String output, long durationMs,
                                      boolean throttleRejected, String throttleLayer,
                                      long weightLimitWaitMillis) {
        emitToolCallFinished(toolCallId, toolName, arguments, success, output, durationMs,
                throttleRejected, throttleLayer, weightLimitWaitMillis, output);
    }

    private void emitToolCallFinished(String toolCallId, String toolName, Map<String, Object> arguments,
                                      boolean success, String output, long durationMs,
                                      boolean throttleRejected, String throttleLayer,
                                      long weightLimitWaitMillis, String summaryOutput) {
        String runId = AgentContext.getRunId();
        String userId = AgentContext.getUserId();
        if (runId == null || userId == null) {
            log.warn("Skip TOOL_CALL_FINISHED: missing runId or userId in AgentContext. tool={}", toolName);
            return;
        }
        Map<String, Object> payload = new HashMap<>();
        payload.put("tool_call_id", toolCallId);
        payload.put("tool_name", toolName);
        payload.put("arguments", arguments);
        boolean budgetExceeded = isToolCallBudgetExceeded(output);
        String summaryText = summaryOutput == null || summaryOutput.isBlank() ? output : summaryOutput;
        ToolDisplaySummaryResult display = generateDisplay(
                ToolDisplaySummaryContext.forFinish(
                        toolName, AgentToolRegistry.displayName(toolName), arguments, summaryText,
                        success, throttleRejected, budgetExceeded, null,
                        null, durationMs));
        if (display.displayName() != null) {
            payload.put("tool_display_name", display.displayName());
        }
        if (display.displaySummary() != null) {
            payload.put("display_summary", display.displaySummary());
        }
        payload.put("success", success);
        payload.put("result_preview", preview(output));
        payload.put("duration_ms", durationMs);
        if (throttleRejected || isToolCallBudgetExceeded(output)) {
            /*
             * 限流拒绝或单工具次数用尽时工具没有真正执行，显式写 creditsConsumed=0。
             */
            payload.put("creditsConsumed", 0);
            if (throttleRejected) {
                payload.put("rejected_by_throttle", true);
                payload.put("throttle_layer", throttleLayer);
                payload.put("weightLimitWaitMillis", weightLimitWaitMillis);
                Map<String, Object> paramsWithWait = new HashMap<>(arguments == null ? Map.of() : arguments);
                paramsWithWait.put("weightLimitWaitMillis", weightLimitWaitMillis);
                payload.put("arguments", paramsWithWait);
            }
        }
        String phase = AgentContext.getPhase();
        if (phase != null && !phase.isBlank()) {
            payload.put("phase", phase);
        }
        AgentSsePayloadSupport.putExecutionAttribution(payload);
        putSourceNodeIdentity(payload, runId);
        // 沙箱后台长工具的终态由 finalizer 按同一 dedupeKey 幂等写入，这里用 appendOnce 防重复。
        if (AgentToolRegistry.jobKind(toolName) == AsyncToolTaskKind.SANDBOX_TOOL) {
            String dedupeKey = runId + ":" + toolCallId + ":logical_terminal";
            agentEventService.appendOnce(runId, userId, "TOOL_CALL_FINISHED", dedupeKey, payload);
        } else {
            agentEventService.append(runId, userId, "TOOL_CALL_FINISHED", payload);
        }
    }

    /** 使用本次工具执行时冻结的节点身份，避免恢复后的新代次被补到旧调用上。 */
    private static void putSourceNodeIdentity(Map<String, Object> payload, String runId) {
        var context = DualPoolToolJobExecutionContext.current();
        if (context == null || context.identity() == null || !runId.equals(context.identity().runId())) {
            return;
        }
        var identity = context.identity();
        payload.put("plan_generation", identity.planGeneration());
        payload.put("node_id", identity.nodeId());
        payload.putIfAbsent("todo_id", identity.nodeId());
        payload.put("node_attempt", identity.nodeAttempt());
        payload.put("segment_sequence", identity.segmentSequence());
    }

    /**
     * 截断工具输出文本，用于事件 payload 的 result_preview 字段。
     *
     * <p>防止超大结果（如包含数千行的日线数据）直接塞进 SSE 事件体导致 payload 过大。
     * 完整输出会先由 {@code AgentRunObservabilityService} 写入 Redis detail blob；
     * 持久化后的 observability trace 只保留 outputPreview / detailBlobStored 等索引字段，
     * 前端通过 safe detail API 按需读取，过期则返回 expired/unavailable。</p>
     *
     * @param text 原始工具输出
     * @return 截断后的预览文本，若未超限则原样返回
     */
    private PerToolCallBudgetStore.Decision consumePerToolBudget(String toolName, String toolCallId) {
        if (rootTreeCallBudget == null) {
            return PerToolCallBudgetStore.Decision.ALREADY_COUNTED;
        }
        return rootTreeCallBudget.tryConsumePerTool(AgentContext.getRunId(), toolName, toolCallId);
    }

    private void releasePerToolBudget(String toolName, String toolCallId) {
        if (rootTreeCallBudget != null) {
            rootTreeCallBudget.releasePerTool(AgentContext.getRunId(), toolName, toolCallId);
        }
    }

    private static boolean isToolCallBudgetExceeded(String output) {
        return output != null && output.contains(UserCapabilities.TOOL_CALL_BUDGET_EXCEEDED);
    }

    private String preview(String text) {
        if (text == null) {
            return "";
        }
        if (text.length() <= OUTPUT_PREVIEW_MAX_CHARS) {
            return text;
        }
        return text.substring(0, OUTPUT_PREVIEW_MAX_CHARS) + "... (truncated, length=" + text.length() + ")";
    }
}
