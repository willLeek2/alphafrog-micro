package world.willfrog.agent.tools.router;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import lombok.Builder;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import world.willfrog.agent.platform.config.AgentLlmProperties;
import world.willfrog.agent.platform.config.StressTestProperties;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.agent.platform.display.RuleBasedToolDisplaySummaryGenerator;
import world.willfrog.agent.platform.display.ToolDisplaySummaryContext;
import world.willfrog.agent.platform.display.ToolDisplaySummaryGenerator;
import world.willfrog.agent.platform.display.ToolDisplaySummaryResult;
import world.willfrog.agent.platform.display.ToolSummaryRefinerCoordinator;
import world.willfrog.agent.platform.failure.ToolFailureCategory;
import world.willfrog.agent.platform.dataanalysis.ExternalToolJobPendingException;
import world.willfrog.agent.platform.wait.WaitGroupMemberPendingException;
import world.willfrog.agent.platform.dataanalysis.ToolJobInjectedInterruption;
import world.willfrog.agent.platform.service.AgentLlmLocalConfigLoader;
import world.willfrog.agent.platform.service.AgentRunObservabilityService;
import world.willfrog.agent.platform.service.AgentRunTraceDetailWriter;
import world.willfrog.agent.platform.service.ToolTraceDetailIdContext;
import world.willfrog.agent.platform.capability.RunCapabilitySnapshot;
import world.willfrog.agent.platform.capability.UserCapabilities;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.form.FormArchitecture;
import world.willfrog.agent.platform.form.FormToolPolicy;
import world.willfrog.agent.platform.form.RootFormLock;
import world.willfrog.agent.platform.mapper.AgentRunMapper;
import world.willfrog.agent.platform.service.AgentRunBudgetService;
import world.willfrog.agent.platform.treebudget.PerToolCallBudgetStore;
import world.willfrog.agent.platform.artifact.RawPayloadLocator;
import world.willfrog.agent.platform.artifact.ToolOutputReadResult;
import world.willfrog.agent.platform.artifact.ToolOutputRefService;
import world.willfrog.agent.tools.docs.LoadToolGuideTool;
import world.willfrog.agent.tools.dataset.ListMyDataTool;
import world.willfrog.agent.tools.dataset.PromoteDatasetTool;
import world.willfrog.agent.tools.market.export.MarketHistoryExportTools;
import world.willfrog.agent.tools.portfolio.PortfolioSiloSnapshotTools;
import world.willfrog.agent.tools.compaction.RereadToolHandler;
import world.willfrog.agent.tools.compaction.ToolOutputCompactionService;
import world.willfrog.agent.tools.business.BusinessDataEntryTool;
import world.willfrog.agent.tools.finance.FinanceMethodTools;
import world.willfrog.agent.tools.market.MarketDataTools;
import world.willfrog.agent.tools.market.advanced.AdvancedSearchRequest;
import world.willfrog.agent.tools.dataanalysis.DatasetQueryTools;
import world.willfrog.agent.tools.dataanalysis.MarketDbQueryTools;
import world.willfrog.agent.tools.python.PythonSandboxTools;
import world.willfrog.agent.tools.python.SandboxFileTools;
import world.willfrog.agent.tools.rag.RagTools;
import world.willfrog.agent.tools.registry.AgentToolRegistry;
import world.willfrog.agent.tools.search.SearchTools;
import world.willfrog.alphafrogmicro.common.racing.RacingCallException;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlocks;

