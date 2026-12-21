package world.willfrog.agentlangchain.planning;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.agent.platform.input.ManagedPromptAiServices;
import world.willfrog.agent.platform.input.PromptMessage;
import world.willfrog.agent.platform.service.AgentRunObservabilityService;
import world.willfrog.agent.platform.service.AgentPromptService;
import world.willfrog.agent.platform.service.ReactConversationContext;
import world.willfrog.agent.workflow.PlanExecutionMode;
import world.willfrog.agent.workflow.StructuredPlanningSupport;
import world.willfrog.agentlangchain.extension.ModelCallIdentity;
import world.willfrog.agentlangchain.extension.StageModelExtension;
import world.willfrog.agentlangchain.prompt.ToolCapabilityPromptRenderer;
import world.willfrog.agentlangchain.execution.RootTreeCallBudget;
import world.willfrog.agent.platform.workitem.NodeWorkItemIdentity;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlocked;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlockedException;
import world.willfrog.alphafrogmicro.common.racing.prompt.PromptText;
import world.willfrog.alphafrogmicro.common.racing.prompt.PromptVersionSource;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 将用户目标转换为可执行任务列表。
 * <p>两阶段路径先生成策略，再生成任务列表；兼容路径通过LangChain4j代理直接生成任务列表。
 * 两条路径共享JSON解析、结构校验及重试配置。</p>
 * <p>自有模型从 {@link AgentContext} 读取输出结构，SDK模型通过请求参数接收同一结构。
 * 每次调用登记消息与结构说明的来源，保存最终输入后发送，结束时恢复原线程上下文。</p>
 *
 * @see LangchainPlanningStructuredOutputSettings
 * @see StructuredPlanningSupport
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class LangchainAiPlanner {

    /** 两阶段规划中 strategy 阶段的 json_schema 名称，传给 OpenRouter */
    private static final String STRATEGY_SCHEMA_NAME = "overall_plan";
    /** 两阶段规划中 todo 列表阶段的 json_schema 名称，及单阶段规划的 schema 名称 */
    private static final String TODO_PLAN_SCHEMA_NAME = "todo_plan";
    /** 默认最大 Todo 数量，可被 Nacos 配置覆盖 */
    private static final int DEFAULT_MAX_TODOS = 10;
    /** 两阶段规划的最大重试次数（schema 校验失败时重试） */
    private static final int DEFAULT_MAX_ATTEMPTS = 2;
    /** 已知来源标识的中文展示名；未列出的标识直接展示原标识。 */
    private static final Map<String, String> RETRIEVAL_SOURCE_NAMES = new LinkedHashMap<>();
    private static final Map<String, String> WEB_SEARCH_SOURCE_NAMES = new LinkedHashMap<>();

    static {
        RETRIEVAL_SOURCE_NAMES.put("announcement", "上市公司公告");
        RETRIEVAL_SOURCE_NAMES.put("research_report", "券商研究报告");
        WEB_SEARCH_SOURCE_NAMES.put("external_info", "外部资讯搜索");
    }

    private final AgentPromptService promptService;
    private final LangchainPlanningStructuredOutputSettings structuredOutputSettings;
    private final ObjectMapper objectMapper;
    @Autowired
    private RootTreeCallBudget rootTreeCallBudget;
    @Autowired
    private PlanningPromptPreparation promptPreparation;
    /** 阶段模型扩展：普通构建里什么都不接管，带预置数据的 Run 按调用身份拿脚本模型。 */
    @Autowired(required = false)
    private StageModelExtension stageModelExtension = StageModelExtension.NONE;

    /**
     * 执行一次完整的 agent 规划，返回 Todo 计划。
     *
     * <h3>调用路径</h3>
     * 在 agent run 生命周期中，本方法由
     * {@code LangchainLinearRunPipelineImpl.executeRun()} 中调用。
     * 传入的 {@code request} 中已包含 pipeline 层解析好的
     * {@link dev.langchain4j.model.chat.ChatModel ChatModel}（含 endpoint/model/provider 配置）、
     * 可用工具列表（{@code toolSpecifications}）和用户原始输入（{@code userGoal}）。
     *
     * <h3>路径选择</h3>
     * 根据 Nacos 配置 {@code runtime.planning.structuredOutput.strategyStageEnabled}
     * 决定走两阶段（strategy → todos）还是单阶段（LC4j AI Service）。
     *
     * <h3>ThreadLocal 保护</h3>
     * 调用前后保存并恢复 {@link AgentContext} 中的 phase、stage 和 structured output spec，
     * 确保规划阶段的 ThreadLocal 设置不会泄漏到后续的 execution 阶段。
     *
     * @param request 规划请求，含 ChatModel、工具列表、用户目标等
     * @return 包含 analysis、Todo 列表和执行模式的完整计划
     * @throws IllegalArgumentException 请求缺少必要字段
     * @throws IllegalStateException    规划重试耗尽或 LLM 返回空计划
     */
    public LangchainTodoPlan plan(LangchainPlanningRequest request) {
        validate(request);
        int maxTodos = resolveMaxTodos(request.getMaxTodos());
        PlanExecutionMode mode = request.getExecutionMode() == null
                ? PlanExecutionMode.LINEAR
                : request.getExecutionMode();
        String toolList = buildToolList(request.getToolSpecifications());
        PromptText history = preparation().history(request.getDialogueContext(), request.getDialogueContextPrompt());
        // 即使不发送JSON结构，解析也采用本次原根字典；同一次规划及其重试只选择一次。
        PlanningPromptPreparation.SchemaDescriptions descriptions = preparation().descriptions();

        String previousPhase = AgentContext.getPhase();
        AgentContext.setPhase(AgentRunObservabilityService.PHASE_PLANNING);
        String previousStage = AgentContext.getStage();
        AgentContext.StructuredOutputSpec previousSpec = AgentContext.getStructuredOutputSpec();
        try {
            if (structuredOutputSettings.strategyStageEnabled()) {
                return planTwoStageStructured(request, mode, maxTodos, toolList, history, descriptions);
            }
            log.warn("[LangchainAiPlanner] runId={} legacy_single_stage_planning_enabled",
                    nvl(request.getRunId()));
            return planSingleStageLegacyTemplate(request, mode, maxTodos, toolList, history, descriptions);
        } finally {
            restoreStructuredOutputSpec(previousSpec);
            restoreStage(previousStage);
            restorePhase(previousPhase);
        }
    }

    /**
     * 两阶段结构化规划（strategy → todos）。
     *
     * <h3>为什么需要两个阶段</h3>
     * 直接让 LLM 输出 Todo 列表可能导致以下问题：
     * <ol>
     *   <li>LLM 没想清楚就列 Todo，输出不完整或逻辑矛盾</li>
     *   <li>无法在生成 Todo 前向 LLM 注入执行模式（LINEAR/DAG）的明确指令</li>
     *   <li>多轮对话场景下缺少对历史上下文的整体分析</li>
     * </ol>
     * 两阶段规划让 LLM 先输出一个"整体策略"（分析用户意图、决定执行模式），
     * 再将策略作为提示词的一部分注入第二阶段（Todo 生成），明显提高 Todo 质量。
     *
     * <h3>执行流程</h3>
     * <pre>
     * 1. 构建对话上下文（system prompt + 动态前缀 + 用户目标）
     * 2. Strategy 阶段：LLM 输出 OverallPlan（含 mode、detail）
     * 3. 校验 Strategy JSON（通过 StructuredPlanningSupport）
     * 4. Todos 阶段：将 strategy 作为 assistant 消息注入，LLM 输出 Todo 列表
     * 5. 使用共享 schema 规则校验 Todo JSON；工具授权仍由执行期 ToolRouter 负责
     * 6. 成功返回；失败则重试（最多 maxAttempts 次）
     * </pre>
     *
     * <h3>Structured Output 注入</h3>
     * 每个 LLM 调用前调用 {@link #applyStructuredSpec}，将 json_schema
     * 写入 {@link AgentContext} ThreadLocal，使
     * {@code OpenRouterProviderRoutedChatModel} 能正确注入
     * {@code response_format} 和 {@code provider} 参数。
     *
     * @see StructuredPlanningSupport#strategyStageJsonSchema(int)
     * @see LangchainPlanningStructuredOutputSettings#todoPlanningJsonSchema()
     */
    private LangchainTodoPlan planTwoStageStructured(LangchainPlanningRequest request,
                                                     PlanExecutionMode mode,
                                                     int maxTodos,
                                                     String toolList,
                                                     PromptText history,
                                                     PlanningPromptPreparation.SchemaDescriptions descriptions) {
        int maxAttempts = resolvePlanningMaxAttempts();
        int maxDetailLength = structuredOutputSettings.strategyMaxDetailLength();
        boolean structuredEnabled = structuredOutputSettings.structuredEnabled();
        PromptText reactSystem = promptService.reactSystemPromptText();
        PromptText dynamicPrefix = promptService.dynamicContextPrefixText();
        StructuredPlanningSupport.StructuredPlanningException lastError = null;

        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            ReactConversationContext ctx = new ReactConversationContext();
            ctx.setSystemPrompt(reactSystem);
            try {
                PromptText strategyStage = promptService.planningStrategyStageInstructionText(
                        toolList,
                        maxTodos,
                        maxDetailLength,
                        ToolCapabilityPromptRenderer.renderText(promptService, request.getToolSpecifications()));
                if (mode == PlanExecutionMode.LINEAR) {
                    /*
                     * 本 Run 明确请求 LINEAR 时，strategy 阶段的 LLM 也必须先按 LINEAR
                     * 思考；否则第二阶段可能根据一个 DAG strategy 生成分支/汇合依赖。
                     */
                    strategyStage = PromptText.concat(strategyStage, PromptText.runtimeData("\n\n"),
                            promptService.planningLinearConstraintText());
                }
                PromptText budgetNote = toolBudgetNote(request.getRunId());
                if (!budgetNote.text().isBlank()) {
                    // 规划是「决定本轮调多少工具」的时刻：把按当前运行口径读到的真实额度一并给模型。
                    strategyStage = PromptText.concat(strategyStage, PromptText.runtimeData("\n\n"), budgetNote);
                }
                PromptText sourceNote = sourceSelectionNote(request);
                if (!sourceNote.text().isBlank()) {
                    // 允许使用的来源清单随规划提示交给模型，模板正文不改动。
                    strategyStage = PromptText.concat(strategyStage, PromptText.runtimeData("\n\n"), sourceNote);
                }
                ctx.addUserPrompt(preparation().userMessage(dynamicPrefix, strategyStage, request.getUserGoal(), history));

                AgentContext.setStage("planning_strategy");
                applyStructuredSpec(
                        structuredEnabled,
                        STRATEGY_SCHEMA_NAME,
                        structuredOutputSettings.structuredStrict(),
                        structuredEnabled ? StructuredPlanningSupport.strategyStageJsonSchema(maxDetailLength,
                                descriptions.values()) : java.util.Map.of(),
                        structuredEnabled ? descriptions.sources() : List.of(),
                        request
                );
                ChatResponse strategyResponse = chat(request, attempt, "strategy", ctx.snapshot());
                String strategyRaw = strategyResponse.aiMessage() == null ? "" : nvl(strategyResponse.aiMessage().text());
                JsonNode strategyRoot = StructuredPlanningSupport.parseStructuredJson(objectMapper, strategyRaw);
                StructuredPlanningSupport.ValidationResultWithData<StructuredPlanningSupport.OverallPlan> strategyValidation =
                        StructuredPlanningSupport.validateStrategyStage(strategyRoot, maxDetailLength);
                if (!strategyValidation.valid()) {
                    throw new StructuredPlanningSupport.StructuredPlanningException(
                            strategyValidation.category(), strategyValidation.message());
                }
                StructuredPlanningSupport.OverallPlan overallPlan = strategyValidation.data();
                PlanExecutionMode effectiveStrategyMode = mode == PlanExecutionMode.AUTO
                        ? PlanExecutionMode.valueOf(overallPlan.mode())
                        : mode;
                if (!effectiveStrategyMode.name().equals(overallPlan.mode())) {
                    /*
                     * 显式 LINEAR / DAG 由用户请求决定。provider 如果返回另一种模式，
                     * 这里先正规化 strategy，避免 Todo 阶段同时看到两套相互矛盾的模式。
                     */
                    var normalizedStrategy = objectMapper.createObjectNode();
                    var normalizedOverallPlan = normalizedStrategy.putObject("overallPlan");
                    normalizedOverallPlan.put("mode", effectiveStrategyMode.name());
                    normalizedOverallPlan.put("detail", nvl(overallPlan.detail()));
                    ctx.addRuntimeAssistantMessage(normalizedStrategy.toString());
                } else {
                    ctx.addRuntimeAssistantMessage(strategyRaw);
                }

                PromptText todosStage = promptService.planningTodosStageInstructionText(
                        effectiveStrategyMode.name(), overallPlan.detail(), toolList, maxTodos);
                if (!sourceNote.text().isBlank()) {
                    todosStage = PromptText.concat(todosStage, PromptText.runtimeData("\n\n"), sourceNote);
                }
                ctx.addUserPrompt(todosStage);

                AgentContext.setStage("planning_todos");
                applyStructuredSpec(
                        structuredEnabled,
                        TODO_PLAN_SCHEMA_NAME,
                        structuredOutputSettings.structuredStrict(),
                        structuredEnabled ? structuredOutputSettings.todoPlanningJsonSchema(descriptions.values()) : java.util.Map.of(),
                        structuredEnabled ? descriptions.sources() : List.of(),
                        request
                );
                ChatResponse todosResponse = chat(request, attempt, "todos", ctx.snapshot());
                String todosRaw = todosResponse.aiMessage() == null ? "" : nvl(todosResponse.aiMessage().text());
                LangchainTodoPlan plan = parseValidateTodoPlan(
                        todosRaw, effectiveStrategyMode, maxTodos, descriptions.expectedToolsEnabled());
                if (overallPlan.detail() != null && !overallPlan.detail().isBlank()) {
                    plan = LangchainTodoPlan.builder()
                            .analysis(overallPlan.detail())
                            .items(plan.getItems())
                            .extractedEntities(plan.getExtractedEntities())
                            .executionMode(plan.getExecutionMode())
                            .build();
                }
                log.info(
                        "[LangchainAiPlanner] runId={} two_stage_planning ok attempt={} todos={}",
                        nvl(request.getRunId()),
                        attempt,
                        plan.getItems() == null ? 0 : plan.getItems().size()
                );
                return plan;
            } catch (StructuredPlanningSupport.StructuredPlanningException e) {
                lastError = e;
                log.warn(
                        "[LangchainAiPlanner] runId={} planning attempt {} failed: {} {}",
                        nvl(request.getRunId()),
                        attempt,
                        e.category(),
                        e.getMessage()
                );
            } finally {
                AgentContext.clearStructuredOutputSpec();
            }
        }
        throw planningRetryExhausted(lastError);
    }

    /**
     * 通过LangChain4j代理直接生成任务列表。
     * <p>动态前缀、任务指令与用户目标组成用户消息，输出复用两阶段规划的JSON结构及校验规则。
     * 系统正文采用原根冻结的版本和日期，装配后跳过SDK模板解析；工具能力摘要随用户消息传入。</p>
     * <p>自有模型从线程上下文读取输出结构，因此本路径也需要设置任务列表的结构要求。</p>
     */
    private LangchainTodoPlan planSingleStageLegacyTemplate(LangchainPlanningRequest request,
                                                            PlanExecutionMode mode,
                                                            int maxTodos,
                                                            String toolList,
                                                            PromptText history,
                                                            PlanningPromptPreparation.SchemaDescriptions descriptions) {
        AgentContext.setStage("planning_todos");
        boolean structuredEnabled = structuredOutputSettings.structuredEnabled();
        int maxAttempts = resolvePlanningMaxAttempts();
        StructuredPlanningSupport.StructuredPlanningException lastError = null;
        try {
            applyStructuredSpec(structuredEnabled, TODO_PLAN_SCHEMA_NAME, structuredOutputSettings.structuredStrict(),
                    structuredEnabled ? structuredOutputSettings.todoPlanningJsonSchema(descriptions.values()) : java.util.Map.of(),
                    structuredEnabled ? descriptions.sources() : List.of(), request);
            PromptText system = promptService.reactSystemPromptText();
            PromptText userMessage = preparation().userMessage(promptService.dynamicContextPrefixText(),
                    promptService.planningTodosStageInstructionText(mode.name(), "", toolList, maxTodos),
                    request.getUserGoal(), history);
            PromptText singleStageBudgetNote = toolBudgetNote(request.getRunId());
            if (!singleStageBudgetNote.text().isBlank()) {
                // 单阶段路径没有 strategy 阶段，额度现状随 user message 一并给出。
                userMessage = PromptText.concat(userMessage, PromptText.runtimeData("\n\n"), singleStageBudgetNote);
            }
            PromptText singleStageSourceNote = sourceSelectionNote(request);
            if (!singleStageSourceNote.text().isBlank()) {
                // 单阶段路径没有 strategy 阶段，允许使用的来源清单随 user message 一并给出。
                userMessage = PromptText.concat(userMessage, PromptText.runtimeData("\n\n"), singleStageSourceNote);
            }
            List<PromptMessage> snapshot = List.of(PromptMessage.system(system), PromptMessage.user(userMessage));
            AgentContext.StructuredOutputSpec spec = AgentContext.getStructuredOutputSpec();
            for (int attempt = 1; attempt <= maxAttempts; attempt++) {
                // 每一次尝试单独建代理：模型要绑上这一轮的身份（预置数据按调用身份发回合，身份里带尝试
                // 序号），第二次尝试才会拿到脚本里为它声明的那一份回复，而不是重放第一份。
                LangchainPlannerAiService service =
                        ManagedPromptAiServices.withSystemMessage(
                                dev.langchain4j.service.AiServices.builder(LangchainPlannerAiService.class)
                                .chatModel(planningModel(request, attempt, "single"))
                                .chatRequestTransformer(actual -> preparation().request(actual, snapshot, spec)), system).build();
                try {
                    beforePlanningModelCall(request, attempt, "single");
                    LangchainTodoPlan plan = parseValidateTodoPlan(service.plan(userMessage.text()), mode, maxTodos,
                            descriptions.expectedToolsEnabled());
                    log.info("[LangchainAiPlanner] runId={} legacy_single_stage_planning ok attempt={} todos={}",
                            nvl(request.getRunId()), attempt, plan.getItems().size());
                    return plan;
                } catch (StructuredPlanningSupport.StructuredPlanningException e) {
                    lastError = e;
                    log.warn("[LangchainAiPlanner] runId={} legacy planning attempt {} failed: {} {}",
                            nvl(request.getRunId()), attempt, e.category(), e.getMessage());
                }
            }
            throw planningRetryExhausted(lastError);
        } finally {
            AgentContext.clearStructuredOutputSpec();
        }
    }

    /**
     * 这次规划调用的模型：验收预置数据的 Run 绑上这次调用的身份，普通 Run 原样返回。
     *
     * <p>身份里带计划代际、尝试序号与阶段（{@code strategy} / {@code todos} / {@code single}）：
     * 重试是新一代调用，拿脚本里为它声明的那一份回复；同一轮重做（进程重启）身份不变，拿回同一份。</p>
     */
    private void beforePlanningModelCall(LangchainPlanningRequest request, int attempt, String phase) {
        if (rootTreeCallBudget != null) {
            rootTreeCallBudget.beforeModelCall(new NodeWorkItemIdentity(
                    request.getRunId(), request.getPlanGeneration() == null ? 0 : request.getPlanGeneration(),
                    "__dual_pool_planning__", 0, 0), phase + ':' + attempt);
        }
    }

    /**
     * 规划提示里的工具调用预算现状注入文本。
     *
     * <p>只调统一状态方法 {@link RootTreeCallBudget#toolCallBudgetStatus(String)} 传当前运行编号：
     * 计数源（V2 根树共享 / V1 本运行观测统计）由该方法按该运行冻结的调度版本自选，规划器不自选
     * 根树计数——模型在规划时无论走哪条路径、运行冻结在哪个版本，看到的都是该版本的真实计数。
     * 读不到额度（无预算组件或快照为空）时返回空串，不附加任何额度文字。</p>
     */
    private PromptText toolBudgetNote(String runId) {
        if (rootTreeCallBudget == null) {
            return PromptText.runtimeData("");
        }
        RootTreeCallBudget.ToolCallBudgetStatus status = rootTreeCallBudget.toolCallBudgetStatus(runId);
        if (status == null) {
            return PromptText.runtimeData("");
        }
        return preparation().budgetNote(status);
    }

    /**
     * 规划提示里的来源限制说明。
     *
     * <p>优先读取请求里显式带来的开关与来源清单，缺省时回退到当前线程上下文；
     * 只有能力已开启且来源清单非空时才生成说明，关闭或没有来源时不附加任何文字。</p>
     */
    private PromptText sourceSelectionNote(LangchainPlanningRequest request) {
        boolean webSearchEnabled = request.getWebSearchEnabled() != null
                ? request.getWebSearchEnabled()
                : AgentContext.isWebSearchEnabled();
        List<String> webSearchSources = request.getWebSearchSources() != null
                ? request.getWebSearchSources()
                : AgentContext.getWebSearchSources();
        boolean smartRetrievalEnabled = request.getSmartRetrievalEnabled() != null
                ? request.getSmartRetrievalEnabled()
                : AgentContext.isSmartRetrievalEnabled();
        List<String> retrievalSources = request.getRetrievalSources() != null
                ? request.getRetrievalSources()
                : AgentContext.getRetrievalSources();

        List<String> lines = new ArrayList<>();
        List<String> cleanRetrieval = cleanSources(retrievalSources);
        if (smartRetrievalEnabled && !cleanRetrieval.isEmpty()) {
            lines.add("本轮允许使用的知识库来源：" + formatSourceList(cleanRetrieval, RETRIEVAL_SOURCE_NAMES)
                    + "；只允许检索上述来源，未列出的来源禁止调用。");
        }
        List<String> cleanWeb = cleanSources(webSearchSources);
        if (webSearchEnabled && !cleanWeb.isEmpty()) {
            lines.add("本轮允许使用的搜索来源：" + formatSourceList(cleanWeb, WEB_SEARCH_SOURCE_NAMES) + "。");
        }
        return PromptText.runtimeData(String.join("\n", lines));
    }

    private static List<String> cleanSources(List<String> sources) {
        List<String> result = new ArrayList<>();
        if (sources == null) {
            return result;
        }
        LinkedHashSet<String> seen = new LinkedHashSet<>();
        for (String source : sources) {
            if (source == null) {
                continue;
            }
            String value = source.trim();
            if (!value.isEmpty() && seen.add(value)) {
                result.add(value);
            }
        }
        return result;
    }

    private static String formatSourceList(List<String> sources, Map<String, String> knownNames) {
        List<String> items = new ArrayList<>();
        for (String source : sources) {
            String name = knownNames.get(source);
            items.add(name == null || name.isBlank() ? source : name + "（" + source + "）");
        }
        return String.join("、", items);
    }

    private ChatResponse chat(LangchainPlanningRequest request, int attempt, String phase, List<PromptMessage> snapshot) {
        AgentContext.StructuredOutputSpec spec = AgentContext.getStructuredOutputSpec();
        ChatRequest actual = preparation().request(ChatRequest.builder()
                .messages(snapshot.stream().map(PromptMessage::message).toList()).build(), snapshot, spec);
        beforePlanningModelCall(request, attempt, phase);
        return planningModel(request, attempt, phase).chat(actual);
    }

    private PlanningPromptPreparation preparation() {
        if (promptPreparation == null) throw new ModelSendBlockedException(ModelSendBlocked.PROMPT_SOURCE_MISSING,
                "规划正文准备组件未配置");
        return promptPreparation;
    }

    private ChatModel planningModel(LangchainPlanningRequest request, int attempt, String phase) {
        return stageModelExtension.bindCall(request.getModel(),
                () -> ModelCallIdentity.planning(request.getRunId(),
                        request.getPlanGeneration() == null ? 0 : Math.max(0, request.getPlanGeneration()),
                        attempt, phase));
    }

    private LangchainTodoPlan parseValidateTodoPlan(String raw,
                                                    PlanExecutionMode mode,
                                                    int maxTodos,
                                                    boolean expectedToolsEnabled) {
        JsonNode root = StructuredPlanningSupport.parseStructuredJson(objectMapper, raw);
        StructuredPlanningSupport.ValidationResult validation =
                StructuredPlanningSupport.validateTodoPlan(root, maxTodos, expectedToolsEnabled);
        if (!validation.valid()) {
            throw new StructuredPlanningSupport.StructuredPlanningException(
                    validation.category(), validation.message());
        }
        return LangchainTodoPlanParser.fromJsonRoot(root, mode, maxTodos);
    }

    /**
     * 向 {@link AgentContext} ThreadLocal 写入 structured output 配置。
     *
     * <p>这是连接 langchain planner 和 shared 层
     * {@code OpenRouterProviderRoutedChatModel} 的主要桥梁。
     * 后者不读取 LC4j 的 {@code ChatRequest.responseFormat()}，
     * 只从 ThreadLocal 读取 {@link AgentContext.StructuredOutputSpec}。
     *
     * @param structuredEnabled 是否启用（false 则清理 ThreadLocal）
     * @param schemaName        OpenRouter json_schema 的 name 字段（如 "todo_plan"）
     * @param strict            是否开启 strict 模式（强约束 JSON 输出格式）
     * @param schema            JSON Schema 定义（Map 结构）
     * @param request           用于提取 planning endpoint 名，决定 provider 参数策略
     */
    private void applyStructuredSpec(boolean structuredEnabled,
                                     String schemaName,
                                     boolean strict,
                                     java.util.Map<String, Object> schema,
                                     List<PromptVersionSource> sources,
                                     LangchainPlanningRequest request) {
        if (!structuredEnabled) {
            AgentContext.clearStructuredOutputSpec();
            return;
        }
        AgentContext.setStructuredOutputSpec(new AgentContext.StructuredOutputSpec(
                schemaName,
                strict,
                schema,
                structuredOutputSettings.requireProviderParameters(request.getPlanningEndpointName()),
                structuredOutputSettings.allowProviderFallbacks(),
                sources
        ));
    }

    /**
     * 解析最大 Todo 数量：取请求值（如果有效）与 Nacos 配置值的较小者。
     * 最终结果 clamp 到 [1, 50]。
     */
    private int resolveMaxTodos(Integer requested) {
        int configured = structuredOutputSettings.resolveMaxTodos(DEFAULT_MAX_TODOS);
        if (requested == null || requested <= 0) {
            return configured;
        }
        return Math.max(1, Math.min(requested, configured));
    }

    /**
     * 返回规划阶段的最大重试次数。
     *
     * <p>唯一配置键为
     * {@code agent.llm.runtime.planning.structured-output.max-attempts}；
     * 两条规划路径的 JSON schema 校验失败时都会重试，直到次数耗尽后抛出
     * {@code IllegalStateException("planning_retry_exhausted")}。</p>
     */
    private int resolvePlanningMaxAttempts() {
        return structuredOutputSettings.planningMaxAttempts(DEFAULT_MAX_ATTEMPTS);
    }

    private IllegalStateException planningRetryExhausted(
            StructuredPlanningSupport.StructuredPlanningException lastError) {
        return new IllegalStateException("planning_retry_exhausted:"
                + (lastError == null ? "unknown" : lastError.category() + ":" + lastError.getMessage()));
    }

    /**
     * 校验规划请求的必要字段。
     *
     * <p>缺少 ChatModel 或用户目标时直接抛 {@link IllegalArgumentException}，
     * 避免在后续 LLM 调用中出现难以定位的 NPE 或空输出。</p>
     */
    private void validate(LangchainPlanningRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("planning_request_required");
        }
        if (request.getModel() == null) {
            throw new IllegalArgumentException("planning_chat_model_required");
        }
        if (isBlank(request.getUserGoal())) {
            throw new IllegalArgumentException("planning_user_goal_required");
        }
    }

    /**
     * 将工具规范列表转为逗号分隔的工具名，用于注入 planning prompt。
     * 例如 {@code "searchIndex, getStockDaily, executePython"}。
     * 如果没有任何工具，返回字符串 {@code "none"}。
     */
    private String buildToolList(java.util.List<ToolSpecification> specifications) {
        if (specifications == null || specifications.isEmpty()) {
            return "none";
        }
        return specifications.stream()
                .map(ToolSpecification::name)
                .filter(name -> !isBlank(name))
                .distinct()
                .sorted()
                .collect(Collectors.joining(", "));
    }

    private boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }

    /** null 转为空串，避免下游出现 NullPointerException。 */
    private String nvl(String value) {
        return value == null ? "" : value;
    }

    /**
     * 恢复 planning 调用前的 structured output spec。
     * <p>如果之前为 null，调用 {@code clear} 而非 {@code set(null)}，
     * 因为 {@code AgentContext} 的 ThreadLocal 不支持 null 值。
     * 这与 legacy {@code TodoPlanner} 中的 save/restore 模式一致。
     */
    private void restoreStructuredOutputSpec(AgentContext.StructuredOutputSpec previousSpec) {
        if (previousSpec == null) {
            AgentContext.clearStructuredOutputSpec();
        } else {
            AgentContext.setStructuredOutputSpec(previousSpec);
        }
    }

    /**
     * 恢复 planning 调用前的 stage 标记。
     * <p>与 {@link #restoreStructuredOutputSpec} 同理，
     * null 值时调用 {@code clear} 而非 {@code set(null)}。
     */
    private void restoreStage(String previousStage) {
        if (previousStage == null || previousStage.isBlank()) {
            AgentContext.clearStage();
        } else {
            AgentContext.setStage(previousStage);
        }
    }

    private void restorePhase(String previousPhase) {
        if (previousPhase == null || previousPhase.isBlank()) AgentContext.clearPhase();
        else AgentContext.setPhase(previousPhase);
    }
}
