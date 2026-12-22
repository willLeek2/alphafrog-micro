package world.willfrog.agent.platform.context;

import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

import world.willfrog.agent.platform.config.AgentLlmProperties;
import world.willfrog.agent.platform.prompt.FrozenPromptOverlay;
import world.willfrog.agent.platform.prompt.PromptRunSelection;
import world.willfrog.agent.platform.config.RunStageConfig;
import world.willfrog.agent.platform.config.StageLlmConfig;
import world.willfrog.agent.platform.dataanalysis.PythonRepairContext;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlocked;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlockedException;
import world.willfrog.alphafrogmicro.common.racing.prompt.PromptVersionSource;
import world.willfrog.alphafrogmicro.common.racing.prompt.PromptText;

/**
 * Agent 运行时上下文中枢 —— 跨组件共享的 {@link ThreadLocal} 容器。
 *
 * <h2>为什么需要这个类</h2>
 * <p>一次 Agent Run 涉及几十个组件（Pipeline、Planner、ChatModel、ToolRouter、ObservabilityService 等），
 * 它们都需要访问 runId、userId、当前 phase、todoId 等运行时状态。
 * 如果通过方法参数逐层传递，每个方法签名都要多一堆参数且容易漏传。
 * ThreadLocal 方案让所有组件在同一个线程内隐式共享这些上下文，
 * 同时保证不同 run 之间天然隔离。</p>
 *
 * <h2>三个容易踩坑的点</h2>
 * <ul>
 *   <li><b>线程池复用会不会串数据</b>：入口 finally 块调 {@link #clear()} 清理所有字段，
 *       保证线程归还池时是干净的。</li>
 *   <li><b>DAG 子线程怎么拿到父线程的 webSearch 开关</b>：
 *       {@link #captureRunContext()} / {@link #restoreRunContext(ContextSnapshot)} 快照-还原机制。
 *       父线程拍快照 → 传到子线程 → 子线程还原。历史上缺失这套机制时 webSearch 在子线程永远为 false。</li>
 *   <li><b>结构化输出（structured output）怎么实现</b>：
 *       {@link StructuredOutputSpec} 存在 ThreadLocal 中，模型包装器检测到后自动注入
 *       {@code response_format: json_schema} 到请求体。Planner 在调用前 set，调用后 clear。</li>
 * </ul>
 *
 * <p>讲解材料见 {@code agent-working-docs/code-review/phase2/agent-run-overall/interview-comments-migrated.md}。</p>
 */
public class AgentContext {
    /** 当前 Run ID,由 AgentRunExecutor 在执行入口设置 */
    private static final ThreadLocal<String> RUN_ID_HOLDER = new ThreadLocal<>();
    /** 当前用户 ID,由 AgentRunExecutor 在执行入口设置 */
    private static final ThreadLocal<String> USER_ID_HOLDER = new ThreadLocal<>();
    /**
     * 当前执行阶段(如 "planning"、"execution"、"final_answer"),
     * 由 LLM 包装器在调用前后切换,供观测系统归类 LLM trace。
     */
    private static final ThreadLocal<String> PHASE_HOLDER = new ThreadLocal<>();
    /** 当前阶段下的细分子阶段(如 "linear_execution_todo_3"),用于观测粒度更细的归类 */
    private static final ThreadLocal<String> STAGE_HOLDER = new ThreadLocal<>();
    /** 当前正在执行的 Todo ID */
    private static final ThreadLocal<String> TODO_ID_HOLDER = new ThreadLocal<>();
    /** 当前 Todo 在 Plan 中的 sequence(顺序号) */
    private static final ThreadLocal<Integer> TODO_SEQUENCE_HOLDER = new ThreadLocal<>();
    /**
     * 当前 run 的工作流形态（{@code linear} / {@code dag}），由 executor 在进入执行期时设置。
     */
    private static final ThreadLocal<String> WORKFLOW_HOLDER = new ThreadLocal<>();
    /** Sub-Agent 内的步骤索引,用于观测 sub-agent 多步执行的归类 */
    private static final ThreadLocal<Integer> SUB_AGENT_STEP_INDEX_HOLDER = new ThreadLocal<>();
    /** Python 沙箱代码二次重写(refine)的尝试次数,用于观测和限流 */
    private static final ThreadLocal<Integer> PYTHON_REFINE_ATTEMPT_HOLDER = new ThreadLocal<>();
    /** 当前 todo 的 durable Python 修复历史投影，供容量准入前判重。 */
    private static final ThreadLocal<PythonRepairContext> PYTHON_REPAIR_CONTEXT_HOLDER = new ThreadLocal<>();
    /** 当前 LangChain tool call id（与 SSE {@code tool_call_id} 对齐，供 observability tool trace）。 */
    private static final ThreadLocal<String> TOOL_CALL_ID_HOLDER = new ThreadLocal<>();
    /**
     * 当前恢复 worker 正在消费的旧 tool-job handoff 身份。
     * 第二次长工具必须携带该 token/version，才能原子替换旧 LAUNCHING anchor。
     */
    private static final ThreadLocal<String> TOOL_JOB_RESUME_TOKEN_HOLDER = new ThreadLocal<>();
    private static final ThreadLocal<Long> TOOL_JOB_RESUME_LEASE_VERSION_HOLDER = new ThreadLocal<>();
    /** 决策 trace ID,关联到 PlanJudge 等组件产生的决策链 */
    private static final ThreadLocal<String> DECISION_TRACE_ID_HOLDER = new ThreadLocal<>();
    /** 决策所处阶段(配合 traceId 用) */
    private static final ThreadLocal<String> DECISION_STAGE_HOLDER = new ThreadLocal<>();
    /** 决策摘要片段,用于观测系统快速识别决策类型 */
    private static final ThreadLocal<String> DECISION_EXCERPT_HOLDER = new ThreadLocal<>();
    /**
     * 上一次 LLM 调用返回的 provider trace ID(OpenRouter 提供的 generation id),
     * 通过 {@link #consumeProviderLlmTraceId()} 一次性消费,避免被多次记录。
     */
    private static final ThreadLocal<String> PROVIDER_LLM_TRACE_ID_HOLDER = new ThreadLocal<>();
    /**
     * 下一次 LLM 调用写入 observability 时附带的 request meta（一次性消费）。
     * 供 search judge 等调用方在 provider 自记录 trace 前注入业务字段。
     */
    private static final ThreadLocal<Map<String, Object>> LLM_CALL_REQUEST_META_HOLDER = new ThreadLocal<>();
    /**
     * 当前线程最近一次 {@code recordLlmCall} 写入的 traceId（一次性读取）。
     * 用于调用方判断 provider 是否已记录，避免重复累加 llmCalls。
     */
    private static final ThreadLocal<String> LAST_RECORDED_LLM_TRACE_ID_HOLDER = new ThreadLocal<>();
    /**
     * 当前线程最近一次成本明细写入的 traceId。
     * 与观测用的 {@link #LAST_RECORDED_LLM_TRACE_ID_HOLDER} 分开，避免 Finance 补记时重复写成本行。
     */
    private static final ThreadLocal<String> LAST_RECORDED_COST_TRACE_ID_HOLDER = new ThreadLocal<>();
    /**
     * 结构化输出(JSON Schema)规范,LLM 包装器在请求时若发现此项非空,
     * 会自动注入 response_format 以强制模型输出符合 schema 的 JSON。
     */
    private static final ThreadLocal<StructuredOutputSpec> STRUCTURED_OUTPUT_SPEC_HOLDER = new ThreadLocal<>();
    /**
     * 调试模式开关：
     * 每个 run 在执行线程(含并行子线程)里独立保存,避免跨 run 串扰。
     */
    private static final ThreadLocal<Boolean> DEBUG_MODE_HOLDER = new ThreadLocal<>();
    /** run 级调试观测会话 id，给 JSONL writer 用。 */
    private static final ThreadLocal<String> DEBUG_OBSERVABILITY_SESSION_ID_HOLDER = new ThreadLocal<>();
    /**
     * 网页搜索能力开关。
     * 由 AgentRunExecutor 根据 run 请求中的 webSearchEnabled 字段设置。
     * 搜索工具在执行前会检查此开关,关闭时直接返回不可用响应。
     * 子线程必须通过 captureRunContext / restoreRunContext 继承,否则会错误地拿到 false。
     */
    private static final ThreadLocal<Boolean> WEB_SEARCH_ENABLED_HOLDER = new ThreadLocal<>();
    /**
     * 当前运行是否把行情库查询写进模型可见的工具说明。
     * 这个变量一直有值，默认 false，模型看不到 queryMarketDb。
     * 管理员运行在渲染工具之前写成 true。
     */
    private static final ThreadLocal<Boolean> MARKET_QUERY_VISIBLE_HOLDER =
            ThreadLocal.withInitial(() -> Boolean.FALSE);
    /**
     * 网页搜索的详细配置(后端、强度、是否跳过缓存等)。
     * 与 webSearchEnabled 配合使用,搜索工具据此选择具体后端和参数。
     */
    private static final ThreadLocal<WebSearchConfig> WEB_SEARCH_CONFIG_HOLDER = new ThreadLocal<>();
    /** 本轮允许使用的网页搜索渠道标识清单（创建任务时校验并规范化后的结果）。 */
    private static final ThreadLocal<List<String>> WEB_SEARCH_SOURCES_HOLDER = new ThreadLocal<>();
    /** 本轮是否开启智能检索（内置知识库检索）。未设置时按关闭处理。 */
    private static final ThreadLocal<Boolean> SMART_RETRIEVAL_ENABLED_HOLDER = new ThreadLocal<>();
    /** 本轮允许使用的知识库文档类型清单（创建任务时校验并规范化后的结果）。 */
    private static final ThreadLocal<List<String>> RETRIEVAL_SOURCES_HOLDER = new ThreadLocal<>();
    /**
     * Planner 从用户目标中抽取的实体列表(如"沪深300"、"中证500")。
     * 网页搜索结果 payload 会带上 requested_entities。
     */
    private static final ThreadLocal<List<String>> EXTRACTED_ENTITIES_HOLDER = new ThreadLocal<>();

