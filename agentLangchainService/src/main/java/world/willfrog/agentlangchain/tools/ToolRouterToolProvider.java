package world.willfrog.agentlangchain.tools;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.invocation.InvocationParameters;
import dev.langchain4j.service.tool.ToolExecutor;
import dev.langchain4j.service.tool.ToolProvider;
import dev.langchain4j.service.tool.ToolProviderRequest;
import dev.langchain4j.service.tool.ToolProviderResult;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import world.willfrog.agent.platform.capability.RunCapabilitySnapshot;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.agent.platform.form.FormArchitecture;
import world.willfrog.agent.platform.form.RootFormLock;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.mapper.AgentRunMapper;
import world.willfrog.agent.platform.service.AgentRunEventService;
import world.willfrog.agent.platform.service.AgentPromptService;
import world.willfrog.agentlangchain.execution.RootTreeCallBudget;
import world.willfrog.agent.platform.tooljob.ToolJobDispatchStore;
import world.willfrog.agent.tools.compaction.RereadToolHandler;
import world.willfrog.agent.tools.dataset.ListMyDataTool;
import world.willfrog.agent.tools.dataset.PromoteDatasetTool;
import world.willfrog.agent.tools.docs.LoadToolGuideTool;
import world.willfrog.agent.tools.market.MarketDataTools;
import world.willfrog.agent.tools.dataanalysis.DatasetQueryTools;
import world.willfrog.agent.tools.dataanalysis.MarketDbQueryTools;
import world.willfrog.agent.tools.python.PythonSandboxTools;
import world.willfrog.agent.tools.python.SandboxFileTools;
import world.willfrog.agent.tools.rag.RagTools;
import world.willfrog.agent.tools.router.ToolRouter;
import world.willfrog.agent.tools.search.SearchTools;
import world.willfrog.agentlangchain.config.LangchainToolConcurrencyThrottle;
import world.willfrog.agentlangchain.execution.PersistentSubAgentToolBridge;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static world.willfrog.agent.platform.service.AgentRunObservabilityService.PHASE_SUB_AGENT;

/**
 * LangChain4j（LC4j）{@link ToolProvider} 适配层：把内部 {@link ToolRouter} 工具目录暴露给
 * {@link dev.langchain4j.service.AiServices}，使模型在 tool loop 里看到的工具列表与 legacy 路径一致。
 *
 * <p>职责分工（与 {@link ToolRouterToolExecutor}、{@link ToolRouter} 的关系）：</p>
 * <ul>
 *   <li><b>本类</b>：决定「这次 AiService 调用里 LLM 能看见哪些工具」——生成
 *       {@link ToolSpecification} 列表，并为每个 spec 绑定同一个 {@link ToolRouterToolExecutor}；</li>
 *   <li>{@link ToolRouterToolExecutor}：模型选中某个 tool 后，把 JSON 参数解析并委托
 *       {@link ToolRouter#invokeWithMeta(String, Map)} 执行；</li>
 *   <li>{@link ToolRouter}：预算、trace、缓存、参数别名、业务工具分发（详见
 *       {@code ToolRouter.java} 的注释）。</li>
 * </ul>
 *
 * <p>工具路由的讲解要点已迁出，见
 * {@code agent-working-docs/code-review/phase2/agent-run-overall/tool-routing-interview-points.md}。</p>
 *
 * <p>调用路径：</p>
 * <ol>
 *   <li>{@link world.willfrog.agentlangchain.execution.LangchainTodoNodeExecutor} 构建 AiServices 时
 *       注入 {@code ObjectProvider<ToolProvider>}（Spring Bean 为 {@link world.willfrog.agentlangchain.config.LangchainToolsConfiguration#langchainToolProvider}）；</li>
 *   <li>每次 LC4j 发起 chat 前，若 {@link #isDynamic()} 为 true，会调用 {@link #provideTools(ToolProviderRequest)}；</li>
 *   <li>{@link LangchainRunContextBridge} 把 {@link InvocationParameters} 里的 runId/userId 写回
 *       {@link AgentContext}，供后续 {@link ToolRouter} 记 observability；</li>
 *   <li>{@link ToolCatalogBuilder} 从 {@link MarketDataTools} 等 Bean 反射生成 spec，并按
 *       webSearch / codeInterpreter 开关过滤，再 {@code mergeCanonical} 合入
 *       advanced 行情工具规格（避免反射漏注册）；</li>
 *   <li>返回的 {@link ToolProviderResult} 中，所有 spec 共享一个 {@link ToolRouterToolExecutor} 实例。</li>
 * </ol>
 *
 * @see ToolRouterToolExecutor 工具执行委托
 * @see ToolCatalogBuilder run 级工具目录拼装
 * @see world.willfrog.agentlangchain.execution.LangchainTodoNodeExecutor AiServices 注入点
 * @see world.willfrog.agent.tools.router.ToolRouter 统一执行语义
 */