import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlocked;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlockedException;
import java.util.function.Supplier;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * 工具调用统一路由器，是 LLM 决定调用工具后，所有业务工具的执行入口。
 *
 * <p>可路由工具名集合由 {@link AgentToolRegistry#declaredToolNames()} 计算，
 * 本路由器只负责分发已在注册表中声明的工具。spawnSubAgent 与 waitForSubAgent 由执行层的
 * 子运行桥在进入本类之前分流，不在这里保留分支。</p>
 *
 * <p>agentLangchainService 的 {@code ToolRouterToolExecutor} 只负责把 LC4j 的 tool call
 * 接入本类；真正的业务语义在本类：是否允许调用、是否超预算、是否命中缓存、
 * 结果如何写 observability、异常如何包装成统一 JSON。
 * 因此本类是「模型工具调用」通往「平台业务工具」的唯一入口。讲解要点见
 * {@code agent-working-docs/code-review/phase2/agent-run-overall/tool-routing-interview-points.md}。</p>
 *
 * <p>Agent V2 前端接入后，工具调用还多了一层实时事件契约：
 * {@code ToolRouterToolExecutor} 负责发 {@code TOOL_CALL_STARTED/FINISHED}，
 * 本类负责把同一次调用写入 observability。两边必须共享同一个 {@code tool_call_id}
 * （通过 {@link AgentContext} 传递），这样前端点击工具卡片时才能用
 * {@code runId + tool_call_id} 懒加载 safe detail，而不是扫描整份 trace。</p>
 *
 * <h3>位置与角色</h3>
 * 在 agentLangchainService 中，{@code ToolRouterToolExecutor} 将 LLM 返回的
 * {@code tool_calls} 交给 {@link #invokeWithMeta(String, Map)}。业务工具与子代理控制工具
 * 因而共享同一套预算、限流、缓存选择和观测入口，不依赖已删除的 legacy 执行器旁路。
 *
 * <h3>核心职责</h3>
 * <ol>
 *   <li><b>参数兼容</b>：不同 LLM 可能输出不同的参数键（{@code tsCode}、{@code ts_code}、
 *       {@code code}、{@code stock_code}、{@code arg0} 等），路由器统一在此层做别名兼容，
 *       下层工具实现只接收标准字段。</li>
 *   <li><b>能力校验</b>：在路由前检查 run 级能力开关（如 webSearch 未开启时拒绝 searchWeb）。</li>
 *   <li><b>预算检查</b>：调用 {@link AgentRunBudgetService#checkBeforeToolCall} 检查
 *       run 总额度/总耗时预算是否已用尽。</li>
 *   <li><b>结果缓存</b>：通过 {@link ToolResultCacheService} 对工具结果按 user/run scope
 *       做缓存复用（缺身份时 fail-closed 跳过共享缓存），节省重复调用成本。</li>
 *   <li><b>观测记录</b>：通过 {@link AgentRunObservabilityService#recordToolCall} 记录每一次
 *       工具调用 trace（参数、结果摘要、耗时、是否命中缓存等），供 run 观测视图和
 *       safe detail 懒加载使用。</li>
 *   <li><b>并发权重限制</b>：通过 {@link ToolWeightedLimitService} 对批量工具调用按有效权重限流，
 *       避免一次批量日线查询占满下游资源。</li>
 *   <li><b>故障注入</b>：根据 {@link StressTestProperties} 注入模拟延迟/失败，用于压测。</li>
 *   <li><b>指标采集</b>：通过 Micrometer Timer 记录每个工具的调用耗时分布。</li>
 * </ol>
 *
 * <h3>统一响应格式</h3>
 * 所有路由出口（成功/失败/不支持的工具）都返回标准 JSON 响应：
 * <pre>
 * { "ok": true|false,
 *   "tool": "xxx",
 *   "data": { ... },
 *   "error": { "code": "...", "message": "...", "details": {...} }
 * }
 * </pre>
 *
 * @see world.willfrog.agentlangchain.tools.ToolRouterToolExecutor
 * @see ToolResultCacheService
 * @see AgentRunObservabilityService
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class ToolRouter {

    /** 行情数据工具集（个股、指数、基金、财报） */
    private final MarketDataTools marketDataTools;
    /** RAG 检索工具集（ragSearch、loadDocument） */
    private final RagTools ragTools;
    /** 网页搜索工具集（searchWeb），受 AgentContext.isWebSearchEnabled 能力开关控制 */
    private final SearchTools searchTools;
    /** Python 沙箱执行工具集（executePython） */
    private final PythonSandboxTools pythonSandboxTools;
    /** 数据集统计工具集（queryDataset）：进程内 DuckDB 执行 */
    private final DatasetQueryTools datasetQueryTools;
    /** 管理员行情库查询工具集（queryMarketDb）：只读 PostgreSQL 同步执行 */
    private final MarketDbQueryTools marketDbQueryTools;
    /** 金融方法建议工具（resolveFinanceMethods），只读建议工具。 */
    private final FinanceMethodTools financeMethodTools;
    /** 平台工具指南加载工具（loadToolGuide） */
    private final LoadToolGuideTool loadToolGuideTool;
    /** 260623-harness-optimization-02: 列出当前 agent run 已落盘 dataset / manifest（listMyData） */
    private final ListMyDataTool listMyDataTool;
    /** 运行时 LLM/执行配置（含 ETF 复权因子灰度开关） */
    private final AgentLlmProperties llmProperties;
    /** 工具结果缓存服务，按 toolName + params + scope 做去重缓存 */
    private final ToolResultCacheService toolResultCacheService;
    /** rawRef 重读工具 */
    private final RereadToolHandler rereadToolHandler;
    /** 观测数据服务，记录每次工具调用的 trace（参数、结果、耗时、缓存元数据等） */
    private final AgentRunObservabilityService observabilityService;
    /** JSON 序列化/反序列化，用于构建标准响应和判断工具成功状态 */
    private final ObjectMapper objectMapper;
    /** Micrometer 指标注册中心，用于按 toolName 标签上报工具调用耗时 */
    private final MeterRegistry meterRegistry;
    /** 压测开关，控制故障注入（模拟延迟、模拟失败） */
    private final StressTestProperties stressTestProperties;
    /** 按 toolName 缓存 Timer 实例，避免每次调用重新构建（线程安全） */
    private final ConcurrentHashMap<String, Timer> toolCallTimers = new ConcurrentHashMap<>();
    // D07：权重限流拒绝的独立低基数计数（toolName × layer，layer 当前恒为 weight_limit），
    // 与成功 toolCalls 累加器分离；LC4j 层拒绝发生在进入 Router 之前，不经本计数器
    private final ConcurrentHashMap<String, Counter> throttleRejectionCounters = new ConcurrentHashMap<>();

    /**
     * Run 级预算服务 — 可选注入（@Autowired(required = false)），
     * 避免在没有完整 Spring 上下文的单元测试环境中出错。
     * 若为 null，则跳过预算检查。
     */
    @Autowired(required = false)
    private AgentRunBudgetService budgetService;

    /**
     * 本地热加载配置 — 可选注入，用于覆盖 application.yml 中的 execution 开关。
     */
    @Autowired(required = false)
    private AgentLlmLocalConfigLoader localConfigLoader;

    /**
     * 工具级并发权重限制服务。
     *
     * <p>批量查询工具一次调用可能携带多个代码或关键词，run 级 toolCalls 只会计为一次。
     * 为了避免模型用少量批量调用压垮下游，这里再引入按「有效权重」计算的并发限制。
     * 该依赖可选，是为了让不需要限流能力的测试上下文仍可启动。</p>
     */
    @Autowired(required = false)
    private ToolWeightedLimitService toolWeightedLimitService;

    @Autowired(required = false)
    private PerToolCallBudgetStore perToolCallBudgetStore;

    @Autowired(required = false)
    private AgentRunMapper agentRunMapper;

    /**
     * 014-data-04 promoteDatasetToPlatform 工具实现。可选注入（@Autowired(required = false)），
     * 与上面几个可选依赖同理：不改构造签名（既有 new ToolRouter 调用点不受影响）；Bean 不在
     * （如纯单元测试上下文）时分发返回结构化 TOOL_UNAVAILABLE，不空指针。
     */
    @Autowired(required = false)
    private PromoteDatasetTool promoteDatasetTool;

    @Autowired(required = false)
    private MarketHistoryExportTools marketHistoryExportTools;

    @Autowired(required = false)
    private PortfolioSiloSnapshotTools portfolioSiloSnapshotTools;

    @Autowired(required = false)
    private ToolRouterPromptPreparation promptPreparation;

    /**
     * 技能形态六项受控文件工具实现。可选注入（@Autowired(required = false)），
     * 不通过构造注入，避免「SandboxFileTools 被路由调用」与路由持有形成循环依赖；
     * 字段为空时六项工具返回 WORKSPACE_ACQUIRE_UNAVAILABLE 标准错误信封。
     */
    @Autowired(required = false)
    private SandboxFileTools sandboxFileTools;

    /**
     * 统一业务数据入口实现。可选注入（@Autowired(required = false)），
     * 未装配时返回工作区获取不可用的标准错误信封。
     */
    @Autowired(required = false)
    private BusinessDataEntryTool businessDataEntryTool;

    /** 工具中文短名与单行摘要生成器；未注入时退回纯规则实现。 */
    @Autowired(required = false)
    private ToolDisplaySummaryGenerator toolDisplaySummaryGenerator;

    /** 异步摘要润色协调器；默认开关关闭时不产生任何后台调用。 */
    @Autowired(required = false)
    private ToolSummaryRefinerCoordinator toolSummaryRefinerCoordinator;

    /**
     * 运行轨迹长期留存写入服务；可选注入，纯单元测试上下文缺失时跳过长期明细写入。
     * 它只负责非阻塞入队，压缩工具输出的 rawRef 原文读取在后台写入线程执行。
     */
    @Autowired(required = false)
    private AgentRunTraceDetailWriter runTraceDetailWriter;

    /**
     * 工具输出 rawRef 读取服务；可选注入，只在后台写入线程的读取回调里通过显式
     * runId/userId 调用，绝不在调用线程按 rawRef 读原文。
     */
    @Autowired(required = false)
    private ToolOutputRefService toolOutputRefService;

    /** rawRef 原文分页读取的绝对轮次上限，防止异常实现导致死循环（读到所需字符数即提前停止）。 */
    private static final int MAX_RAW_OUTPUT_READ_PAGES = 10_000;

    private static final ToolDisplaySummaryGenerator FALLBACK_SUMMARY_GENERATOR =
            new RuleBasedToolDisplaySummaryGenerator();

    /**
     * 工具调用主入口：执行预算检查、故障注入、缓存路由、观测记录的完整流程。
     *
     * <h4>执行步骤</h4>
     * <ol>
     *   <li>调用 {@link AgentRunBudgetService#checkBeforeToolCall} 检查 run 预算（若已用尽则抛出）。</li>
     *   <li>若开启了压测延迟注入，则 sleep 指定毫秒数。</li>
     *   <li>若开启了压测失败注入且命中概率，直接返回模拟失败结果，仍记录观测。</li>
     *   <li>正常路径：调用 {@link ToolResultCacheService#executeWithCache} 走缓存逻辑，
     *       缓存未命中时回调 {@link #executeDirect} 真正执行工具。</li>
     *   <li>无论命中缓存与否，都记录观测 trace 和耗时 Timer。</li>
     *   <li>组装 {@link ToolInvocationResult} 返回给调用方。</li>
     * </ol>
     *
     * @param toolName 工具名
     * @param params   工具参数（来自 LLM tool_calls 的 arguments JSON）
     * @return 包含输出文本、成功标志、耗时、缓存元数据的封装对象
     */
    public ToolInvocationResult invokeWithMeta(String toolName, Map<String, Object> params) {
        // 权限二次校验是第一段：读取根运行锁定的工具形态与当前运行 allowed_tools 名单，
        // 先于预算检查执行；拒绝或权限信息读取失败都返回标准错误信封且 executed=false。
        String permissionError = permissionCheckError(toolName);
        if (permissionError != null) {
            return ToolInvocationResult.builder()
                    .output(permissionError)
                    .success(false)
                    .durationMs(0)
                    .cacheMeta(null)
                    .executed(false)
                    .build();
        }
        // 预算检查：可能抛出 RunBudgetExceededException 中断本次工具调用
        if (budgetService != null) {
            budgetService.checkBeforeToolCall();
        }
        debugLog("tool invoke request: runId={}, tool={}, params={}",
                AgentContext.getRunId(), nvl(toolName), safeJson(params));

        // Fault injection: simulated latency
        // 压测场景下注入固定延迟，用于观察上游对慢工具的处理是否正常
        if (stressTestProperties.isToolLatencyEnabled() && stressTestProperties.getToolLatencyMs() > 0) {
            try {
                Thread.sleep(stressTestProperties.getToolLatencyMs());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        // Fault injection: simulated failure
        // 按指定概率随机返回失败，用于观察 ReAct 重试与降级是否正常工作
        if (stressTestProperties.getToolFailureRate() > 0 && Math.random() < stressTestProperties.getToolFailureRate()) {
            String errorResult = invocationError(toolName, "Simulated failure for stress test");
            // 压测注入失败没有调用真实工具，仅保留现有观测/结果/防重计数，不写运行轨迹长期明细。
            recordObservability(toolName, params, params, errorResult, 0, false, null, false, null, false);
            getOrCreateToolCallTimer(nvl(toolName)).record(0, TimeUnit.MILLISECONDS);
            // 压测注入失败没有调用真实工具，防重计数不算这次。
            return ToolInvocationResult.builder()
                    .output(errorResult)
                    .success(false)
                    .durationMs(0)
                    .cacheMeta(null)
                    .executed(false)
                    .build();
        }

        /*
         * 批量工具调用的 run 级计数仍是一次，因此这里用 WeightLease 表示对下游容量的占用。
         * 获取失败时返回可解析的标准错误，让模型可以缩小批量或稍后重试；获取成功后必须
         * 在 finally 释放，避免异常路径造成容量泄漏。
         */
        Optional<ToolWeightedLimitService.WeightLease> weightLease = Optional.empty();
        if (toolWeightedLimitService != null) {
            // toolCalls 预算按“模型发起了一次工具调用”计数，但真实资源占用可能远大于 1：
            // 例如批量行情查询一次请求里带多个资产，executePython 会占用沙箱工作线程。
            // WeightLease 让这些工具按有效权重参与限流，同时保持对模型暴露的工具调用次数语义不变。
            // tryAcquire 内部会排队；失败时拿不到 WeightLease，用本次调用耗时作为排队等待毫秒。
            long acquireStartedNanos = System.nanoTime();
            Optional<ToolWeightedLimitService.WeightLease> acquired = toolWeightedLimitService.tryAcquire(toolName, params);
            long acquireWaitMillis = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - acquireStartedNanos));
            if (acquired.isEmpty()) {
                int effectiveWeight = toolWeightedLimitService.previewEffectiveWeight(toolName, params);
                // 生产上下文用原根政策文案；没有提示词读取组件的纯单测退回内置文案。
                String errorResult = promptPreparation != null
                        ? prompts().weightLimit(toolName, effectiveWeight)
                        : weightLimitExceeded(toolName, effectiveWeight);
                /*
                 * D07 口径：限流拒绝 ≠ 已执行工具调用。不调用 recordObservability——
                 * 拒绝不得抬高 observability summary.toolCalls、不得消耗 maxToolCalls
                 * 判定额度；权重层拒绝用独立的低基数 Micrometer 计数观测
                 * （tool.call.throttle.rejected{toolName, layer=weight_limit}），
                 * 与成功调用累加器完全分离。throttleRejected 标记随结果传给 executor，
                 * 由其在 TOOL_CALL_FINISHED payload 写 creditsConsumed=0，
                 * 并把排队等待毫秒写进 FINISHED 的 params。
                 */
                getOrCreateThrottleRejectionCounter(nvl(toolName), "weight_limit").increment();
                return ToolInvocationResult.builder()
                        .output(errorResult)
                        .success(false)
                        .durationMs(acquireWaitMillis)
                        .cacheMeta(null)
                        .throttleRejected(true)
                        .executed(false)
                        .weightLimitWaitMillis(acquireWaitMillis)
                        .build();
            }
            weightLease = acquired;
        }
        long weightLimitWaitMillis = weightLease
                .map(ToolWeightedLimitService.WeightLease::waitMillis)
                .orElse(0L);

        PerToolCallBudgetStore.Decision perToolDecision = consumePerTool(toolName);
        if (perToolDecision == PerToolCallBudgetStore.Decision.EXCEEDED) {
            weightLease.ifPresent(ToolWeightedLimitService.WeightLease::release);
            String errorResult = toolCallBudgetExceeded(toolName);
            return ToolInvocationResult.builder()
                    .output(errorResult)
                    .success(false)
                    .durationMs(weightLimitWaitMillis)
                    .cacheMeta(null)
                    .executed(false)
                    .weightLimitWaitMillis(weightLimitWaitMillis)
                    .build();
        }
        boolean consumedPerTool = perToolDecision == PerToolCallBudgetStore.Decision.CONFIRMED;

        try {
        Map<String, Object> originalParams = params == null ? Map.of() : new LinkedHashMap<>(params);
        Map<String, Object> actualParams = params;
        SearchTools.PreparedSearchArguments preparedSearch = null;
        RacingCallException preparationFailure = null;
        long preparationDurationMs = 0;
        ToolResultCacheService.CachedToolCallResult cached;
        if ("searchWeb".equals(toolName)) {
            // 能力检查通过后再取实验参数及缓存结果。
            if (!AgentContext.isWebSearchEnabled()) {
                cached = withoutCache(executeDirect(toolName, params));
            } else {
                long preparationStarted = System.currentTimeMillis();
                try {
                    SearchTools.PreparedSearchArguments prepared = prepareSearchArguments(params);
                    preparedSearch = prepared;
                    preparationDurationMs = Math.max(0L, System.currentTimeMillis() - preparationStarted);
                    actualParams = prepared.parameters();
                    // searchWeb 的共享缓存策略为 NONE；参数与实验来源仍完整参与观测。
                    cached = executeCached(toolName, actualParams,
                            () -> executePreparedSearch(prepared));
                } catch (RacingCallException failure) {
                    preparationFailure = failure;
                    preparationDurationMs = Math.max(0L, System.currentTimeMillis() - preparationStarted);
                    String failureBody = writeJson(Map.of("ok", false, "tool", "searchWeb", "data", Map.of(),
                            "error", Map.of("code", failure.error().getCode(),
                                    "message", failure.error().getMessage(),
                                    "object_locator", failure.error().getObjectLocatorMap(),
                                    "details", failure.error().getDetailsMap())));
                    cached = withoutCache(ToolResultCacheService.ToolExecutionOutcome.builder()
                            .result(failureBody)
                            .success(false).durationMs(0).build());
                }
            }
        } else {
            cached = executeCached(toolName, params,
                    () -> executeDirect(toolName, params));
        }
        String result = nvl(cached.getResult());
        String observabilityResult = isBlank(cached.getObservabilityResult()) ? result : cached.getObservabilityResult();
        boolean success = cached.isSuccess();
        long durationMs = Math.max(0L, cached.getDurationMs()) + preparationDurationMs;
        ToolResultCacheService.CacheMeta cacheMeta = cached.getCacheMeta();
        // 记录观测 trace（参数、结果摘要、耗时、缓存命中信息）。
        // AgentRunObservabilityService 会把大输出拆到 Redis detail blob，snapshot 中只保留安全索引。
        Map<String, Object> observed;
        if ("searchWeb".equals(toolName)) {
            // 服务端单独组装观测对象，缓存及搜索请求使用各自参数。
            observed = new LinkedHashMap<>(originalParams);
            observed.put("requested_parameters", originalParams);
            observed.put("actual_parameters", preparedSearch == null ? Map.of() : preparedSearch.parameters());
            if (preparedSearch != null) observed.put("experiment", preparedSearch.experimentDetails());
            if (preparationFailure != null) {
                Map<String, Object> source = new LinkedHashMap<>(preparationFailure.error().getObjectLocatorMap());
                source.putAll(preparationFailure.error().getDetailsMap());
                observed.put("experiment", source);
                observed.put("preparation_error_code", preparationFailure.error().getCode());
            }
        } else {
            observed = new LinkedHashMap<>(actualParams == null ? Map.of() : actualParams);
        }
        observed.put("weightLimitWaitMillis", weightLimitWaitMillis);
        recordObservability(toolName, observed, originalParams, observabilityResult, durationMs, success, cacheMeta,
                cached.isObservabilityCompressed(), cached.getObservabilityRawRef(), true);

        // 按 toolName 分桶上报耗时指标
        getOrCreateToolCallTimer(nvl(toolName)).record(durationMs, TimeUnit.MILLISECONDS);

        debugLog("tool invoke response: runId={}, tool={}, success={}, durationMs={}, cache={}, resultPreview={}",
                AgentContext.getRunId(),
                nvl(toolName),
                success,
                durationMs,
                toolResultCacheService.toPayload(cacheMeta),
                preview(result));
        boolean executed = !isUnexecutedResult(result);
        if (consumedPerTool && !executed) {
            releasePerTool(toolName);
        }
        return ToolInvocationResult.builder()
                .output(result)
                .observabilityOutput(observabilityResult)
                .success(success)
                .durationMs(durationMs)
                .cacheMeta(cacheMeta)
                .executed(executed)
                .build();
        } finally {
            weightLease.ifPresent(ToolWeightedLimitService.WeightLease::release);
        }
    }

    private ToolResultCacheService.CachedToolCallResult executeCached(String toolName,
            Map<String, Object> params, Supplier<ToolResultCacheService.ToolExecutionOutcome> loader) {
        return toolResultCacheService.executeWithCache(toolName, params, resolveScope(), loader);
    }

    private ToolRouterPromptPreparation prompts() {
        if (promptPreparation == null) throw new ModelSendBlockedException(ModelSendBlocked.PROMPT_SOURCE_MISSING,
                "工具路由建议的正文读取组件不可用");
        return promptPreparation;
    }

    private SearchTools.PreparedSearchArguments prepareSearchArguments(Map<String, Object> raw) {
        Map<String, Object> params = raw == null ? Map.of() : raw;
        return searchTools.prepareArguments(
                str(params.get("query"), params.get("arg0")),
                str(params.get("scene"), params.get("arg1")),
                str(params.get("backend"), params.get("arg2")),
                str(params.get("strength"), params.get("arg3")),
                toBool(params.get("skipHotCache"), params.get("skip_hot_cache"), params.get("arg4")),
                toBool(params.get("skipRagPrefetch"), params.get("skip_rag_prefetch"), params.get("arg5")),
                str(params.get("timeRangeStart"), params.get("time_range_start"), params.get("arg6")),
                str(params.get("timeRangeEnd"), params.get("time_range_end"), params.get("arg7")),
                toIntWithDefault(5, params.get("maxResults"), params.get("max_results"), params.get("arg8")));
    }

    private ToolResultCacheService.ToolExecutionOutcome executePreparedSearch(SearchTools.PreparedSearchArguments prepared) {
        long started = System.currentTimeMillis();
        String output = searchTools.searchWebPrepared(prepared);
        return ToolResultCacheService.ToolExecutionOutcome.builder().result(output)
                .success(isToolSuccess(output)).durationMs(Math.max(0L, System.currentTimeMillis() - started)).build();
    }

    private static ToolResultCacheService.CachedToolCallResult withoutCache(ToolResultCacheService.ToolExecutionOutcome outcome) {
        return ToolResultCacheService.CachedToolCallResult.builder().result(outcome.getResult())
                .observabilityResult(outcome.getResult()).success(outcome.isSuccess())
                .durationMs(outcome.getDurationMs()).build();
    }

    /**
     * 将工具调用的缓存元数据转换为事件流上报用的轻量 payload。
     *
     * <p>事件流中只需要展示是否命中、缓存来源等关键字段，不需要完整 CacheMeta 对象。</p>
     *
     * @param invocationResult 工具调用结果（可为 null）
     * @return 适合写入事件 JSON 的 Map
     */
    public Map<String, Object> toEventCachePayload(ToolInvocationResult invocationResult) {
        return toolResultCacheService.toPayload(invocationResult == null ? null : invocationResult.getCacheMeta());
    }

    /**
     * 返回路由器支持的全部工具名集合。
     *
     * <p>集合内容由 {@link AgentToolRegistry#declaredToolNames()} 计算，代表平台的
     * 生产声明面，而不是当前 run 一定可用的工具列表。 capability gate 以注册表元数据
     * 为准；实际执行仍由 executeDirect 中的能力校验决定。</p>
     *
     * <p>语义注意：searchWeb 还要受 AgentContext.isWebSearchEnabled 控制；
     * getEtfAdj 还要受 adjFactorEnabled 控制。</p>
     *
     * @return 不可变的工具名集合
     */
    public Set<String> supportedTools() {
        return AgentToolRegistry.declaredToolNames();
    }

    /**
     * 获取或创建指定工具名的耗时 Timer。
     *
     * <p>使用 ConcurrentHashMap 的 computeIfAbsent 保证线程安全且每个 toolName 只注册一次。</p>
     */
    private Timer getOrCreateToolCallTimer(String toolName) {
        return toolCallTimers.computeIfAbsent(toolName, name ->
                Timer.builder("tool.call")
                        .tag("toolName", name)
                        .register(meterRegistry));
    }

    /**
     * 获取或创建权重限流拒绝计数器（D07）。
     *
     * <p>拒绝计数与 {@code tool.call} 执行计时分离：被拒绝的调用没有执行，不计时、
     * 不进成功累加器。tag 仅 toolName（注册表 25 名内）与 layer，基数有界。
     * 本计数器只覆盖权重层，layer 当前恒为 {@code weight_limit}；LC4j 前台
     * Semaphore 拒绝发生在进入本 Router 之前（ToolRouterToolExecutor 侧），其
     * 低基数观测由 LangchainToolConcurrencyThrottle 自带 per-node 计数
     * （timeoutCounts / waitMsTotal / waitCount，G7 冻结面）承担，不经本计数器。</p>
     */
    private Counter getOrCreateThrottleRejectionCounter(String toolName, String layer) {
        return throttleRejectionCounters.computeIfAbsent(toolName + "|" + layer, key ->
                Counter.builder("tool.call.throttle.rejected")
                        .tag("toolName", toolName)
                        .tag("layer", layer)
                        .register(meterRegistry));
    }

    /**
     * 真正执行工具调用的核心方法（不含缓存、观测、指标的装饰）。
     *
     * <p>由 {@link ToolResultCacheService#executeWithCache} 在缓存未命中时回调。</p>
     *
     * <h4>责任</h4>
     * <ul>
     *   <li>能力开关校验（如 webSearch 未开启时返回 CAPABILITY_DISABLED）。</li>
     *   <li>参数别名兼容：将 LLM 可能输出的不同键名（tsCode / ts_code / code / arg0 等）
     *       统一映射到工具实现的标准入参。</li>
     *   <li>switch 路由到具体工具实现。</li>
     *   <li>异常包装：任何工具内部抛出的异常都包装为标准失败 JSON。</li>
     *   <li>计算实际执行耗时（不含缓存开销）。</li>
     * </ul>
     *
     * @param toolName 工具名
     * @param params   原始参数 Map
     * @return 工具执行结果（含结果文本、耗时、成功标志）
     */
    private String invokeExecutePython(Map<String, Object> params) {
        /*
         * executePython 是最容易把上游数据、模型生成代码和沙箱执行耦合在一起的工具。
         * 260623-harness-optimization-02: dataset_ids / manifest_ids 是两个独立编号空间，
         * 这里先分别收集，再交给 PythonSandboxTools 的 5 形参 overload。
         * 源码正则预检已删除：脚本不再按文本规则拦截，直接进沙箱执行。
         * 空编号能否执行取决于工具取得的工作区身份，由 PythonSandboxTools 自己判断。
         */
        String code = str(params.get("code"), params.get("arg0"));
        String datasetIds = collectExecutePythonDatasetIds(params);
        String manifestIds = collectExecutePythonManifestIds(params);
        return pythonSandboxTools.executePython(
                code,
                datasetIds,
                manifestIds,
                str(params.get("libraries"), params.get("arg3")),
                toNullableInt(params.get("timeout_seconds"), params.get("timeoutSeconds"), params.get("arg4"))
        );
    }

    /**
     * queryDataset 的参数归集：sql / dataset_ids / product_tier 三个参数，
     * 别名兼容（argN 与驼峰）与 executePython 保持同一层处理。
     */
    private String invokeQueryDataset(Map<String, Object> params) {
        return datasetQueryTools.queryDataset(
                str(params.get("sql"), params.get("arg0")),
                str(params.get("dataset_ids"), params.get("datasetIds"), params.get("arg1")),
                str(params.get("product_tier"), params.get("productTier"), params.get("arg2"))
        );
    }

    /**
     * queryMarketDb 的参数归集：sql / product_tier 两个参数，别名兼容同上。
     */
    private String invokeQueryMarketDb(Map<String, Object> params) {
        return marketDbQueryTools.queryMarketDb(
                str(params.get("sql"), params.get("arg0")),
                str(params.get("product_tier"), params.get("productTier"), params.get("arg1"))
        );
    }

    private boolean isAdjFactorEnabled() {
        if (localConfigLoader != null) {
            Boolean local = localConfigLoader.current()
                    .map(AgentLlmProperties::getRuntime)
                    .map(AgentLlmProperties.Runtime::getExecution)
                    .map(AgentLlmProperties.Execution::getAdjFactorEnabled)
                    .orElse(null);
            if (local != null) {
                return local;
            }
        }
        if (llmProperties.getRuntime() != null && llmProperties.getRuntime().getExecution() != null) {
            Boolean enabled = llmProperties.getRuntime().getExecution().getAdjFactorEnabled();
            if (enabled != null) {
                return enabled;
            }
        }
        return false;
    }

    /**
     * 工具调用入口的权限二次校验。返回 null 表示放行；返回非空字符串是标准错误信封 JSON。
     *
     * <p>读取当前运行 ext 与根运行 ext 都使用严格解析：当前运行查不到、ext 解析失败、
     * 根运行查不到、{@code form_experiment} 结构不可识别时失败关闭，返回可重试的
     * {@code TOOL_PERMISSION_CHECK_UNAVAILABLE}。校验项顺序固定：</p>
     * <ol>
     *   <li>工具需 {@code SKILL_WORKSPACE} 能力开关且锁定形态不是技能形态 → 拒绝；</li>
     *   <li>锁定形态是技能形态且工具不在白名单 → 拒绝；</li>
     *   <li>当前运行 ext 有 {@code allowed_tools} 键且名单不含该工具 → 拒绝；</li>
     *   <li>当前运行 ext 没有 {@code allowed_tools} 键，只有旧形态（含历史运行）可以跳过第 3 项，
     *       技能形态缺名单属于异常状态直接拒绝。</li>
     * </ol>
     */
    private String permissionCheckError(String toolName) {
        String name = nvl(toolName);
        String runId = AgentContext.getRunId();
        if (agentRunMapper == null || runId == null || runId.isBlank()) {
            debugLog("tool permission check unavailable: missing mapper or runId, tool={}", name);
            return permissionCheckUnavailable(name);
        }
        Map<String, Object> runExt;
        Map<String, Object> rootExt;
        String lockedMode;
        try {
            AgentRun run = agentRunMapper.findById(runId);
            if (run == null) {
                debugLog("tool permission check unavailable: run not found, runId={}, tool={}", runId, name);
                return permissionCheckUnavailable(name);
            }
            runExt = RunCapabilitySnapshot.parseExtStrict(run.getExt(), objectMapper);
            String rootRunId = RootFormLock.resolveRootRunId(
                    RootFormLock.parseExtNode(objectMapper, run.getExt()), runId);
            if (rootRunId.equals(runId)) {
                rootExt = runExt;
            } else {
                AgentRun rootRun = agentRunMapper.findById(rootRunId);
                if (rootRun == null) {
                    debugLog("tool permission check unavailable: root run not found, rootRunId={}, tool={}",
                            rootRunId, name);
                    return permissionCheckUnavailable(name);
                }
                rootExt = RunCapabilitySnapshot.parseExtStrict(rootRun.getExt(), objectMapper);
            }
            lockedMode = RootFormLock.lockedModeStrict(rootExt);
        } catch (RuntimeException failure) {
            debugLog("tool permission check unavailable: runId={}, tool={}, error={}",
                    runId, name, failure.getMessage());
            return permissionCheckUnavailable(name);
        }
        boolean skillMode = FormArchitecture.MODE_SKILL_ON_DEMAND.equals(lockedMode);
        boolean skillWorkspaceTool = AgentToolRegistry.find(toolName)
                .map(declaration -> declaration.capabilityGate() == AgentToolRegistry.CapabilityGate.SKILL_WORKSPACE)
                .orElse(false);
        // 1. 技能形态文件工具只能在锁定为技能形态的运行里调用（历史运行无 allowed_tools 同样拒绝）。
        if (skillWorkspaceTool && !skillMode) {
            return permissionDenied(name);
        }
        // 2. 技能形态下只允许白名单内的工具。
        if (skillMode && !FormToolPolicy.SKILL_TOOL_WHITELIST.contains(toolName)) {
            return permissionDenied(name);
        }
        // 3. 当前运行 ext 有 allowed_tools 键时按名单判断（只看名单，不看预算）。
        if (RunCapabilitySnapshot.hasAllowedTools(runExt)) {
            if (!RunCapabilitySnapshot.allowedTools(runExt).contains(toolName)) {
                return permissionDenied(name);
            }
            return null;
        }
        // 4. 当前运行 ext 缺少 allowed_tools 键：技能形态属于异常状态直接拒绝；旧形态跳过第 3 项。
        if (skillMode) {
            return permissionDenied(name);
        }
        return null;
    }

    private String permissionDenied(String toolName) {
        return writeJson(Map.of(
                "ok", false,
                "tool", nvl(toolName),
                "data", Map.of(),
                "error", Map.of(
                        "code", UserCapabilities.TOOL_PERMISSION_DENIED,
                        "message", "当前运行不允许调用工具 " + nvl(toolName),
                        "details", Map.of(),
                        "category", ToolFailureCategory.UNSUPPORTED.name()
                )
        ));
    }

    private String permissionCheckUnavailable(String toolName) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("retryable", true);
        return writeJson(Map.of(
                "ok", false,
                "tool", nvl(toolName),
                "data", Map.of(),
                "error", Map.of(
                        "code", UserCapabilities.TOOL_PERMISSION_CHECK_UNAVAILABLE,
                        "message", "当前运行权限信息暂时读取失败，请稍后重试",
                        "details", details,
                        "category", ToolFailureCategory.UPSTREAM_OR_SYSTEM.name()
                )
        ));
    }

    private ToolResultCacheService.ToolExecutionOutcome executeDirect(String toolName, Map<String, Object> params) {
        /*
         * executeDirect 是「去掉装饰层后的真实工具路由」：
         * invokeWithMeta 已经处理预算、压测、限流、缓存和观测；
         * 到这里以后只做能力校验、参数标准化、调用具体工具实现。
         *
         * 参数标准化集中在这一层，可以减少每个具体工具对 LLM 参数风格的感知，
         * 也方便后续新增别名时只改一个地方。
         */
        long startedAt = System.currentTimeMillis();
        PerToolCallBudgetStore.Decision perToolDecision = consumePerTool(toolName);
        if (perToolDecision == PerToolCallBudgetStore.Decision.EXCEEDED) {
            return ToolResultCacheService.ToolExecutionOutcome.builder()
                    .result(toolCallBudgetExceeded(toolName))
                    .durationMs(0)
                    .success(false)
                    .build();
        }
        boolean consumedPerTool = perToolDecision == PerToolCallBudgetStore.Decision.CONFIRMED;
        String result;
        try {
            // 能力校验：searchWeb 必须显式开启 webSearch 能力，否则返回不可用响应
            if ("searchWeb".equals(toolName) && !AgentContext.isWebSearchEnabled()) {
                // webSearch 是按 run 配置开放的能力，不是全局默认工具。
                // 能力关闭时工具没有执行；invokeWithMeta 组装结果时会把 executed 标为 false。
                result = writeJson(Map.of(
                        "ok", false,
                        "tool", "searchWeb",
                        "data", Map.of(),
                        "error", Map.of(
                                "code", "CAPABILITY_DISABLED",
                                "message", "webSearch is disabled for this run",
                                "details", Map.of(),
                                "category", ToolFailureCategory.UNSUPPORTED.name()
                        )
                ));
                return unexecutedDirectOutcome(toolName, result, startedAt, consumedPerTool);
            }
            // 能力校验：知识库检索工具必须同时满足「智能检索已开启」且「至少选中一个知识库来源」，
            // 否则模型强行调用时直接拒绝，不访问外部资讯服务。
            if (("ragSearch".equals(toolName) || "loadDocument".equals(toolName))
                    && (!AgentContext.isSmartRetrievalEnabled()
                    || AgentContext.getRetrievalSources().isEmpty())) {
                result = writeJson(Map.of(
                        "ok", false,
                        "tool", toolName,
                        "data", Map.of(),
                        "error", Map.of(
                                "code", "CAPABILITY_DISABLED",
                                "message", "smartRetrieval is disabled for this run or no retrieval sources are selected",
                                "details", Map.of(),
                                "category", ToolFailureCategory.UNSUPPORTED.name()
                        )
                ));
                return unexecutedDirectOutcome(toolName, result, startedAt, consumedPerTool);
            }
            // 统一入口负责兼容参数别名（ts_code/code 等），工具实现层只接收标准参数。
            result = switch (toolName) {
                case "getStockInfo" -> marketDataTools.getStockInfo(
                        str(params.get("tsCode"), params.get("ts_code"), params.get("code"), params.get("stock_code"), params.get("arg0"))
                );
                case "getStockDaily" -> marketDataTools.getStockDaily(
                        str(params.get("tsCode"), params.get("ts_code"), params.get("code"), params.get("stock_code"), params.get("arg0")),
                        dateStr(params.get("startDateStr"), params.get("startDate"), params.get("start_date"), params.get("arg1")),
                        dateStr(params.get("endDateStr"), params.get("endDate"), params.get("end_date"), params.get("arg2")),
                        str(params.get("includeColumns"), params.get("include_columns"), params.get("arg3"))
                );
                case "getStockSwIndustryInfo" -> marketDataTools.getStockSwIndustryInfo(
                        str(params.get("tsCode"), params.get("ts_code"), params.get("code"), params.get("stock_code"), params.get("arg0"))
                );
                case "searchStock" -> marketDataTools.searchStock(
                        str(params.get("keyword"), params.get("query"), params.get("arg0"))
                );
                case "searchFund" -> marketDataTools.searchFund(
                        str(params.get("keyword"), params.get("query"), params.get("arg0"))
                );
                case "getIndexInfo" -> marketDataTools.getIndexInfo(
                        str(params.get("tsCode"), params.get("ts_code"), params.get("code"), params.get("index_code"), params.get("arg0"))
                );
                case "getIndexDaily" -> marketDataTools.getIndexDaily(
                        str(params.get("tsCode"), params.get("ts_code"), params.get("code"), params.get("index_code"), params.get("arg0")),
                        dateStr(params.get("startDateStr"), params.get("startDate"), params.get("start_date"), params.get("arg1")),
                        dateStr(params.get("endDateStr"), params.get("endDate"), params.get("end_date"), params.get("arg2")),
                        str(params.get("includeColumns"), params.get("include_columns"), params.get("arg3"))
                );
                case "searchIndex" -> AdvancedSearchRequest.isAdvancedMap(params)
                        ? marketDataTools.searchIndexAdvanced(params)
                        : marketDataTools.searchIndex(
                        str(params.get("keyword"), params.get("query"), params.get("arg0")),
                        null,
                        null
                );
                case "searchAssetInfo" -> AdvancedSearchRequest.isAdvancedMap(params)
                        ? marketDataTools.searchAssetInfoAdvanced(params)
                        : marketDataTools.searchAssetInfo(
                        str(params.get("query"), params.get("keyword"), params.get("arg0")),
                        str(params.get("assetTypes"), params.get("asset_types"), params.get("arg1")),
                        str(params.get("marketScope"), params.get("market_scope"), params.get("arg2"), "domestic"),
                        null,
                        null
                );
                case "getTradingDaysSummary" -> marketDataTools.getTradingDaysSummary(
                        dateStr(params.get("startDate"), params.get("start_date"), params.get("startDateStr"), params.get("arg0")),
                        dateStr(params.get("endDate"), params.get("end_date"), params.get("endDateStr"), params.get("arg1")),
                        str(params.get("exchange"), params.get("arg2"), "SSE")
                );
                case "isTradingDay" -> marketDataTools.isTradingDay(
                        dateStr(params.get("date"), params.get("dates"), params.get("tradeDate"), params.get("tradeDates"),
                                params.get("trade_date"), params.get("trade_dates"), params.get("arg0")),
                        str(params.get("exchange"), params.get("arg1"), "SSE")
                );
                case "getExchangeAssetDaily" -> AdvancedSearchRequest.isAdvancedMap(params)
                        ? marketDataTools.getExchangeAssetDailyAdvanced(
                        params,
                        str(params.get("assetType"), params.get("asset_type"), params.get("arg1")),
                        dateStr(params.get("startDate"), params.get("startDateStr"), params.get("start_date"), params.get("arg2")),
                        dateStr(params.get("endDate"), params.get("endDateStr"), params.get("end_date"), params.get("arg3")),
                        str(params.get("priceMode"), params.get("price_mode"), params.get("arg4"), "raw_ohlc")
                        )
                        : marketDataTools.getExchangeAssetDaily(
                        str(params.get("tsCode"), params.get("ts_code"), params.get("code"), params.get("arg0")),
                        str(params.get("assetType"), params.get("asset_type"), params.get("arg1")),
                        dateStr(params.get("startDate"), params.get("startDateStr"), params.get("start_date"), params.get("arg2")),
                        dateStr(params.get("endDate"), params.get("endDateStr"), params.get("end_date"), params.get("arg3")),
                        str(params.get("priceMode"), params.get("price_mode"), params.get("arg4"), "raw_ohlc"),
                        null,
                        null
                );
                case "getOffExchangeAssetDaily" -> marketDataTools.getOffExchangeAssetDaily(
                        str(params.get("tsCode"), params.get("ts_code"), params.get("code"), params.get("arg0")),
                        dateStr(params.get("startDate"), params.get("startDateStr"), params.get("start_date"), params.get("arg1")),
                        dateStr(params.get("endDate"), params.get("endDateStr"), params.get("end_date"), params.get("arg2")),
                        str(params.get("includeDataset"), params.get("include_dataset"), params.get("arg3"))
                );
                case "getSpecialAssetDaily" -> marketDataTools.getSpecialAssetDaily(
                        str(params.get("tsCode"), params.get("ts_code"), params.get("code"), params.get("arg0")),
                        str(params.get("assetType"), params.get("asset_type"), params.get("arg1")),
                        dateStr(params.get("startDate"), params.get("startDateStr"), params.get("start_date"), params.get("arg2")),
                        dateStr(params.get("endDate"), params.get("endDateStr"), params.get("end_date"), params.get("arg3"))
                );
                case "getEtfAdj" -> {
                    if (!isAdjFactorEnabled()) {
                        // ETF 复权因子关闭时返回 CAPABILITY_DISABLED；工具没有执行，
                        // invokeWithMeta 组装结果时会把 executed 标为 false。
                        yield writeJson(Map.of(
                                "ok", false,
                                "tool", "getEtfAdj",
                                "data", Map.of(),
                                "error", Map.of(
                                        "code", "CAPABILITY_DISABLED",
                                        "message", "ETF adj factor is disabled (adjFactorEnabled=false)",
                                        "details", Map.of("adjFactorEnabled", false),
                                        "category", ToolFailureCategory.UNSUPPORTED.name()
                                )
                        ));
                    }
                    yield marketDataTools.getEtfAdj(
                            str(params.get("tsCode"), params.get("ts_code"), params.get("code"), params.get("arg0")),
                            dateStr(params.get("startDate"), params.get("startDateStr"), params.get("start_date"), params.get("arg1")),
                            dateStr(params.get("endDate"), params.get("endDateStr"), params.get("end_date"), params.get("arg2"))
                    );
                }
                case "getListedAssetShareSize" -> marketDataTools.getListedAssetShareSize(
                        str(params.get("tsCode"), params.get("ts_code"), params.get("code"), params.get("arg0")),
                        dateStr(params.get("startDate"), params.get("startDateStr"), params.get("start_date"), params.get("arg1")),
                        dateStr(params.get("endDate"), params.get("endDateStr"), params.get("end_date"), params.get("arg2")),
                        str(params.get("exchange"), params.get("arg3"))
                );
                case "getFinancialReport" -> marketDataTools.getFinancialReport(
                        str(params.get("tsCode"), params.get("ts_code"), params.get("code"), params.get("ts code"), params.get("arg0")),
                        str(params.get("reportType"), params.get("report_type"), params.get("type"), params.get("report type"), params.get("arg1")),
                        dateStr(params.get("startPeriod"), params.get("start_period"), params.get("start"), params.get("arg2")),
                        dateStr(params.get("endPeriod"), params.get("end_period"), params.get("end"), params.get("arg3"))
                );
                case "ragSearch" -> ragTools.ragSearch(
                        str(params.get("queryText"), params.get("query_text"), params.get("query"), params.get("arg0")),
                        str(params.get("docType"), params.get("doc_type"), params.get("arg1")),
                        str(params.get("tsCode"), params.get("ts_code"), params.get("arg2")),
                        str(params.get("indName"), params.get("ind_name"), params.get("arg3")),
                        toIntWithDefault(5, params.get("topK"), params.get("top_k"), params.get("arg4"))
                );
                case "loadDocument" -> ragTools.loadDocument(
                        str(params.get("ossUrl"), params.get("oss_url"), params.get("url"), params.get("arg0"))
                );
                case "searchWeb" -> searchTools.searchWeb(
                        str(params.get("query"), params.get("arg0")),
                        str(params.get("scene"), params.get("arg1")),
                        str(params.get("backend"), params.get("arg2")),
                        str(params.get("strength"), params.get("arg3")),
                        toBool(params.get("skipHotCache"), params.get("skip_hot_cache"), params.get("arg4")),
                        toBool(params.get("skipRagPrefetch"), params.get("skip_rag_prefetch"), params.get("arg5")),
                        str(params.get("timeRangeStart"), params.get("time_range_start"), params.get("arg6")),
                        str(params.get("timeRangeEnd"), params.get("time_range_end"), params.get("arg7")),
                        toIntWithDefault(5, params.get("maxResults"), params.get("max_results"), params.get("arg8"))
                );
                case "getUsMarketNews" -> searchTools.getUsMarketNews(
                        str(params.get("tickers"), params.get("arg0")),
                        str(params.get("tags"), params.get("arg1")),
                        dateStr(params.get("startDate"), params.get("start_date"), params.get("arg2")),
                        dateStr(params.get("endDate"), params.get("end_date"), params.get("arg3")),
                        toIntOrNull(params.get("limit"), params.get("arg4"))
                );
                case "resolveFinanceMethods" -> financeMethodTools.resolveFinanceMethods(
                        str(params.get("query"), params.get("arg0")),
                        str(params.get("context"), params.get("arg1"))
                );
                case "executePython" -> invokeExecutePython(params);
                case "queryDataset" -> invokeQueryDataset(params);
                case "queryMarketDb" -> invokeQueryMarketDb(params);
                case "loadToolGuide" -> loadToolGuideTool.loadToolGuide(
                        str(params.get("topic"), params.get("arg0"))
                );
                case "listMyData" -> listMyDataTool.listMyData(
                        str(params.get("query_type"), params.get("arg0")),
                        str(params.get("from_ts_code"), params.get("arg1")),
                        str(params.get("grep"), params.get("arg2")),
                        toIntOrNull(params.get("file_offset"), params.get("arg3")),
                        toIntOrNull(params.get("file_limit"), params.get("arg4")),
                        toIntOrNull(params.get("offset"), params.get("arg5")),
                        toIntOrNull(params.get("limit"), params.get("arg6")),
                        str(params.get("related_dataset_ids"), params.get("arg7"))
                );
                case "promoteDatasetToPlatform" -> promoteDatasetTool == null
                        ? promoteUnavailable(toolName)
                        : promoteDatasetTool.promoteDatasetToPlatform(
                                str(params.get("dataset_id"), params.get("datasetId"),
                                        params.get("dataset_number"), params.get("datasetNumber"),
                                        params.get("arg0")),
                                str(params.get("name"), params.get("arg1")),
                                str(params.get("description"), params.get("arg2"))
                );
                case "exportMarketHistory" -> marketHistoryExportTools == null
                        ? optionalToolUnavailable(toolName)
                        : marketHistoryExportTools.exportMarketHistory(
                                toIntOrNull(params.get("start_year"), params.get("startYear"),
                                        params.get("arg0")),
                                toIntOrNull(params.get("end_year"), params.get("endYear"),
                                        params.get("arg1")),
                                str(params.get("kinds"), params.get("arg2")),
                                toBoolOrNull(params.get("include_delisted"),
                                        params.get("includeDelisted"), params.get("arg3"))
                );
                case "getPortfolioSiloSnapshot" -> portfolioSiloSnapshotTools == null
                        ? optionalToolUnavailable(toolName)
                        : portfolioSiloSnapshotTools.getPortfolioSiloSnapshot(
                                str(params.get("portfolioId"), params.get("portfolio_id"), params.get("arg0")),
                                str(params.get("silo"), params.get("arg1")),
                                str(params.get("as_of_date"), params.get("asOfDate"),
                                        params.get("date"), params.get("arg2"))
                );
                case "rereadToolResult" -> rereadToolHandler.reread(
                        str(params.get("rawRef"), params.get("raw_ref"), params.get("arg0")),
                        str(params.get("keyword"), params.get("arg1")),
                        toIntOrNull(params.get("offset"), params.get("arg2")),
                        toIntOrNull(params.get("limit"), params.get("arg3"))
                );
                case "listFiles" -> invokeListFiles(params);
                case "readFile" -> invokeReadFile(params);
                case "writeFile" -> invokeWriteFile(params);
                case "editFile" -> invokeEditFile(params);
                case "deleteFile" -> invokeDeleteFile(params);
                case "grepFiles" -> invokeGrepFiles(params);
                case "queryBusinessData" -> invokeQueryBusinessData(params);
                default -> unsupported(toolName);
            };
        } catch (ToolJobInjectedInterruption interruption) {
            // 一次性故障演练要求当前 worker 直接退出，不能被统一异常协议改写成工具失败 JSON。
            throw interruption;
        } catch (ExternalToolJobPendingException pending) {
            // pending 是跨层控制信号，不是可缓存的工具失败结果。
            // PythonSandboxTools 在抛出前已经把后台任务、reservation 与 WAITING_TOOL_JOB handoff
            // 持久化；这里必须原样重抛，使 LangChain executor 能构造 suspended result 并让旧 worker
            // 退出。若落入下面的通用 Exception 分支，信号会被改写成 JSON，旧执行链将错误地继续。
            //
            // 此处分层的完整因果链如下：
            // 1. PythonSandboxTools 已经取得 operationId，并在 createTask 前抢占 PREPARING anchor；
            // 2. Sandbox 接受后台任务后，anchor 记录 taskId、estimate 与 reservation；
            // 3. fast-path 未得到终态时，单条 CAS 同时写 PENDING anchor 与 WAITING_TOOL_JOB；
            // 4. 只有上述 CAS 成功，工具层才构造这个 pending 异常；
            // 5. 当前 router 原样透传，禁止生成 ToolExecutionOutcome；
            // 6. 上层 todo executor 捕获稳定身份并返回 suspended workflow result；
            // 7. pipeline 保存 plan、completedTodos、dataset snapshot 与工具预算检查点；
            // 8. scheduler 的 Runnable finally 最终归还 Agent worker；
            // 9. terminal webhook/reconciler 后续独立接管结果并创建恢复租约；
            // 10. resume launcher 重新经过同一个有界 scheduler 获取新 worker。
            //
            // 因此这里还刻意不做四件事：
            // - 不记录普通失败指标，pending 并未失败；
            // - 不写工具结果缓存，当前没有 terminal result；
            // - 不清理 anchor，清理权属于带 token/version 的恢复消费者；
            // - 不释放 Sandbox reservation，它会在 finalizer 确认终态后准确释放。
            // 任一“方便的统一异常处理”都会破坏上述 durable handoff 顺序。
            throw pending;
        } catch (WaitGroupMemberPendingException pending) {
            // 新调度器版本的等待成员：沙箱任务已经建好，只是这次调用不再等它。
            // 事实由派发器写进成员行（成员行在派发之前就已经落库），终态结果由接收方按派发证明写入。
            // 与上面的 pending 一样，这里也不能把信号改写成工具失败 JSON，否则当前分段会继续跑模型，
            // 而库里已经有了一条「这个成员在执行中」的记录。
            throw pending;
        } catch (Exception e) {
            // 批量行情工具在工作线程里读取政策片段，CompletableFuture.join() 会把阻止发送的异常
            // 包成 CompletionException；必须先按原因链识别并原样上抛，不能改写成普通工具失败 JSON。
            ModelSendBlocks.rethrowIfBlocked(e);
            // 普通工具异常转换为标准失败 JSON，避免对 LLM 暴露 Java 异常信息
            // 具体堆栈仍在服务日志中，模型只拿到可解释的 error.message。
            debugLog("tool invoke exception: runId={}, tool={}, error={}",
                    AgentContext.getRunId(), nvl(toolName), nvl(e.getMessage()));
            result = invocationError(toolName, e.getMessage());
        }
        if (consumedPerTool && isUnexecutedResult(result)) {
            releasePerTool(toolName);
        }
        return ToolResultCacheService.ToolExecutionOutcome.builder()
                .result(result)
                .durationMs(Math.max(0L, System.currentTimeMillis() - startedAt))
                .success(isToolSuccess(result))
                .build();
    }

    private String invokeListFiles(Map<String, Object> params) {
        if (sandboxFileTools == null) {
            return workspaceToolsUnavailable("listFiles");
        }
        return sandboxFileTools.listFiles(
                str(params.get("path"), params.get("arg0")),
                str(params.get("pattern"), params.get("glob"), params.get("arg1")),
                toBoolOrNull(params.get("recursive"), params.get("arg2")),
                toIntOrNull(params.get("max_entries"), params.get("maxEntries"), params.get("arg3")),
                str(params.get("root")),
                str(params.get("input_root"), params.get("inputRoot"))
        );
    }

    private String invokeReadFile(Map<String, Object> params) {
        if (sandboxFileTools == null) {
            return workspaceToolsUnavailable("readFile");
        }
        return sandboxFileTools.readFile(
                str(params.get("path"), params.get("arg0")),
                toIntOrNull(params.get("offset"), params.get("start_line"), params.get("startLine"), params.get("arg1")),
                toIntOrNull(params.get("byte_offset"), params.get("byteOffset"), params.get("arg2")),
                toIntOrNull(params.get("limit"), params.get("max_lines"), params.get("maxLines"), params.get("arg3")),
                str(params.get("root")),
                str(params.get("input_root"), params.get("inputRoot"))
        );
    }

    private String invokeWriteFile(Map<String, Object> params) {
        if (sandboxFileTools == null) {
            return workspaceToolsUnavailable("writeFile");
        }
        return sandboxFileTools.writeFile(
                str(params.get("path"), params.get("arg0")),
                rawStr(params.get("content"), params.get("text"), params.get("arg1")),
                str(params.get("root")),
                str(params.get("input_root"), params.get("inputRoot"))
        );
    }

    private String invokeEditFile(Map<String, Object> params) {
        if (sandboxFileTools == null) {
            return workspaceToolsUnavailable("editFile");
        }
        return sandboxFileTools.editFile(
                str(params.get("path"), params.get("arg0")),
                rawStr(params.get("old_text"), params.get("oldText"), params.get("arg1")),
                rawStr(params.get("new_text"), params.get("newText"), params.get("arg2")),
                toIntOrNull(params.get("expected_replacements"), params.get("expectedReplacements"), params.get("arg3")),
                str(params.get("root")),
                str(params.get("input_root"), params.get("inputRoot"))
        );
    }

    private String invokeDeleteFile(Map<String, Object> params) {
        if (sandboxFileTools == null) {
            return workspaceToolsUnavailable("deleteFile");
        }
        return sandboxFileTools.deleteFile(
                str(params.get("path"), params.get("arg0")),
                str(params.get("root")),
                str(params.get("input_root"), params.get("inputRoot"))
        );
    }

    private String invokeGrepFiles(Map<String, Object> params) {
        if (sandboxFileTools == null) {
            return workspaceToolsUnavailable("grepFiles");
        }
        return sandboxFileTools.grepFiles(
                str(params.get("path"), params.get("arg0")),
                str(params.get("query"), params.get("pattern"), params.get("text"), params.get("arg1")),
                toBoolOrNull(params.get("regex"), params.get("arg2")),
                toBoolOrNull(params.get("case_sensitive"), params.get("caseSensitive"), params.get("arg3")),
                toIntOrNull(params.get("max_matches"), params.get("maxMatches"), params.get("arg4")),
                str(params.get("root")),
                str(params.get("input_root"), params.get("inputRoot"))
        );
    }

    private String invokeQueryBusinessData(Map<String, Object> params) {
        if (businessDataEntryTool == null) {
            return workspaceToolsUnavailable("queryBusinessData");
        }
        // 次级配额按原工具名扣减/释放，入口从该分支接收发放器：
        // 权限校验通过后、业务执行前扣减；写文件/整形未执行错误返回前释放。
        return businessDataEntryTool.execute(params, new BusinessDataEntryTool.SecondaryQuota() {
            @Override
            public PerToolCallBudgetStore.Decision consume(String rootRunId, int turnGeneration,
                                                           String originalTool, String operationId, int limit) {
                if (perToolCallBudgetStore == null) {
                    return PerToolCallBudgetStore.Decision.ALREADY_COUNTED;
                }
                return perToolCallBudgetStore.tryConsume(
                        rootRunId, turnGeneration, originalTool, operationId, limit);
            }

            @Override
            public void release(String rootRunId, int turnGeneration, String originalTool, String operationId) {
                if (perToolCallBudgetStore == null) {
                    return;
                }
                perToolCallBudgetStore.release(rootRunId, turnGeneration, originalTool, operationId);
            }
        });
    }

    /**
     * 文件工具实现未装配时的稳定不可用应答：错误码 WORKSPACE_ACQUIRE_UNAVAILABLE，
     * details.retryable=true，可重试。
     */
    private String workspaceToolsUnavailable(String toolName) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("retryable", true);
        return writeJson(Map.of(
                "ok", false,
                "tool", nvl(toolName),
                "data", Map.of(),
                "error", Map.of(
                        "code", "WORKSPACE_ACQUIRE_UNAVAILABLE",
                        "message", "文件工具暂时不可用，请稍后重试",
                        "details", details,
                        "category", ToolFailureCategory.UPSTREAM_OR_SYSTEM.name()
                )
        ));
    }

    /** 取第一个非 null 候选值的原始字符串（不做 trim，供文件内容与待替换文本使用）。 */
    private String rawStr(Object... candidates) {
        for (Object candidate : candidates) {
            if (candidate != null) {
                return String.valueOf(candidate);
            }
        }
        return "";
    }

    private ToolResultCacheService.ToolExecutionOutcome unexecutedDirectOutcome(
            String toolName, String result, long startedAt, boolean consumedPerTool) {
        if (consumedPerTool) {
            releasePerTool(toolName);
        }
        return ToolResultCacheService.ToolExecutionOutcome.builder()
                .result(result)
                .durationMs(Math.max(0L, System.currentTimeMillis() - startedAt))
                .success(false)
                .build();
    }

    /**
     * promoteDatasetToPlatform 的稳定不可用应答：PromoteDatasetTool Bean 不在时使用，
     * 错误码为 TOOL_UNAVAILABLE，不空指针、不落 UNSUPPORTED_TOOL。
     */
    private String promoteUnavailable(String toolName) {
        return writeJson(Map.of(
                "ok", false,
                "tool", nvl(toolName),
                "data", Map.of(),
                "error", Map.of(
                        "code", "TOOL_UNAVAILABLE",
                        "message", "promoteDatasetToPlatform is unavailable in this runtime",
                        "details", Map.of())));
    }

    private String optionalToolUnavailable(String toolName) {
        return writeJson(Map.of(
                "ok", false,
                "tool", nvl(toolName),
                "data", Map.of(),
                "error", Map.of(
                        "code", "TOOL_UNAVAILABLE",
                        "message", nvl(toolName) + " is unavailable in this runtime",
                        "details", Map.of())));
    }

    /**
     * 从多个候选值中取第一个非空白字符串。
     *
     * <p>用于参数别名兼容：例如 LLM 可能传入 tsCode、ts_code、code、arg0 任意之一，
     * 调用 {@code str(params.get("tsCode"), params.get("ts_code"), ...)} 即可取第一个有效值。</p>
     */
    private String str(Object... candidates) {
        for (Object c : candidates) {
            if (c == null) {
                continue;
            }
            String s = String.valueOf(c).trim();
            if (!s.isEmpty()) {
                return s;
            }
        }
        return "";
    }

    /**
     * 收集 executePython 的 datasetIds 参数（兼容多种命名风格）。
     *
     * <p>LLM 在不同 prompt 风格下可能输出：dataset_ids（数组）、datasetIds（驼峰）、
     * datasets、dataset_refs、单个 dataset_id 等多种写法，此处统一收集去重后
     * 用逗号拼接为字符串传给沙箱工具。</p>
     */
    private String collectExecutePythonDatasetIds(Map<String, Object> params) {
        LinkedHashSet<String> datasetIds = new LinkedHashSet<>();
        addDatasetIds(datasetIds,
                params.get("dataset_ids"),
                params.get("datasetIds"),
                params.get("datasets"),
                params.get("dataset_refs"),
                params.get("datasetRefs"),
                params.get("arg2"),
                params.get("dataset_id"),
                params.get("datasetId"),
                params.get("arg1")
        );
        return String.join(",", datasetIds);
    }

    /**
     * 260623-harness-optimization-02: 收集 executePython 的 manifestIds 参数（兼容多种命名风格）。
     *
     * <p>与 {@link #collectExecutePythonDatasetIds} 形态一致，但走 manifest 命名空间：
     * manifest_ids / manifestIds / manifests / manifest_refs / manifestRefs。
     * 拼接为逗号分隔字符串供 {@code PythonSandboxTools.executePython} 5 形参 overload 使用。</p>
     *
     * <p><b>非对称契约（）</b>：legacy 位置参数
     * {@code arg1} <b>不</b>进 manifest 命名空间 — 历史上 dataset / manifest 共用
     * {@code arg1} 时存在「同一 {@code arg1=1} 同时进 dataset_ids 和 manifest_ids」的
     * 歧义。修正后：
     * <ul>
     *   <li>{@code arg1} 只进 {@link #collectExecutePythonDatasetIds}（向后兼容老 prompt 风格）</li>
     *   <li>manifest_ids 只能由显式命名 key（{@code manifest_ids} / {@code manifestIds} /
     *       {@code manifests} / {@code manifest_refs} / {@code manifestRefs}）触发</li>
     * </ul>
     * 这样 {@code arg1=1} 不会意外 leak 到 manifest_ids 空间，避免模型把 dataset 编号
     * 错填成 manifest 编号。
     */
    private String collectExecutePythonManifestIds(Map<String, Object> params) {
        LinkedHashSet<String> manifestIds = new LinkedHashSet<>();
        addDatasetIds(manifestIds,
                params.get("manifest_ids"),
                params.get("manifestIds"),
                params.get("manifests"),
                params.get("manifest_refs"),
                params.get("manifestRefs")
                // arg1 故意不在此列表中 — 见 Javadoc 非对称契约
        );
        return String.join(",", manifestIds);
    }

    /**
     * 将候选对象按 {@link #parseDatasetIds} 解析后追加到收集器，保留首次出现顺序、自动去重。
     */
    private void addDatasetIds(LinkedHashSet<String> collector, Object... candidates) {
        if (collector == null || candidates == null || candidates.length == 0) {
            return;
        }
        for (Object candidate : candidates) {
            if (candidate == null) {
                continue;
            }
            List<String> parsed = parseDatasetIds(String.valueOf(candidate));
            collector.addAll(parsed);
        }
    }

    /**
     * 将一个候选字符串解析为 dataset id 列表。
     *
     * <p>兼容多种形态：</p>
     * <ul>
     *   <li>JSON 数组字面量：{@code ["a","b","c"]} — 去掉外层方括号后按逗号拆分</li>
     *   <li>逗号分隔字符串：{@code a,b,c}</li>
     *   <li>带双引号的元素：自动剥离首尾引号</li>
     * </ul>
     * 解析结果会保留顺序并去重。
     */
    private List<String> parseDatasetIds(String datasetIds) {
        if (datasetIds == null || datasetIds.isBlank()) {
            return List.of();
        }
        String raw = datasetIds.trim();
        // 去掉外层 [ ]
        if (raw.startsWith("[") && raw.endsWith("]")) {
            raw = raw.substring(1, raw.length() - 1);
        }
        List<String> ids = new ArrayList<>();
        for (String part : raw.split(",")) {
            String value = nvl(part).trim();
            // 去掉单个元素首尾的双引号
            if (value.startsWith("\"") && value.endsWith("\"") && value.length() >= 2) {
                value = value.substring(1, value.length() - 1).trim();
            }
            if (!value.isBlank() && !ids.contains(value)) {
                ids.add(value);
            }
        }
        return ids;
    }

    /**
     * 从候选值中解析可空整数，无有效值或格式非法时返回 null。
     */
    private Integer toNullableInt(Object... candidates) {
        String value = str(candidates);
        if (value.isEmpty()) {
            return null;
        }
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * 从候选值中解析整数，无有效值或格式非法时返回 {@code defaultValue}。
     */
    private int toIntWithDefault(int defaultValue, Object... candidates) {
        String value = str(candidates);
        if (value.isEmpty()) {
            return defaultValue;
        }
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    /** 解析可选整数参数，无有效值时返回 null。 */
    private Integer toIntOrNull(Object... candidates) {
        String value = str(candidates);
        if (value.isEmpty()) {
            return null;
        }
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private boolean isBlank(String text) {
        return text == null || text.isBlank();
    }

    /**
     * 从候选值中解析布尔值，无值时默认 false。
     */
    private boolean toBool(Object... candidates) {
        String value = str(candidates);
        if (value.isEmpty()) {
            return false;
        }
        return Boolean.parseBoolean(value);
    }

    /** 解析可选布尔参数，无值时返回 null，由下游使用自己的默认值。 */
    private Boolean toBoolOrNull(Object... candidates) {
        String value = str(candidates);
        if (value.isEmpty()) {
            return null;
        }
        return Boolean.parseBoolean(value);
    }

    /**
     * 规范化日期字符串。
     *
     * <p>若候选值的纯数字部分长度为 8（YYYYMMDD）或 13（毫秒时间戳），
     * 则返回纯数字字符串；否则返回原始 trim 后的字符串，由下游自行解析。</p>
     */
    private String dateStr(Object... candidates) {
        String raw = str(candidates);
        if (raw.isEmpty()) {
            return "";
        }
        String digits = raw.replaceAll("[^0-9]", "");
        if (digits.length() == 8 || digits.length() == 13) {
            return digits;
        }
        return raw;
    }

    /**
     * 向观测服务写入一次工具调用 trace。
     *
     * <p>调用条件：必须存在有效的 runId。脱离 run 上下文（如冒烟测试）的调用不记录。
     * 字段映射：成功时不上报 errorMessage；缓存元数据若为 null 使用安全的占位值。</p>
     *
     * <p>{@code tool_call_id} 不在参数列表里出现，而是由上游 executor 写入
     * {@link AgentContext}。这样同一次工具调用的 SSE event 与 observability trace 可以对齐；
     * 后续前端调用 {@code /tool-calls/{toolCallId}/detail} 时才能命中同一条安全详情。</p>
     */
    private static ToolDisplaySummaryResult generateSummarySafely(ToolDisplaySummaryGenerator generator,
                                                                  ToolDisplaySummaryContext context) {
        if (generator == null) {
            return null;
        }
        try {
            return generator.generate(context);
        } catch (RuntimeException e) {
            log.warn("工具展示摘要生成失败，已回退规则摘要: tool={}, error={}", context.toolName(), e.getMessage());
            return null;
        }
    }

    private void recordObservability(String toolName,
                                     Map<String, Object> params,
                                     Map<String, Object> originalParams,
                                     String result,
                                     long durationMs,
                                     boolean success,
                                     ToolResultCacheService.CacheMeta cacheMeta,
                                     boolean compressedOutput,
                                     String compressedRawRef,
                                     boolean traceDetailAllowed) {
        String runId = AgentContext.getRunId();
        if (runId == null || runId.isBlank()) {
            return;
        }
        String phase = AgentContext.getPhase();
        String displayName = AgentToolRegistry.displayName(toolName);
        ToolDisplaySummaryGenerator generator = toolDisplaySummaryGenerator != null
                ? toolDisplaySummaryGenerator : FALLBACK_SUMMARY_GENERATOR;
        ToolDisplaySummaryContext summaryContext = ToolDisplaySummaryContext.forFinish(
                toolName, displayName, params, result, success, false, false,
                null, null, durationMs);
        ToolDisplaySummaryResult summary = generateSummarySafely(generator, summaryContext);
        if (summary == null) {
            summary = generateSummarySafely(FALLBACK_SUMMARY_GENERATOR, summaryContext);
        }
        if (summary == null) {
            summary = new ToolDisplaySummaryResult(displayName, null);
        }
        String effectiveDisplayName = summary.displayName() != null
                ? summary.displayName() : displayName;
        String traceId = observabilityService.recordToolCall(
                runId,
                phase,
                toolName,
                params,
                result,
                durationMs,
                success,
                cacheMeta != null && cacheMeta.isEligible(),
                cacheMeta != null && cacheMeta.isHit(),
                cacheMeta == null ? "" : cacheMeta.getKey(),
                cacheMeta == null ? "" : cacheMeta.getSource(),
                cacheMeta == null ? -1L : cacheMeta.getTtlRemainingMs(),
                cacheMeta == null ? 0L : cacheMeta.getEstimatedSavedDurationMs(),
                success ? null : result,
                effectiveDisplayName,
                summary.displaySummary()
        );
        // 实际执行的工具调用（成功或失败结果）写入运行轨迹长期明细：
        // TOOL_PARAMS 取原始入参副本（不含观测诊断附加字段，也不受工具后续修改参数 Map 影响），
        // TOOL_OUTPUT 取完整观测原文或错误文本；被拒绝且未执行的四类路径不会走到这里，
        // 压测注入假失败只模拟失败、没有调用真实工具，也不写长期明细。
        if (traceDetailAllowed) {
            writeToolCallTraceDetail(runId, traceId, toolName, originalParams, result,
                    compressedOutput, compressedRawRef);
        }
        if (traceId != null && toolSummaryRefinerCoordinator != null) {
            toolSummaryRefinerCoordinator.refineAsync(runId, traceId, summaryContext, summary);
        }
    }

    /**
     * 把一次实际执行的同步工具调用写入长期明细。
     *
     * <p>调用线程只序列化原始参数、构造压缩输出引用并非阻塞入队；被测缓存命中且结果曾被压缩时，
     * 不在调用线程按 rawRef 读原文，而是把压缩信封、rawRef 与只在后台写入线程执行的读取回调交给
     * {@link AgentRunTraceDetailWriter.ToolOutputSource#ofCompressed}。写入服务内部异常不改变工具返回。</p>
     *
     * <p>长期明细的 {@code trace_id} 优先取 {@link ToolTraceDetailIdContext} 当前线程装上的稳定编号
     * （双池内联工具路径用来避免合成编号跨回合重号），没有时装回传入的原 {@code traceId}。</p>
     */
    private void writeToolCallTraceDetail(String runId,
                                          String traceId,
                                          String toolName,
                                          Map<String, Object> originalParams,
                                          String observabilityResult,
                                          boolean compressedOutput,
                                          String compressedRawRef) {
        AgentRunTraceDetailWriter writer = runTraceDetailWriter;
        if (writer == null) {
            return;
        }
        try {
            // 双池内联同步工具在派发层装上的稳定长期编号只替换长期明细的 trace_id；
            // 观测轨迹、SSE 事件、缓存与其他幂等键仍使用 recordObservability 得到的原 traceId。
            String stableTraceDetailId = ToolTraceDetailIdContext.current();
            String detailTraceId = stableTraceDetailId == null || stableTraceDetailId.isBlank()
                    ? traceId : stableTraceDetailId;
            if (detailTraceId == null || detailTraceId.isBlank()) {
                return;
            }
            String paramsJson = serializeToolParams(originalParams);
            OffsetDateTime occurredAt = OffsetDateTime.now(ZoneOffset.UTC);
            if (compressedOutput) {
                String envelope = observabilityResult == null ? "" : observabilityResult;
                String rawRef = compressedRawRef == null ? "" : compressedRawRef;
                String userId = AgentContext.getUserId();
                AgentRunTraceDetailWriter.RawToolOutputReader reader = rawRef.isBlank()
                        ? null
                        : maxChars -> readRawToolOutput(runId, userId, rawRef, maxChars);
                writer.writeToolCall(runId, detailTraceId, occurredAt, paramsJson,
                        AgentRunTraceDetailWriter.ToolOutputSource.ofCompressed(envelope, rawRef, reader));
            } else {
                writer.writeToolCallText(runId, detailTraceId, occurredAt, paramsJson, observabilityResult);
            }
        } catch (Throwable t) {
            log.warn("工具调用长期明细写入失败，保留工具返回与现有轨迹: runId={} tool={} error={}",
                    runId, nvl(toolName), t.getClass().getSimpleName());
        }
    }

    /**
     * 把原始工具参数 Map 序列化为 JSON 文本；解析失败时 ToolRouterToolExecutor 已包装成
     * {@code {"raw": 原始字符串}}，这里再兜底一次循环引用等序列化异常。
     */
    private String serializeToolParams(Map<String, Object> params) {
        Map<String, Object> value = params == null ? Map.of() : params;
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            try {
                return objectMapper.writeValueAsString(Map.of("raw", String.valueOf(value)));
            } catch (Exception ignored) {
                return null;
            }
        }
    }

    /**
     * 在后台写入线程按 rawRef 有界读取工具输出原文：最多读取 {@code maxChars} 个字符，
     * 累计内容长度达到上限即停止翻页，不把远大于配置上限的原文全部读完。
     *
     * <p>使用显式 runId/userId 重载，不依赖 {@link AgentContext} 线程态；ToolOutputRefService
     * 的单次读取长度受 reread 上限约束，这里按 nextOffset 分页读取，遇到 {@code hasMore=false}
     * 或读够上限即停止。{@code maxChars <= 0} 时按读完处理。返回内容可能略多于
     * {@code maxChars}，交由写入服务按配置上限统一截断并设置截断标记。读取失败、为空或服务缺失
     * 都会抛出异常或返回空串，由写入服务保存压缩信封、标记截断并记录降级计数。</p>
     */
    private String readRawToolOutput(String runId, String userId, String rawRef, int maxChars) throws Exception {
        ToolOutputRefService refService = toolOutputRefService;
        if (refService == null) {
            throw new IllegalStateException("工具输出原文读取服务不可用");
        }
        StringBuilder out = new StringBuilder();
        int offset = 0;
        for (int page = 0; page < MAX_RAW_OUTPUT_READ_PAGES; page++) {
            ToolOutputReadResult read = refService.read(runId, userId, rawRef, offset, 0, null);
            if (read == null) {
                throw new IllegalStateException("工具输出原文读取结果为空");
            }
            String content = read.getContent();
            if (content != null) {
                out.append(content);
            }
            if (maxChars > 0 && out.length() >= maxChars) {
                return out.toString();
            }
            if (!read.isHasMore()) {
                return out.toString();
            }
            int nextOffset = read.getNextOffset();
            if (nextOffset <= offset) {
                throw new IllegalStateException("工具输出原文分页偏移未前进");
            }
            offset = nextOffset;
        }
        throw new IllegalStateException("工具输出原文分页轮次超过上限");
    }

    /**
     * 根据标准响应 JSON 的 {@code ok} 字段判断工具是否成功。
     *
     * <p>所有工具的成功/失败都通过响应顶层 {@code ok: true|false} 表达，
     * 解析失败或非 JSON 输出一律视为失败。</p>
     */
    private boolean isToolSuccess(String result) {
        if (result == null || result.isBlank()) {
            return false;
        }
        try {
            JsonNode node = objectMapper.readTree(result);
            return node.path("ok").asBoolean(false);
        } catch (Exception e) {
            return false;
        }
    }

    private PerToolCallBudgetStore.Decision consumePerTool(String toolName) {
        if (perToolCallBudgetStore == null || agentRunMapper == null || toolName == null) {
            return PerToolCallBudgetStore.Decision.ALREADY_COUNTED;
        }
        String runId = AgentContext.getRunId();
        if (runId == null || runId.isBlank()) {
            return PerToolCallBudgetStore.Decision.ALREADY_COUNTED;
        }
        AgentRun run = agentRunMapper.findById(runId);
        if (run == null) {
            return PerToolCallBudgetStore.Decision.ALREADY_COUNTED;
        }
        Map<String, Object> ext = RunCapabilitySnapshot.parseExt(run.getExt(), objectMapper);
        if (!RunCapabilitySnapshot.appliesPerToolBudget(ext)) {
            return PerToolCallBudgetStore.Decision.ALREADY_COUNTED;
        }
        String rootRunId = RunCapabilitySnapshot.rootRunId(ext, runId);
        int turnGeneration = RunCapabilitySnapshot.turnGeneration(ext);
        int limit = RunCapabilitySnapshot.budgetFor(ext, toolName);
        String operation = RunCapabilitySnapshot.operationId(
                rootRunId, turnGeneration, toolName, AgentContext.getToolCallId());
        return perToolCallBudgetStore.tryConsume(rootRunId, turnGeneration, toolName, operation, limit);
    }

    private void releasePerTool(String toolName) {
        if (perToolCallBudgetStore == null || agentRunMapper == null || toolName == null) {
            return;
        }
        String runId = AgentContext.getRunId();
        if (runId == null || runId.isBlank()) {
            return;
        }
        AgentRun run = agentRunMapper.findById(runId);
        if (run == null) {
            return;
        }
        Map<String, Object> ext = RunCapabilitySnapshot.parseExt(run.getExt(), objectMapper);
        String rootRunId = RunCapabilitySnapshot.rootRunId(ext, runId);
        int turnGeneration = RunCapabilitySnapshot.turnGeneration(ext);
        String operation = RunCapabilitySnapshot.operationId(
                rootRunId, turnGeneration, toolName, AgentContext.getToolCallId());
        perToolCallBudgetStore.release(rootRunId, turnGeneration, toolName, operation);
    }

    private String toolCallBudgetExceeded(String toolName) {
        return writeJson(Map.of(
                "ok", false,
                "tool", nvl(toolName),
                "data", Map.of(),
                "error", Map.of(
                        "code", UserCapabilities.TOOL_CALL_BUDGET_EXCEEDED,
                        "message", "本轮该工具的调用次数已经用完",
                        "details", Map.of("tool", nvl(toolName)),
                        "category", ToolFailureCategory.RATE_LIMITED_OR_CAPACITY.name()
                )
        ));
    }

    /**
     * 未执行结果码表：这些错误码表示本次调用没有真正执行工具，
     * 需要释放按工具配额、不计入防重计数。
     *
     * <p>写文件阶段「没有写入任何文件」的沙箱错误码也列入；{@code FINISH_RELEASE_FAILED}
     * 表示文件已经写入，不算未执行。</p>
     */
    public static final Set<String> UNEXECUTED_RESULT_CODES = Set.of(
            "CAPABILITY_DISABLED",
            "MARKET_DB_UNAVAILABLE",
            UserCapabilities.TOOL_CALL_BUDGET_EXCEEDED,
            UserCapabilities.TOOL_PERMISSION_DENIED,
            UserCapabilities.TOOL_PERMISSION_CHECK_UNAVAILABLE,
            "WRITE_PERMISSION_DENIED",
            "READ_ONLY_SCENARIO_FORBIDDEN",
            "RESULT_TOO_LARGE",
            "WORKSPACE_BUSY",
            "WORKSPACE_TOO_LARGE",
            "WORKSPACE_TOO_MANY_ENTRIES",
            "WORKSPACE_ACQUIRE_UNAVAILABLE",
            "FILE_TOO_LARGE",
            "WORKSPACE_DIRTY",
            "WORKSPACE_NOT_FOUND",
            "WORKSPACE_DELETING",
            "WORKSPACE_DELETED",
            "WORKSPACE_OWNERSHIP_MISMATCH",
            "WORKSPACE_IDENTITY_CONFLICT",
            "WORKSPACE_UNSUPPORTED",
            "WORKSPACE_RUN_INELIGIBLE",
            "SANDBOX_UNAVAILABLE",
            "PATH_TRAVERSAL",
            "PATH_OUT_OF_SCOPE",
            "EXCLUDED_NAME",
            "SENSITIVE_FILE_FORBIDDEN",
            "HIDDEN_FILE_FORBIDDEN",
            "READ_ONLY_ROOT",
            "IS_DIRECTORY",
            "SYMLINK_FORBIDDEN",
            "CHUNK_OUT_OF_ORDER",
            "CHUNK_TOO_LARGE",
            "UPLOAD_NOT_FOUND",
            "UPLOAD_SIZE_MISMATCH",
            "CHECKSUM_MISMATCH",
            "FINISH_REPLACE_FAILED",
            "OWNERSHIP_NORMALIZATION_FAILED"
    );

    /**
     * 结果信封表示这次调用没有执行工具，防重计数不算。
     */
    private boolean isUnexecutedResult(String result) {
        if (result == null || result.isBlank()) {
            return false;
        }
        try {
            JsonNode node = objectMapper.readTree(result);
            String code = node.path("error").path("code").asText();
            return UNEXECUTED_RESULT_CODES.contains(code);
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 构建 "工具不支持" 的标准失败响应。
     */
    private String unsupported(String toolName) {
        return writeJson(Map.of(
                "ok", false,
                "tool", nvl(toolName),
                "data", Map.of(),
                "error", Map.of(
                        "code", "UNSUPPORTED_TOOL",
                        "message", "Unsupported tool",
                        "details", Map.of("tool", nvl(toolName)),
                        "category", ToolFailureCategory.UNSUPPORTED.name()
                )
        ));
    }

    /**
     * 构建 "工具调用异常" 的标准失败响应。
     */
    private String invocationError(String toolName, String message) {
        return writeJson(Map.of(
                "ok", false,
                "tool", nvl(toolName),
                "data", Map.of(),
                "error", Map.of(
                        "code", "TOOL_INVOCATION_ERROR",
                        "message", nvl(message),
                        "details", Map.of(),
                        "category", ToolFailureCategory.UPSTREAM_OR_SYSTEM.name()
                )
        ));
    }

    private String weightLimitExceeded(String toolName, int effectiveWeight) {
        return writeJson(Map.of(
                "ok", false,
                "tool", nvl(toolName),
                "data", Map.of(),
                "error", Map.of(
                        "code", "TOOL_WEIGHT_LIMIT_EXCEEDED",
                        "message", "Tool weighted concurrency limit exceeded, retry later",
                        "details", Map.of(
                                "effectiveWeight", Math.max(0, effectiveWeight),
                                "tool", nvl(toolName)
                        ),
                        "category", ToolFailureCategory.RATE_LIMITED_OR_CAPACITY.name()
                )
        ));
    }

    /**
     * 序列化 payload 为 JSON 字符串。
     *
     * <p>若主序列化失败（极少见，例如循环引用），退化为返回包含
     * JSON_SERIALIZE_ERROR 错误码的默认 JSON；若默认 JSON 也序列化失败，
     * 最终返回硬编码字符串 {@code "{\"ok\":false}"}，确保始终返回合法 JSON。</p>
     */
    private String writeJson(Object payload) {
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (Exception e) {
            Map<String, Object> fallback = new LinkedHashMap<>();
            fallback.put("ok", false);
            fallback.put("tool", "unknown");
            fallback.put("data", Map.of());
            fallback.put("error", Map.of(
                    "code", "JSON_SERIALIZE_ERROR",
                    "message", nvl(e.getMessage()),
                    "details", Map.of()
            ));
            try {
                return objectMapper.writeValueAsString(fallback);
            } catch (Exception ignored) {
                return "{\"ok\":false}";
            }
        }
    }

    /**
     * 解析工具结果缓存的 scope（D07 Risks 3.3.2 口径）。
     *
     * <p>优先按用户隔离（{@code user:<userId>}）；无用户上下文时按 run 隔离
     * （{@code run:<runId>}），不同匿名 run 互不命中；二者皆无则返回空串，
     * 由缓存层 fail-closed 跳过共享缓存读写，绝不退化为可跨租户串线的
     * {@code global} 为默认范围。AgentContext 当前无 session 身份概念，run 即匿名隔离单元。</p>
     */
    private String resolveScope() {
        String userId = AgentContext.getUserId();
        if (userId != null && !userId.isBlank()) {
            return "user:" + userId.trim();
        }
        String runId = AgentContext.getRunId();
        if (runId != null && !runId.isBlank()) {
            return "run:" + runId.trim();
        }
        return "";
    }

    /** 空安全：null 转为空字符串。 */
    private String nvl(String value) {
        return value == null ? "" : value;
    }

    /** 截取前 300 字符用于调试日志预览，避免长结果污染日志。 */
    private String preview(String text) {
        if (text == null) {
            return "";
        }
        if (text.length() > 300) {
            return text.substring(0, 300);
        }
        return text;
    }

    /** 安全序列化为 JSON 字符串用于日志，失败时退化为 toString。 */
    private String safeJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            return String.valueOf(value);
        }
    }

    /**
     * 仅在 AgentContext.debugMode 为 true 时输出 info 级调试日志。
     *
     * <p>避免在生产环境中无差别打印工具参数和结果，节省日志量。</p>
     */
    private void debugLog(String pattern, Object... args) {
        if (!AgentContext.isDebugMode()) {
            return;
        }
        log.info("[agent-debug] " + pattern, args);
    }

    /**
     * 工具调用结果的完整封装。
     *
     * <p>包含执行输出、成功标志、耗时与缓存元数据，方便调用方判断是否触发重试、
     * 是否上报事件流缓存命中等。</p>
     */
    @Data
    @Builder
    public static class ToolInvocationResult {
        /** 工具输出的标准响应 JSON 字符串 */
        private String output;
        /**
         * 观测与展示摘要使用的未压缩原文。输出超过截断阈值时 output 是交给模型的压缩信封，
         * 这里保留压缩前的原始结果，让事件摘要与轨迹摘要使用同一份输入；未设置时退回 output。
         */
        private String observabilityOutput;
        /** 是否成功（根据响应顶层 ok 字段判定） */
        private boolean success;
        /** 本次调用耗时（含缓存判断和实际执行） */
        private long durationMs;
        /** 缓存元数据（是否符合缓存条件、是否命中、来源、剩余 TTL 等） */
        private ToolResultCacheService.CacheMeta cacheMeta;
        /**
         * D07：是否因权重限流被拒绝而未真正执行（不消耗成功预算、工具 credit 为 0，
         * executor 据此写 FINISHED 契约字段 throttle_layer=weight_limit）。LC4j 前台
         * Semaphore 拒绝发生在进入 Router 之前，不经本标记传递，由 executor 直接标注
         * throttle_layer=lc4j_semaphore。
         */
        private boolean throttleRejected;
        /**
         * 工具是否真正执行。限流拒绝、能力关闭、行情库不可用、压测注入失败为 false。
         * 未设置时视为已执行，避免旧 builder 漏写后防重次数全不算。
         */
        @lombok.Getter(lombok.AccessLevel.NONE)
        private Boolean executed;
        /**
         * 权重限流排队等待毫秒。限流拒绝时由 Router 填入，executor 写入
         * TOOL_CALL_FINISHED 的 params；不经 recordObservability，避免抬高 toolCalls。
         */
        private long weightLimitWaitMillis;

        /** 未设置视为已执行。 */
        public boolean isExecuted() {
            return executed == null || Boolean.TRUE.equals(executed);
        }

        /** 展示摘要使用的输出文本：优先未压缩原文，缺失时才退回 output。 */
        public String summaryOutput() {
            return observabilityOutput == null || observabilityOutput.isBlank() ? output : observabilityOutput;
        }
    }
}