    /**
     * OpenRouter reasoning (thinking) effort 配置：
     * 用于控制 reasoning 模型的思考强度,仅在 OpenRouter 端点生效。
     */
    private static final ThreadLocal<String> REASONING_EFFORT_HOLDER = new ThreadLocal<>();

    /**
     * 当前 Run 的阶段级 LLM 配置(客户端+本地合并后的最终结果)。
     */
    private static final ThreadLocal<RunStageConfig> STAGE_CONFIG_HOLDER = new ThreadLocal<>();

    /**
     * 当前 Run 的 execution 阶段生效配置（endpoint / model / providerOrder 已合并请求参数与本地 fallback）。
     * 供工具摘要压缩等需要沿用当前 execution 阶段模型的环节读取。
     */
    private static final ThreadLocal<StageLlmConfig> EFFECTIVE_EXECUTION_STAGE_CONFIG_HOLDER = new ThreadLocal<>();

    /**
     * 当前 Run 的数据时效快照，在 executeRun 入口从 ext.data_freshness 反序列化设置。
     * 同一 run 内不变，确保 planning → execution → final 看到的 dataFreshness 语义一致。
     */
    private static final ThreadLocal<AgentLlmProperties.DataFreshness> DATA_FRESHNESS_HOLDER = new ThreadLocal<>();

    /** D02：Run 创建时冻结的 Prompt 版本、摘要和参考日期。 */
    private static final ThreadLocal<PromptRunSelection> PROMPT_RUN_SELECTION_HOLDER = new ThreadLocal<>();

    /** 该次运行创建时冻结的覆盖正文副本。 */
    private static final ThreadLocal<FrozenPromptOverlay> FROZEN_PROMPT_OVERLAY_HOLDER = new ThreadLocal<>();

    /**
     * DashScope thinking 内容：从流式响应中提取的 reasoning_content。
     */
    private static final ThreadLocal<String> THINKING_CONTENT_HOLDER = new ThreadLocal<>();

    /**
     * 流式响应实时进度快照。
     */
    private static final ThreadLocal<world.willfrog.agent.platform.service.StreamingProgressTracker.StreamingProgressSnapshot> STREAMING_PROGRESS_HOLDER = new ThreadLocal<>();

    /**
     * 最终回答实时正文流作用域开关。
     *
     * <p>只在根运行进入最终回答代码段（{@code final_answer}）时临时打开，退出即关闭；
     * 该状态不进入 {@link ContextSnapshot}，也不跟随线程上下文复制到子线程/子运行，
     * 避免规划、证据判定、工具调用或子智能体阶段误把内部文本推送给前端。</p>
     */
    private static final ThreadLocal<Boolean> ANSWER_STREAM_SCOPE_HOLDER = new ThreadLocal<>();

    /**
     * 90% last-mile hint：当本 run 的任意预算维度首次跨过 90% 时，
     * {@code AgentRunBudgetService} 写入一段中文提示文本到本 ThreadLocal；
     * 下一次 {@code LangchainTodoNodeExecutor} 的 {@code chatRequestTransformer} 读取并追加为 UserMessage，
     * 促使 LLM 在剩余预算内尽快给出最终结论。
     * <p>字符串内容由 budget service 拼装（含维度名 / 实际值 / 上限 / 建议话术），
     * transformer 只负责"读到就注入、读不到就透传"。</p>
     */
    private record LastMileHint(String text, PromptText prompt) { }
    private static final ThreadLocal<LastMileHint> LAST_MILE_HINT_HOLDER = new ThreadLocal<>();

    /** 设置当前线程的 Run ID。 */
    public static void setRunId(String runId) {
        RUN_ID_HOLDER.set(runId);
    }

    /** 获取当前线程的 Run ID,可能为 null(未设置时)。 */
    public static String getRunId() {
        return RUN_ID_HOLDER.get();
    }

    /** 设置当前线程的用户 ID。 */
    public static void setUserId(String userId) {
        USER_ID_HOLDER.set(userId);
    }

    /** 获取当前线程的用户 ID。 */
    public static String getUserId() {
        return USER_ID_HOLDER.get();
    }

    /** 设置当前执行阶段(planning / execution / final_answer 等)。 */
    public static void setPhase(String phase) {
        PHASE_HOLDER.set(phase);
    }

    /** 获取当前执行阶段。 */
    public static String getPhase() {
        return PHASE_HOLDER.get();
    }

    /** 设置当前阶段下的细分子阶段。 */
    public static void setStage(String stage) {
        STAGE_HOLDER.set(stage);
    }

    /** 获取当前细分子阶段。 */
    public static String getStage() {
        return STAGE_HOLDER.get();
    }