@RequiredArgsConstructor
public class ToolRouterToolProvider implements ToolProvider {

    private final ToolRouter toolRouter;
    private final MarketDataTools marketDataTools;
    private final RagTools ragTools;
    private final SearchTools searchTools;
    private final PythonSandboxTools pythonSandboxTools;
    private final DatasetQueryTools datasetQueryTools;
    private final MarketDbQueryTools marketDbQueryTools;
    private final ListMyDataTool listMyDataTool;
    private final PromoteDatasetTool promoteDatasetTool;
    private final LoadToolGuideTool loadToolGuideTool;
    private final RereadToolHandler rereadToolHandler;
    private final ObjectMapper objectMapper;
    /**
     * 事件服务，传递给 {@link ToolRouterToolExecutor} 用于发射 TOOL_CALL_STARTED / TOOL_CALL_FINISHED
     * SSE 事件（经 Redis pub-sub 推送）。
     */
    private final AgentRunEventService agentEventService;
    private final LangchainToolConcurrencyThrottle toolThrottle;
    private final ToolJobDispatchStore pythonSandboxDispatchStore;
    private final ObjectProvider<PersistentSubAgentToolBridge> subAgentBridge;
    private final AgentPromptService promptService;
    private final ToolExecutorPromptPreparation promptPreparation;
    private final AgentRunMapper agentRunMapper;
    private final RootTreeCallBudget rootTreeCallBudget;
    /** 技能形态六项文件工具实现；可空，为空时六项新工具不会进入目录。 */
    private final SandboxFileTools sandboxFileTools;

    /** 兼容装配缺少正文准备组件，托管执行入口会停止发送。 */
    public ToolRouterToolProvider(ToolRouter toolRouter, MarketDataTools marketDataTools, RagTools ragTools,
                                  SearchTools searchTools, PythonSandboxTools pythonSandboxTools, DatasetQueryTools datasetQueryTools,
                                  MarketDbQueryTools marketDbQueryTools, ListMyDataTool listMyDataTool, PromoteDatasetTool promoteDatasetTool,
                                  LoadToolGuideTool loadToolGuideTool, RereadToolHandler rereadToolHandler,
                                  ObjectMapper objectMapper, AgentRunEventService agentEventService,
                                  LangchainToolConcurrencyThrottle toolThrottle,
                                  ToolJobDispatchStore pythonSandboxDispatchStore,
                                  ObjectProvider<PersistentSubAgentToolBridge> subAgentBridge,
                                  AgentPromptService promptService) {
        this(toolRouter, marketDataTools, ragTools, searchTools, pythonSandboxTools, datasetQueryTools, marketDbQueryTools,
                listMyDataTool, promoteDatasetTool, loadToolGuideTool, rereadToolHandler, objectMapper,
                agentEventService, toolThrottle, pythonSandboxDispatchStore, subAgentBridge, promptService, null,
                null, null, null);
    }

    /** 保留旧调度器现有的独立构造调用点；生产构造由配置类传入持久子代理桥接。 */
    public ToolRouterToolProvider(ToolRouter toolRouter,
                                  MarketDataTools marketDataTools,
                                  RagTools ragTools,
                                  SearchTools searchTools,
                                  PythonSandboxTools pythonSandboxTools,
                                  DatasetQueryTools datasetQueryTools,
                                  MarketDbQueryTools marketDbQueryTools,
                                  ListMyDataTool listMyDataTool,
                                  PromoteDatasetTool promoteDatasetTool,
                                  LoadToolGuideTool loadToolGuideTool,
                                  RereadToolHandler rereadToolHandler,
                                  ObjectMapper objectMapper,
                                  AgentRunEventService agentEventService,
                                  LangchainToolConcurrencyThrottle toolThrottle,
                                  ToolJobDispatchStore pythonSandboxDispatchStore) {
        this(toolRouter, marketDataTools, ragTools, searchTools, pythonSandboxTools, datasetQueryTools, marketDbQueryTools,
                listMyDataTool, promoteDatasetTool, loadToolGuideTool, rereadToolHandler, objectMapper, agentEventService,
                toolThrottle, pythonSandboxDispatchStore, null, null);
    }