    /** 打开最终回答正文实时流作用域（仅 final_answer 阶段使用）。 */
    public static void openAnswerStreamScope() {
        ANSWER_STREAM_SCOPE_HOLDER.set(Boolean.TRUE);
    }

    /** 关闭最终回答正文实时流作用域。 */
    public static void closeAnswerStreamScope() {
        ANSWER_STREAM_SCOPE_HOLDER.remove();
    }

    /** 当前线程是否处于最终回答正文实时流作用域。 */
    public static boolean isAnswerStreamScopeOpen() {
        return Boolean.TRUE.equals(ANSWER_STREAM_SCOPE_HOLDER.get());
    }

    /**
     * 同时设置当前 Todo ID 与其 sequence,
     * 调用方一般是 LinearWorkflowExecutor / DagWorkflowExecutor 在进入下一个 Todo 时。
     */
    public static void setTodoContext(String todoId, Integer sequence) {
        TODO_ID_HOLDER.set(todoId);
        TODO_SEQUENCE_HOLDER.set(sequence);
    }

    /** 获取当前 Todo ID。 */
    public static String getTodoId() {
        return TODO_ID_HOLDER.get();
    }

    /** 获取当前 Todo 的 sequence。 */
    public static Integer getTodoSequence() {
        return TODO_SEQUENCE_HOLDER.get();
    }

    /** 设置当前 run 的工作流形态（{@code linear} / {@code dag}）。 */
    public static void setWorkflow(String workflow) {
        if (workflow == null || workflow.isBlank()) {
            WORKFLOW_HOLDER.remove();
            return;
        }
        WORKFLOW_HOLDER.set(workflow);
    }

    /** 获取当前工作流形态。 */
    public static String getWorkflow() {
        return WORKFLOW_HOLDER.get();
    }

    /** 清理工作流形态。 */
    public static void clearWorkflow() {
        WORKFLOW_HOLDER.remove();
    }

    /** 设置 Sub-Agent 的步骤索引。 */
    public static void setSubAgentStepIndex(Integer stepIndex) {
        SUB_AGENT_STEP_INDEX_HOLDER.set(stepIndex);
    }

    /** 获取 Sub-Agent 的步骤索引。 */
    public static Integer getSubAgentStepIndex() {
        return SUB_AGENT_STEP_INDEX_HOLDER.get();
    }

    /** 设置 Python 沙箱 refine(代码修正)的尝试次数。 */
    public static void setPythonRefineAttempt(Integer attempt) {
        PYTHON_REFINE_ATTEMPT_HOLDER.set(attempt);
    }

    /** 获取 Python 沙箱 refine 的尝试次数。 */
    public static Integer getPythonRefineAttempt() {
        return PYTHON_REFINE_ATTEMPT_HOLDER.get();
    }

    public static void setPythonRepairContext(PythonRepairContext context) {
        if (context == null) {
            clearPythonRepairContext();
            return;
        }
        PYTHON_REPAIR_CONTEXT_HOLDER.set(context);
    }

    public static PythonRepairContext getPythonRepairContext() {
        return PYTHON_REPAIR_CONTEXT_HOLDER.get();
    }

    public static void clearPythonRepairContext() {
        PYTHON_REPAIR_CONTEXT_HOLDER.remove();
    }

    /** 设置当前 tool call id（LangChain {@code ToolExecutionRequest#id()}，与 SSE 对齐）。 */
    public static void setToolCallId(String toolCallId) {
        if (toolCallId == null || toolCallId.isBlank()) {
            TOOL_CALL_ID_HOLDER.remove();
        } else {
            TOOL_CALL_ID_HOLDER.set(toolCallId);
        }
    }

    /** 获取当前 tool call id，可能为 null。 */
    public static String getToolCallId() {
        return TOOL_CALL_ID_HOLDER.get();
    }

    public static void clearToolCallId() {
        TOOL_CALL_ID_HOLDER.remove();
    }

    /** 设置当前恢复 worker 持有的旧 handoff 租约。 */
    public static void setToolJobResumeHandoff(String token, long leaseVersion) {
        if (token == null || token.isBlank() || leaseVersion <= 0) {
            clearToolJobResumeHandoff();
            return;
        }
        TOOL_JOB_RESUME_TOKEN_HOLDER.set(token);
        TOOL_JOB_RESUME_LEASE_VERSION_HOLDER.set(leaseVersion);
    }

    /** 获取当前恢复 handoff token；普通首次执行返回 null。 */
    public static String getToolJobResumeToken() {
        return TOOL_JOB_RESUME_TOKEN_HOLDER.get();
    }

    /** 获取当前恢复 handoff lease version；普通首次执行返回 null。 */
    public static Long getToolJobResumeLeaseVersion() {
        return TOOL_JOB_RESUME_LEASE_VERSION_HOLDER.get();
    }

    /** 清除已经被下一次 PREPARING 原子接管的旧 handoff 身份。 */
    public static void clearToolJobResumeHandoff() {
        TOOL_JOB_RESUME_TOKEN_HOLDER.remove();
        TOOL_JOB_RESUME_LEASE_VERSION_HOLDER.remove();
    }

    /**
     * 一次性写入决策上下文三元组（traceId / stage / excerpt），
     * 通常由 PlanJudge 在做出决策后调用。
     *
     * @param traceId 决策链 trace ID
     * @param stage   决策所处阶段
     * @param excerpt 决策摘要片段
     */
    public static void setDecisionContext(String traceId, String stage, String excerpt) {
        DECISION_TRACE_ID_HOLDER.set(traceId);
        DECISION_STAGE_HOLDER.set(stage);
        DECISION_EXCERPT_HOLDER.set(excerpt);
    }

    /** 获取决策链 trace ID。 */
    public static String getDecisionTraceId() {
        return DECISION_TRACE_ID_HOLDER.get();
    }

    /** 获取决策所处阶段。 */
    public static String getDecisionStage() {
        return DECISION_STAGE_HOLDER.get();
    }

    /** 获取决策摘要片段。 */
    public static String getDecisionExcerpt() {
        return DECISION_EXCERPT_HOLDER.get();
    }

    /**
     * 设置结构化输出规范。LLM 包装器在准备请求体时会检查此项,
     * 非空则注入 {@code response_format = json_schema} 强制 JSON 输出。
     */
    public static void setStructuredOutputSpec(StructuredOutputSpec spec) {
        STRUCTURED_OUTPUT_SPEC_HOLDER.set(spec);
    }

    /** 获取当前的结构化输出规范,可能为 null。 */
    public static StructuredOutputSpec getStructuredOutputSpec() {
        return STRUCTURED_OUTPUT_SPEC_HOLDER.get();
    }

    /** 设置调试模式开关(由 AgentRunExecutor 从 run.ext 读取)。 */
    public static void setDebugMode(boolean debugMode) {
        DEBUG_MODE_HOLDER.set(debugMode);
    }

    /**
     * 判断当前线程是否处于调试模式。
     * null safe：未设置时返回 false。
     */
    public static boolean isDebugMode() {
        Boolean enabled = DEBUG_MODE_HOLDER.get();
        return enabled != null && enabled;
    }

    /** 设置网页搜索能力开关。 */
    public static void setWebSearchEnabled(boolean enabled) {
        WEB_SEARCH_ENABLED_HOLDER.set(enabled);
    }

    /**
     * 判断当前线程是否启用了网页搜索。
     * null safe：未设置时返回 false(默认关闭,要求显式开启)。
     */
    public static boolean isWebSearchEnabled() {
        Boolean enabled = WEB_SEARCH_ENABLED_HOLDER.get();
        return enabled != null && enabled;
    }

    /** 清理网页搜索开关。 */
    public static void clearWebSearchEnabled() {
        WEB_SEARCH_ENABLED_HOLDER.remove();
    }

    /** 按创建运行时的管理员标记决定模型能否看见行情库查询。 */
    public static void setMarketQueryVisible(boolean visible) {
        MARKET_QUERY_VISIBLE_HOLDER.set(visible);
    }

    /** 一直返回 true 或 false。缺省是 false，模型看不到 queryMarketDb。 */
    public static Boolean getMarketQueryVisible() {
        return Boolean.TRUE.equals(MARKET_QUERY_VISIBLE_HOLDER.get());
    }

    /** 默认隐藏。只有明确写成 true 时，模型工具清单才保留 queryMarketDb。 */
    public static boolean isMarketQueryHidden() {
        return !Boolean.TRUE.equals(getMarketQueryVisible());
    }

    /** 恢复默认值 false，不把变量从线程上拿掉。 */
    public static void clearMarketQueryVisible() {
        MARKET_QUERY_VISIBLE_HOLDER.set(Boolean.FALSE);
    }

    /**
     * 设置网页搜索详细配置。
     * 传入 null 等价于清理,避免误覆盖。
     */
    public static void setWebSearchConfig(WebSearchConfig config) {
        if (config == null) {
            WEB_SEARCH_CONFIG_HOLDER.remove();
            return;
        }
        WEB_SEARCH_CONFIG_HOLDER.set(config);
    }

    /**
     * 获取网页搜索配置。
     * null safe：未设置时返回 {@link WebSearchConfig#empty()},消费方可直接 .backend() 等。
     */
    public static WebSearchConfig getWebSearchConfig() {
        WebSearchConfig config = WEB_SEARCH_CONFIG_HOLDER.get();
        return config == null ? WebSearchConfig.empty() : config;
    }

    /** 清理网页搜索配置。 */
    public static void clearWebSearchConfig() {
        WEB_SEARCH_CONFIG_HOLDER.remove();
    }

    /** 设置本轮允许使用的网页搜索渠道清单。null 或空等价于没有允许渠道。 */
    public static void setWebSearchSources(List<String> sources) {
        if (sources == null || sources.isEmpty()) {
            WEB_SEARCH_SOURCES_HOLDER.remove();
            return;
        }
        WEB_SEARCH_SOURCES_HOLDER.set(List.copyOf(sources));
    }

    /** 读取本轮允许使用的网页搜索渠道清单。未设置时返回空列表。 */
    public static List<String> getWebSearchSources() {
        List<String> sources = WEB_SEARCH_SOURCES_HOLDER.get();
        return sources == null ? List.of() : sources;
    }

    public static void clearWebSearchSources() {
        WEB_SEARCH_SOURCES_HOLDER.remove();
    }

    /** 设置本轮是否开启智能检索。 */
    public static void setSmartRetrievalEnabled(boolean enabled) {
        SMART_RETRIEVAL_ENABLED_HOLDER.set(enabled);
    }

    /** 本轮是否开启智能检索。未设置时按关闭处理。 */
    public static boolean isSmartRetrievalEnabled() {
        return Boolean.TRUE.equals(SMART_RETRIEVAL_ENABLED_HOLDER.get());
    }

    public static void clearSmartRetrievalEnabled() {
        SMART_RETRIEVAL_ENABLED_HOLDER.remove();
    }

    /** 设置本轮允许使用的知识库文档类型清单。null 或空等价于没有允许来源。 */
    public static void setRetrievalSources(List<String> sources) {
        if (sources == null || sources.isEmpty()) {
            RETRIEVAL_SOURCES_HOLDER.remove();
            return;
        }
        RETRIEVAL_SOURCES_HOLDER.set(List.copyOf(sources));
    }

    /** 读取本轮允许使用的知识库文档类型清单。未设置时返回空列表。 */
    public static List<String> getRetrievalSources() {
        List<String> sources = RETRIEVAL_SOURCES_HOLDER.get();
        return sources == null ? List.of() : sources;
    }

    public static void clearRetrievalSources() {
        RETRIEVAL_SOURCES_HOLDER.remove();
    }

    /**
     * 设置 Planner 提取的实体列表。
     * 空列表/ null 等价于清理。存储时做不可变拷贝,避免外部修改影响 ThreadLocal 数据。
     */
    public static void setExtractedEntities(List<String> entities) {
        if (entities == null || entities.isEmpty()) {
            EXTRACTED_ENTITIES_HOLDER.remove();
            return;
        }
        EXTRACTED_ENTITIES_HOLDER.set(List.copyOf(entities));
    }

    /**
     * 获取提取的实体列表。
     * null safe：未设置时返回空列表,消费方可直接遍历。
     */
    public static List<String> getExtractedEntities() {
        List<String> entities = EXTRACTED_ENTITIES_HOLDER.get();
        return entities == null ? List.of() : entities;
    }

    /** 清理实体列表。 */
    public static void clearExtractedEntities() {
        EXTRACTED_ENTITIES_HOLDER.remove();
    }

    /** 清理调试模式标志。 */
    public static void clearDebugMode() {
        DEBUG_MODE_HOLDER.remove();
    }