    /**
     * 为当前 LC4j 调用构建「工具名 → ToolExecutor」映射。
     *
     * <p>注意：所有 {@link ToolSpecification} 共用同一个 {@link ToolRouterToolExecutor}，
     * 真正按工具名分支的逻辑在 {@link ToolRouter} 内部，不在 Provider 层。</p>
     */
    @Override
    public ToolProviderResult provideTools(ToolProviderRequest request) {
        // 把 Pipeline / TodoNodeExecutor 放进 InvocationParameters 的 run 上下文同步到 AgentContext。
        LangchainRunContextBridge.apply(request);

        boolean webSearchEnabled = resolveBoolean(
                request.invocationParameters(),
                LangchainToolInvocationKeys.WEB_SEARCH_ENABLED,
                AgentContext.isWebSearchEnabled(),
                false
        );
        boolean codeInterpreterEnabled = resolveBoolean(
                request.invocationParameters(),
                LangchainToolInvocationKeys.CODE_INTERPRETER_ENABLED,
                true,
                true
        );
        boolean smartRetrievalEnabled = resolveSmartRetrievalEnabled(request.invocationParameters());
        List<String> retrievalSources = resolveSources(
                request.invocationParameters(),
                LangchainToolInvocationKeys.RETRIEVAL_SOURCES,
                AgentContext.getRetrievalSources()
        );
        // 智能检索开启但没有可用知识库来源时，知识库工具同样不暴露给模型。
        boolean retrievalToolsEnabled = smartRetrievalEnabled && !retrievalSources.isEmpty();
        String runId = AgentContext.getRunId();

        List<ToolSpecification> specifications = ToolCatalogBuilder.buildSpecifications(
                marketDataTools,
                ragTools,
                searchTools,
                pythonSandboxTools,
                datasetQueryTools,
                marketDbQueryTools,
                listMyDataTool,
                promoteDatasetTool,
                loadToolGuideTool,
                rereadToolHandler,
                webSearchEnabled,
                codeInterpreterEnabled,
                retrievalToolsEnabled,
                sandboxFileTools,
                resolveSkillWorkspaceEnabled(runId)
        );
        boolean subAgentEnabled = promptService != null && promptService.subAgentEnabled();
        PersistentSubAgentToolBridge bridge = !subAgentEnabled || subAgentBridge == null
                ? null : subAgentBridge.getIfAvailable();
        if (!subAgentEnabled
                || PHASE_SUB_AGENT.equals(AgentContext.getPhase())
                || (bridge != null && runId != null && !runId.isBlank() && bridge.isChildRun(runId))) {
            // 开关关闭或子代理阶段时，模型不应看到执行时会拒绝的子代理工具。
            specifications = specifications.stream()
                    .filter(spec -> !"spawnSubAgent".equals(spec.name())
                            && !"waitForSubAgent".equals(spec.name()))
                    .collect(Collectors.toCollection(java.util.ArrayList::new));
        }
        specifications = new java.util.ArrayList<>(MarketQueryVisibility.apply(specifications));
        String extJson = currentRunExt(runId);
        specifications = new java.util.ArrayList<>(AllowedToolsVisibility.apply(specifications, extJson, objectMapper));

        ToolExecutor executor = new ToolRouterToolExecutor(
                toolRouter, objectMapper, agentEventService, toolThrottle, pythonSandboxDispatchStore,
                promptPreparation, rootTreeCallBudget);
        Map<ToolSpecification, ToolExecutor> tools = new LinkedHashMap<>();
        for (ToolSpecification specification : specifications) {
            tools.put(specification, executor);
        }
        return ToolProviderResult.builder()
                .addAll(tools)
                .build();
    }