    public static void setDebugObservabilitySessionId(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            clearDebugObservabilitySessionId();
            return;
        }
        DEBUG_OBSERVABILITY_SESSION_ID_HOLDER.set(sessionId);
    }

    public static String getDebugObservabilitySessionId() {
        return DEBUG_OBSERVABILITY_SESSION_ID_HOLDER.get();
    }

    public static void clearDebugObservabilitySessionId() {
        DEBUG_OBSERVABILITY_SESSION_ID_HOLDER.remove();
    }

    /**
     * 设置 OpenRouter reasoning effort(如 "high"、"medium"、"low")。
     * LLM 包装器据此为 OpenRouter 端点注入 reasoning 参数。
     */
    public static void setReasoningEffort(String effort) {
        REASONING_EFFORT_HOLDER.set(effort);
    }

    /** 获取 reasoning effort 值,可能为 null。 */
    public static String getReasoningEffort() {
        return REASONING_EFFORT_HOLDER.get();
    }

    /** 清理 reasoning effort。 */
    public static void clearReasoningEffort() {
        REASONING_EFFORT_HOLDER.remove();
    }

    /**
     * 设置当前 Run 的阶段级 LLM 配置(planning / execution / final_answer)。
     * 由 AgentRunExecutor 在解析合并完客户端与本地配置后写入。
     */
    public static void setStageConfig(RunStageConfig config) {
        STAGE_CONFIG_HOLDER.set(config);
    }

    /** 获取阶段级 LLM 配置,可能为 null。 */
    public static RunStageConfig getStageConfig() {
        return STAGE_CONFIG_HOLDER.get();
    }

    /** 清理阶段级 LLM 配置。 */
    public static void clearStageConfig() {
        STAGE_CONFIG_HOLDER.remove();
    }

    /**
     * 设置当前 Run 的 execution 阶段生效配置。
     * 由 AgentRunExecutor 在解析合并完请求参数、本地 fallback 后写入。
     */
    public static void setEffectiveExecutionStageConfig(StageLlmConfig config) {
        if (config == null) {
            EFFECTIVE_EXECUTION_STAGE_CONFIG_HOLDER.remove();
            return;
        }
        EFFECTIVE_EXECUTION_STAGE_CONFIG_HOLDER.set(config);
    }

    /** 获取 execution 阶段生效配置，可能为 null。 */
    public static StageLlmConfig getEffectiveExecutionStageConfig() {
        return EFFECTIVE_EXECUTION_STAGE_CONFIG_HOLDER.get();
    }

    /** 清理 execution 阶段生效配置。 */
    public static void clearEffectiveExecutionStageConfig() {
        EFFECTIVE_EXECUTION_STAGE_CONFIG_HOLDER.remove();
    }

    /** 获取当前线程的 Run 级数据时效快照（run 启动时冻结），可能为 null。 */
    public static AgentLlmProperties.DataFreshness getDataFreshness() {
        return DATA_FRESHNESS_HOLDER.get();
    }

    /** 设置当前线程的 Run 级数据时效快照（做字段级 defensive copy，避免外部修改影响冻结语义）。 */
    public static void setDataFreshness(AgentLlmProperties.DataFreshness dataFreshness) {
        if (dataFreshness == null) {
            DATA_FRESHNESS_HOLDER.remove();
            return;
        }
        AgentLlmProperties.DataFreshness copy = new AgentLlmProperties.DataFreshness();
        copy.setStartDate(dataFreshness.getStartDate());
        copy.setEndDate(dataFreshness.getEndDate());
        copy.setAsOfDate(dataFreshness.getAsOfDate());
        copy.setDescription(dataFreshness.getDescription());
        DATA_FRESHNESS_HOLDER.set(copy);
    }

    /** 清理当前线程的数据时效快照。 */
    public static void clearDataFreshness() {
        DATA_FRESHNESS_HOLDER.remove();
    }

    public static PromptRunSelection getPromptRunSelection() {
        return PROMPT_RUN_SELECTION_HOLDER.get();
    }

    public static void setPromptRunSelection(PromptRunSelection selection) {
        if (selection == null) {
            PROMPT_RUN_SELECTION_HOLDER.remove();
        } else {
            PROMPT_RUN_SELECTION_HOLDER.set(selection);
        }
    }

    public static void clearPromptRunSelection() {
        PROMPT_RUN_SELECTION_HOLDER.remove();
    }

    public static FrozenPromptOverlay getFrozenPromptOverlay() {
        return FROZEN_PROMPT_OVERLAY_HOLDER.get();
    }

    public static void setFrozenPromptOverlay(FrozenPromptOverlay overlay) {
        if (overlay == null) {
            FROZEN_PROMPT_OVERLAY_HOLDER.remove();
        } else {
            FROZEN_PROMPT_OVERLAY_HOLDER.set(overlay);
        }
    }

    public static void clearFrozenPromptOverlay() {
        FROZEN_PROMPT_OVERLAY_HOLDER.remove();
    }

    /** 设置流式响应中提取的 thinking 内容(DashScope reasoning_content 等)。 */
    public static void setThinkingContent(String content) {
        THINKING_CONTENT_HOLDER.set(content);
    }

    /** 获取流式 thinking 内容。 */
    public static String getThinkingContent() {
        return THINKING_CONTENT_HOLDER.get();
    }

    /** 清理流式 thinking 内容。 */
    public static void clearThinkingContent() {
        THINKING_CONTENT_HOLDER.remove();
    }

    /** 设置流式进度快照,供观测查询接口实时读取。 */
    public static void setStreamingProgress(world.willfrog.agent.platform.service.StreamingProgressTracker.StreamingProgressSnapshot snapshot) {
        STREAMING_PROGRESS_HOLDER.set(snapshot);
    }

    /** 获取流式进度快照。 */
    public static world.willfrog.agent.platform.service.StreamingProgressTracker.StreamingProgressSnapshot getStreamingProgress() {
        return STREAMING_PROGRESS_HOLDER.get();
    }

    /** 清理流式进度快照。 */
    public static void clearStreamingProgress() {
        STREAMING_PROGRESS_HOLDER.remove();
    }

    /**
     * 设置 90% last-mile hint 文本（由 {@code AgentRunBudgetService} 在首次跨过 90% 阈值时调用）。
     * 空白值等价于清理,避免误把空字符串当成有效 User 阶段说明。
     */
    public static void setLastMileHint(String hint) {
        if (hint == null || hint.isBlank()) {
            LAST_MILE_HINT_HOLDER.remove();
            return;
        }
        LAST_MILE_HINT_HOLDER.set(new LastMileHint(hint, null));
    }

    /** 正文与真实指令来源同项保存，异步快照继续保留这份来源。 */
    public static void setLastMileHintPrompt(PromptText hint) {
        if (hint == null || hint.text().isBlank()) {
            clearLastMileHint();
            return;
        }
        if (hint.sources().isEmpty()) {
            throw new ModelSendBlockedException(ModelSendBlocked.PROMPT_SOURCE_MISSING,
                    "预算建议缺少真实指令版本");
        }
        LAST_MILE_HINT_HOLDER.set(new LastMileHint(hint.text(), hint));
    }

    public static PromptText getLastMileHintPrompt() {
        LastMileHint hint = LAST_MILE_HINT_HOLDER.get();
        return hint == null ? null : hint.prompt();
    }

    /**
     * 获取 90% last-mile hint,可能为 null(未设置或已清理)。
     * 由 {@code LangchainTodoNodeExecutor#chatRequestTransformer} 读取,
     * 读到非空字符串时追加为 UserMessage，促使 LLM 尽快给出最终结论且不改写稳定 System。
     */
    public static String getLastMileHint() {
        LastMileHint hint = LAST_MILE_HINT_HOLDER.get();
        return hint == null ? null : hint.text();
    }

    /** 清理 last-mile hint(在 chatRequestTransformer 注入完成后立即清,避免下次 LLM 调用误注入)。 */
    public static void clearLastMileHint() {
        LAST_MILE_HINT_HOLDER.remove();
    }

    /** 清理 phase。 */
    public static void clearPhase() {
        PHASE_HOLDER.remove();
    }

    /** 清理 stage。 */
    public static void clearStage() {
        STAGE_HOLDER.remove();
    }

    /** 同时清理 Todo ID 与 sequence。 */
    public static void clearTodoContext() {
        TODO_ID_HOLDER.remove();
        TODO_SEQUENCE_HOLDER.remove();
    }

    /** 清理 Sub-Agent 步骤索引。 */
    public static void clearSubAgentStepIndex() {
        SUB_AGENT_STEP_INDEX_HOLDER.remove();
    }

    /** 清理 Python refine 尝试次数。 */
    public static void clearPythonRefineAttempt() {
        PYTHON_REFINE_ATTEMPT_HOLDER.remove();
    }

    /** 一次性清理决策上下文三元组。 */
    public static void clearDecisionContext() {
        DECISION_TRACE_ID_HOLDER.remove();
        DECISION_STAGE_HOLDER.remove();
        DECISION_EXCERPT_HOLDER.remove();
    }

    /**
     * 设置 provider 侧 LLM trace ID(OpenRouter 等返回的 generation id)。
     * 空白值等价于清理,避免误把空字符串当成有效 trace。
     */
    public static void setProviderLlmTraceId(String traceId) {
        if (traceId == null || traceId.isBlank()) {
            PROVIDER_LLM_TRACE_ID_HOLDER.remove();
            return;
        }
        PROVIDER_LLM_TRACE_ID_HOLDER.set(traceId);
    }

    /**
     * 一次性消费 provider trace ID：读取并立即清理。
     *
     * <p>用于将 trace 关联到本次 LLM 调用的观测记录,
     * 消费后立即清理,避免下次调用错误地继承上次的 trace。</p>
     *
     * @return provider trace ID,可能为 null
     */
    public static String consumeProviderLlmTraceId() {
        String traceId = PROVIDER_LLM_TRACE_ID_HOLDER.get();
        PROVIDER_LLM_TRACE_ID_HOLDER.remove();
        return traceId;
    }

    /**
     * 非破坏读取 provider trace ID（不消费）。
     *
     * <p>供内嵌轻量模型调用（如 finance_method_resolver）在外层值作用域内做快照/恢复；
     * 正常记录链路仍应使用 {@link #consumeProviderLlmTraceId()}。</p>
     */
    public static String peekProviderLlmTraceId() {
        return PROVIDER_LLM_TRACE_ID_HOLDER.get();
    }

    /** 非破坏读取 LLM request meta（不消费），用途同 {@link #peekProviderLlmTraceId()}。 */
    public static Map<String, Object> peekLlmCallRequestMeta() {
        return LLM_CALL_REQUEST_META_HOLDER.get();
    }

    /** 非破坏读取最近一次 observability 记录的 traceId（不清理），用途同上。 */
    public static String peekLastRecordedLlmTraceId() {
        return LAST_RECORDED_LLM_TRACE_ID_HOLDER.get();
    }

    /** 为下一次 LLM observability 记录附带 request meta。 */
    public static void setLlmCallRequestMeta(Map<String, Object> requestMeta) {
        if (requestMeta == null || requestMeta.isEmpty()) {
            LLM_CALL_REQUEST_META_HOLDER.remove();
            return;
        }
        LLM_CALL_REQUEST_META_HOLDER.set(new LinkedHashMap<>(requestMeta));
    }

    /** 一次性消费 LLM request meta。 */
    public static Map<String, Object> consumeLlmCallRequestMeta() {
        Map<String, Object> meta = LLM_CALL_REQUEST_META_HOLDER.get();
        LLM_CALL_REQUEST_META_HOLDER.remove();
        return meta;
    }

    public static void clearLastRecordedLlmTraceId() {
        LAST_RECORDED_LLM_TRACE_ID_HOLDER.remove();
    }

    public static void setLastRecordedLlmTraceId(String traceId) {
        if (traceId == null || traceId.isBlank()) {
            LAST_RECORDED_LLM_TRACE_ID_HOLDER.remove();
            return;
        }
        LAST_RECORDED_LLM_TRACE_ID_HOLDER.set(traceId);
    }

    /** 一次性读取并清理最近一次 observability 记录的 traceId。 */
    public static String getAndClearLastRecordedLlmTraceId() {
        String traceId = LAST_RECORDED_LLM_TRACE_ID_HOLDER.get();
        LAST_RECORDED_LLM_TRACE_ID_HOLDER.remove();
        return traceId;
    }

    /** 非破坏读取最近一次成本明细写入的 traceId（不清理）。 */
    public static String peekLastRecordedCostTraceId() {
        return LAST_RECORDED_COST_TRACE_ID_HOLDER.get();
    }

    public static void clearLastRecordedCostTraceId() {
        LAST_RECORDED_COST_TRACE_ID_HOLDER.remove();
    }

    public static void setLastRecordedCostTraceId(String traceId) {
        if (traceId == null || traceId.isBlank()) {
            LAST_RECORDED_COST_TRACE_ID_HOLDER.remove();
            return;
        }
        LAST_RECORDED_COST_TRACE_ID_HOLDER.set(traceId);
    }

    /** 一次性读取并清理最近一次成本明细写入的 traceId。 */
    public static String getAndClearLastRecordedCostTraceId() {
        String traceId = LAST_RECORDED_COST_TRACE_ID_HOLDER.get();
        LAST_RECORDED_COST_TRACE_ID_HOLDER.remove();
        return traceId;
    }

    /** 清理结构化输出规范。 */
    public static void clearStructuredOutputSpec() {
        STRUCTURED_OUTPUT_SPEC_HOLDER.remove();
    }

    /**
     * 拍下当前线程关键的 run 级上下文快照,用于跨线程传递。
     *
     * <h4>用途</h4>
     * 当主线程要把任务交给子线程(DAG 并行 Todo、Sub-Agent 等)执行时,
     * 必须先在主线程调用本方法拍快照,再把快照交给子线程,在子线程开始执行前
     * 调用 {@link #restoreRunContext(ContextSnapshot)} 还原。
     *
     * <h4>历史背景</h4>
     * 早期 DAG 子线程没有这套快照机制,导致父线程开启 webSearch 但子线程
     * 看不到这个标志(因为 ThreadLocal 不会自动跨线程传递),搜索工具误以为
     * 用户没开搜索而拒绝执行。引入本方法后,子线程能正确继承父线程的所有能力配置。
     *
     * @return 包含 runId / userId / debugMode / webSearchEnabled / webSearchConfig /
     *         extractedEntities / reasoningEffort / stageConfig / effectiveExecutionStageConfig 的不可变快照
     */
    public static ContextSnapshot captureRunContext() {
        return new ContextSnapshot(
                getRunId(),
                getUserId(),
                DEBUG_MODE_HOLDER.get(),
                WEB_SEARCH_ENABLED_HOLDER.get(),
                WEB_SEARCH_CONFIG_HOLDER.get(),
                EXTRACTED_ENTITIES_HOLDER.get(),
                getReasoningEffort(),
                getStageConfig(),
                getEffectiveExecutionStageConfig(),
                getWorkflow(),
                getDataFreshness(),
                getPromptRunSelection(),
                getFrozenPromptOverlay(),
                getLastMileHint(),
                getDebugObservabilitySessionId(),
                getToolJobResumeToken(),
                getToolJobResumeLeaseVersion(),
                getLastMileHintPrompt(),
                getMarketQueryVisible(),
                getWebSearchSources(),
                SMART_RETRIEVAL_ENABLED_HOLDER.get(),
                getRetrievalSources()
        );
    }

    /**
     * 在子线程中根据快照还原 run 级上下文。
     *
     * <p>对每个字段做"快照值非空则 set,否则 remove"的精确还原,
     * 避免线程池复用线程时残留旧 run 的 ThreadLocal 值。
     * 这是子线程能正确继承父线程能力配置(尤其是 webSearch 开关)的根本机制。</p>
     *
     * @param snapshot 父线程通过 {@link #captureRunContext()} 拍下的快照,null 时直接返回
     */
    public static void restoreRunContext(ContextSnapshot snapshot) {
        if (snapshot == null) {
            return;
        }
        // runId / userId:null 时清理,否则 set
        if (snapshot.runId() == null) {
            RUN_ID_HOLDER.remove();
        } else {
            setRunId(snapshot.runId());
        }
        if (snapshot.userId() == null) {
            USER_ID_HOLDER.remove();
        } else {
            setUserId(snapshot.userId());
        }
        // debugMode:Boolean 字段需用包装类型保留 null 语义,避免 false 被误覆盖
        if (snapshot.debugMode() == null) {
            clearDebugMode();
        } else {
            setDebugMode(snapshot.debugMode());
        }
        // webSearchEnabled / webSearchConfig:子线程沿用父线程开关
        if (snapshot.webSearchEnabled() == null) {
            clearWebSearchEnabled();
        } else {
            setWebSearchEnabled(snapshot.webSearchEnabled());
        }
        if (snapshot.webSearchConfig() == null) {
            clearWebSearchConfig();
        } else {
            setWebSearchConfig(snapshot.webSearchConfig());
        }
        // 实体列表
        if (snapshot.extractedEntities() == null) {
            clearExtractedEntities();
        } else {
            setExtractedEntities(snapshot.extractedEntities());
        }
        // reasoning effort:子线程同样需要继承,否则推理强度被默默丢失
        if (snapshot.reasoningEffort() == null) {
            clearReasoningEffort();
        } else {
            setReasoningEffort(snapshot.reasoningEffort());
        }
        // 阶段级 LLM 配置:子线程切换阶段时仍需要原始 stage_config
        if (snapshot.stageConfig() == null) {
            clearStageConfig();
        } else {
            setStageConfig(snapshot.stageConfig());
        }
        // execution 阶段生效配置：子线程的 search_evidence_judge 等需要退化为 run 主模型
        if (snapshot.effectiveExecutionStageConfig() == null) {
            clearEffectiveExecutionStageConfig();
        } else {
            setEffectiveExecutionStageConfig(snapshot.effectiveExecutionStageConfig());
        }
        if (snapshot.workflow() == null) {
            clearWorkflow();
        } else {
            setWorkflow(snapshot.workflow());
        }
        if (snapshot.dataFreshness() == null) {
            clearDataFreshness();
        } else {
            setDataFreshness(snapshot.dataFreshness());
        }
        if (snapshot.promptRunSelection() == null) {
            clearPromptRunSelection();
        } else {
            setPromptRunSelection(snapshot.promptRunSelection());
        }
        if (snapshot.frozenPromptOverlay() == null) {
            clearFrozenPromptOverlay();
        } else {
            setFrozenPromptOverlay(snapshot.frozenPromptOverlay());
        }
        // last-mile hint:子线程的 LLM 调用也需要继承,否则在并行 DAG 子节点里 hint 看不到
        if (snapshot.lastMileHintPrompt() != null) {
            if (!Objects.equals(snapshot.lastMileHint(), snapshot.lastMileHintPrompt().text())) {
                throw new ModelSendBlockedException(ModelSendBlocked.PROMPT_SOURCE_MISSING,
                        "预算建议与快照来源不一致");
            }
            setLastMileHintPrompt(snapshot.lastMileHintPrompt());
        } else if (snapshot.lastMileHint() == null) {
            clearLastMileHint();
        } else {
            setLastMileHint(snapshot.lastMileHint());
        }
        if (snapshot.debugObservabilitySessionId() == null) {
            clearDebugObservabilitySessionId();
        } else {
            setDebugObservabilitySessionId(snapshot.debugObservabilitySessionId());
        }
        if (snapshot.toolJobResumeToken() == null || snapshot.toolJobResumeLeaseVersion() == null) {
            clearToolJobResumeHandoff();
        } else {
            setToolJobResumeHandoff(
                    snapshot.toolJobResumeToken(), snapshot.toolJobResumeLeaseVersion());
        }
        if (snapshot.marketQueryVisible() == null) {
            clearMarketQueryVisible();
        } else {
            setMarketQueryVisible(snapshot.marketQueryVisible());
        }
        if (snapshot.webSearchSources() == null) {
            clearWebSearchSources();
        } else {
            setWebSearchSources(snapshot.webSearchSources());
        }
        if (snapshot.smartRetrievalEnabled() == null) {
            clearSmartRetrievalEnabled();
        } else {
            setSmartRetrievalEnabled(snapshot.smartRetrievalEnabled());
        }
        if (snapshot.retrievalSources() == null) {
            clearRetrievalSources();
        } else {
            setRetrievalSources(snapshot.retrievalSources());
        }
    }

    /**
     * 清理本线程所有 ThreadLocal 字段。
     *
     * <p>务必在 run 执行入口的 finally 块中调用,
     * 否则线程池复用线程时会发生跨 run 的 ThreadLocal 串扰
     * (一个 run 的 runId 被另一个 run 误用、debugMode 错位、webSearch 错位等)。</p>
     */
    public static void clear() {
        RUN_ID_HOLDER.remove();
        USER_ID_HOLDER.remove();
        clearPhase();
        clearStage();
        clearTodoContext();
        clearWorkflow();
        clearSubAgentStepIndex();
        clearPythonRefineAttempt();
        clearPythonRepairContext();
        clearToolCallId();
        clearToolJobResumeHandoff();
        clearDecisionContext();
        PROVIDER_LLM_TRACE_ID_HOLDER.remove();
        LLM_CALL_REQUEST_META_HOLDER.remove();
        LAST_RECORDED_LLM_TRACE_ID_HOLDER.remove();
        LAST_RECORDED_COST_TRACE_ID_HOLDER.remove();
        clearStructuredOutputSpec();
        clearDebugMode();
        clearWebSearchEnabled();
        clearMarketQueryVisible();
        clearWebSearchConfig();
        clearWebSearchSources();
        clearSmartRetrievalEnabled();
        clearRetrievalSources();
        clearExtractedEntities();
        clearReasoningEffort();
        clearStageConfig();
        clearEffectiveExecutionStageConfig();
        clearDataFreshness();
        clearPromptRunSelection();
        clearFrozenPromptOverlay();
        clearThinkingContent();
        clearStreamingProgress();
        closeAnswerStreamScope();
        clearLastMileHint();
        clearDebugObservabilitySessionId();
    }

    /**
     * 网页搜索详细配置。
     *
     * @param backend          搜索后端名称(如 "google"、"bing"、"tavily")
     * @param strength         搜索强度("light" / "balanced" / "deep" 等)
     * @param skipHotCache     是否跳过热缓存(强制实时搜索)
     * @param skipRagPrefetch  是否跳过 RAG 预取(直接搜索而非先查内部知识库)
     * @param maxResults       最大返回结果数
     */
    public record WebSearchConfig(
            String backend,
            String strength,
            Boolean skipHotCache,
            Boolean skipRagPrefetch,
            Integer maxResults
    ) {
        /** 返回所有字段为空/null 的占位 config，用于 getter 在缺失时返回安全默认值。 */
        public static WebSearchConfig empty() {
            return new WebSearchConfig("", "", null, null, null);
        }
    }

    /**
     * Run 级上下文快照,用于父线程 → 子线程的状态传递。
     *
     * <p>包含的字段都是子线程在执行任务时必需的 run 级配置,
     * 不包含 todoId / stage 等会随子线程任务变化的字段。</p>
     *
     * @param runId               Run ID
     * @param userId              用户 ID
     * @param debugMode           调试模式开关(Boolean 包装类型,null 表示未设置)
     * @param webSearchEnabled    网页搜索开关(Boolean 包装类型,null 表示未设置)
     * @param webSearchConfig     网页搜索详细配置
     * @param extractedEntities   Planner 提取的实体列表
     * @param reasoningEffort     OpenRouter reasoning 强度
     * @param stageConfig         阶段级 LLM 配置
     * @param effectiveExecutionStageConfig execution 阶段生效配置
     * @param workflow            工作流形态（linear / dag）
     * @param toolJobResumeToken  恢复 worker 当前持有的旧 handoff token
     * @param toolJobResumeLeaseVersion 恢复 worker 当前持有的旧 handoff lease version
     */
    public record ContextSnapshot(
            String runId,
            String userId,
            Boolean debugMode,
            Boolean webSearchEnabled,
            WebSearchConfig webSearchConfig,
            List<String> extractedEntities,
            String reasoningEffort,
            RunStageConfig stageConfig,
            StageLlmConfig effectiveExecutionStageConfig,
            String workflow,
            AgentLlmProperties.DataFreshness dataFreshness,
            PromptRunSelection promptRunSelection,
            FrozenPromptOverlay frozenPromptOverlay,
            String lastMileHint,
            String debugObservabilitySessionId,
            String toolJobResumeToken,
            Long toolJobResumeLeaseVersion,
            PromptText lastMileHintPrompt,
            Boolean marketQueryVisible,
            List<String> webSearchSources,
            Boolean smartRetrievalEnabled,
            List<String> retrievalSources
    ) {
        public ContextSnapshot(String runId, String userId, Boolean debugMode, Boolean webSearchEnabled,
                               WebSearchConfig webSearchConfig, List<String> extractedEntities,
                               String reasoningEffort, RunStageConfig stageConfig,
                               StageLlmConfig effectiveExecutionStageConfig, String workflow,
                               AgentLlmProperties.DataFreshness dataFreshness, PromptRunSelection promptRunSelection,
                               String lastMileHint, String debugObservabilitySessionId,
                               String toolJobResumeToken, Long toolJobResumeLeaseVersion) {
            this(runId, userId, debugMode, webSearchEnabled, webSearchConfig, extractedEntities, reasoningEffort,
                    stageConfig, effectiveExecutionStageConfig, workflow, dataFreshness, promptRunSelection, null,
                    lastMileHint, debugObservabilitySessionId, toolJobResumeToken, toolJobResumeLeaseVersion, null, null,
                    null, null, null);
        }

        public ContextSnapshot(String runId, String userId, Boolean debugMode, Boolean webSearchEnabled,
                               WebSearchConfig webSearchConfig, List<String> extractedEntities,
                               String reasoningEffort, RunStageConfig stageConfig,
                               StageLlmConfig effectiveExecutionStageConfig, String workflow,
                               AgentLlmProperties.DataFreshness dataFreshness, PromptRunSelection promptRunSelection,
                               FrozenPromptOverlay frozenPromptOverlay, String lastMileHint,
                               String debugObservabilitySessionId, String toolJobResumeToken,
                               Long toolJobResumeLeaseVersion, PromptText lastMileHintPrompt,
                               Boolean marketQueryVisible) {
            this(runId, userId, debugMode, webSearchEnabled, webSearchConfig, extractedEntities, reasoningEffort,
                    stageConfig, effectiveExecutionStageConfig, workflow, dataFreshness, promptRunSelection,
                    frozenPromptOverlay, lastMileHint, debugObservabilitySessionId, toolJobResumeToken,
                    toolJobResumeLeaseVersion, lastMileHintPrompt, marketQueryVisible, null, null, null);
        }
    }

    /**
     * LLM 结构化输出规范。
     *
     * <p>当此 spec 被设置到 ThreadLocal 后,LLM 包装器会自动在请求体里注入
     * {@code response_format: { type: "json_schema", json_schema: {...} }},
     * 强制 LLM 输出符合 schema 的 JSON。常用于让 LLM 输出 Plan、PlanPatch、
     * 结构化最终答案等格式严格的数据。</p>
     *
     * <p>字段:</p>
     * <ul>
     *   <li>{@code schemaName} — schema 名称,作为标识传给 provider</li>
     *   <li>{@code strict} — 是否启用严格模式(provider 严格按 schema 校验)</li>
     *   <li>{@code schema} — JSON Schema 内容</li>
     *   <li>{@code requireProviderParameters} — 是否要求 provider 支持 parameters 字段
     *       (用于 OpenRouter 上筛选支持结构化输出的 provider)</li>
     *   <li>{@code allowProviderFallbacks} — 是否允许在主 provider 不支持结构化输出时
     *       回退到其他 provider</li>
     * </ul>
     */
    public static final class StructuredOutputSpec {
        private final String schemaName;
        private final boolean strict;
        private final Map<String, Object> schema;
        private final boolean requireProviderParameters;
        private final boolean allowProviderFallbacks;
        private final List<PromptVersionSource> instructionSources;

        /**
         * 构造结构化输出 spec。对入参做空安全保护:
         * schemaName 为 null 时用空串,schema 为 null 时用空 Map。
         * 同时对 schema 做不可变拷贝,避免外部修改影响线程上下文。
         */
        public StructuredOutputSpec(String schemaName,
                                    boolean strict,
                                    Map<String, Object> schema,
                                    boolean requireProviderParameters,
                                    boolean allowProviderFallbacks) {
            this(schemaName, strict, schema, requireProviderParameters, allowProviderFallbacks, List.of());
        }

        /** 结构字段仍由业务生成，说明文字使用的明确正文版本随本次输出要求保存。 */
        public StructuredOutputSpec(String schemaName,
                                    boolean strict,
                                    Map<String, Object> schema,
                                    boolean requireProviderParameters,
                                    boolean allowProviderFallbacks,
                                    List<PromptVersionSource> instructionSources) {
            this.schemaName = schemaName == null ? "" : schemaName;
            this.strict = strict;
            this.schema = schema == null ? Map.of() : Map.copyOf(schema);
            this.requireProviderParameters = requireProviderParameters;
            this.allowProviderFallbacks = allowProviderFallbacks;
            if (instructionSources == null || instructionSources.stream().anyMatch(Objects::isNull)) {
                throw new ModelSendBlockedException(ModelSendBlocked.PROMPT_SOURCE_MISSING,
                        "输出结构说明的版本来源不完整");
            }
            this.instructionSources = List.copyOf(instructionSources);
        }

        public String schemaName() {
            return schemaName;
        }

        public boolean strict() {
            return strict;
        }

        public Map<String, Object> schema() {
            return schema;
        }

        public boolean requireProviderParameters() {
            return requireProviderParameters;
        }

        public boolean allowProviderFallbacks() {
            return allowProviderFallbacks;
        }

        public List<PromptVersionSource> instructionSources() {
            return instructionSources;
        }

        /**
         * 将本 spec 序列化为 OpenAI 兼容的 {@code response_format} 字段结构。
         *
         * <p>返回的结构:</p>
         * <pre>
         * {
         *   "type": "json_schema",
         *   "json_schema": {
         *     "name": &lt;schemaName&gt;,
         *     "strict": &lt;strict&gt;,
         *     "schema": { ... }
         *   }
         * }
         * </pre>
         *
         * @return 可直接放入 LLM 请求体的 response_format Map
         */
        public Map<String, Object> asResponseFormat() {
            Map<String, Object> jsonSchema = new LinkedHashMap<>();
            jsonSchema.put("name", schemaName);
            jsonSchema.put("strict", strict);
            jsonSchema.put("schema", schema);

            Map<String, Object> responseFormat = new LinkedHashMap<>();
            responseFormat.put("type", "json_schema");
            responseFormat.put("json_schema", jsonSchema);
            return responseFormat;
        }
    }
}