    /**
     * 声明为动态工具目录。
     *
     * <p>每次 AiService 调用前都会重新进入 {@link #provideTools}，
     * 这样 run 级开关（webSearch/codeInterpreter）和当前 AgentContext（runId/userId）
     * 才能实时生效，而不是进程启动时固定一份工具列表。</p>
     */
    @Override
    public boolean isDynamic() {
        return true;
    }

    /**
     * 解析布尔开关，三层优先级：InvocationParameters > AgentContext > 默认值。
     *
     * <p>设计意图：单元测试或无上下文调用时直接使用 invocation parameters；
     * 生产环境有 runId 时回退到 AgentContext 的开关值，参数未透传时也能跟随运行
     * 上下文获取当前值。</p>
     */
    /**
     * 按根运行读取锁定形态并换算技能形态文件工具开关：只有锁定的工具形态为技能形态才为 true；
     * 运行编号缺失、运行或根运行查不到、ext 严格解析失败、形态结构不可识别时都按 false 处理
     * （目录不展示六项新工具；执行入口的权限二次校验会另行失败关闭）。
     */
    private boolean resolveSkillWorkspaceEnabled(String runId) {
        if (runId == null || runId.isBlank() || agentRunMapper == null) {
            return false;
        }
        try {
            AgentRun run = agentRunMapper.findById(runId);
            if (run == null) {
                return false;
            }
            Map<String, Object> runExt = RunCapabilitySnapshot.parseExtStrict(run.getExt(), objectMapper);
            String rootRunId = RootFormLock.resolveRootRunId(
                    RootFormLock.parseExtNode(objectMapper, run.getExt()), runId);
            Map<String, Object> rootExt = runExt;
            if (!rootRunId.equals(runId)) {
                AgentRun root = agentRunMapper.findById(rootRunId);
                if (root == null) {
                    return false;
                }
                rootExt = RunCapabilitySnapshot.parseExtStrict(root.getExt(), objectMapper);
            }
            return FormArchitecture.MODE_SKILL_ON_DEMAND.equals(RootFormLock.lockedModeStrict(rootExt));
        } catch (RuntimeException failure) {
            return false;
        }
    }

    private String currentRunExt(String runId) {
        if (agentRunMapper == null || runId == null || runId.isBlank()) {
            return null;
        }
        AgentRun run = agentRunMapper.findById(runId);
        return run == null ? null : run.getExt();
    }

    private static boolean resolveBoolean(InvocationParameters parameters,
                                            String key,
                                            boolean contextFallback,
                                            boolean defaultValue) {
        if (parameters != null && parameters.containsKey(key)) {
            Boolean value = parameters.get(key);
            return value != null ? value : defaultValue;
        }
        if (AgentContext.getRunId() != null) {
            return contextFallback;
        }
        return defaultValue;
    }

    /** 智能检索开关优先级：InvocationParameters > AgentContext > 默认关闭。 */
    private static boolean resolveSmartRetrievalEnabled(InvocationParameters parameters) {
        if (parameters != null && parameters.containsKey(LangchainToolInvocationKeys.SMART_RETRIEVAL_ENABLED)) {
            Boolean value = parameters.get(LangchainToolInvocationKeys.SMART_RETRIEVAL_ENABLED);
            if (value != null) {
                return value;
            }
        }
        return AgentContext.isSmartRetrievalEnabled();
    }

    /** 解析来源清单，优先级与开关一致：InvocationParameters > AgentContext > 默认空清单。 */
    private static List<String> resolveSources(InvocationParameters parameters,
                                               String key,
                                               List<String> contextFallback) {
        if (parameters != null && parameters.containsKey(key)) {
            Object raw = parameters.get(key);
            if (raw != null) {
                if (raw instanceof java.util.Collection<?> collection) {
                    java.util.List<String> result = new java.util.ArrayList<>();
                    for (Object item : collection) {
                        if (item == null) {
                            continue;
                        }
                        String value = String.valueOf(item).trim();
                        if (!value.isEmpty()) {
                            result.add(value);
                        }
                    }
                    return result;
                }
                return List.of();
            }
        }
        return contextFallback == null ? List.of() : contextFallback;
    }
}
