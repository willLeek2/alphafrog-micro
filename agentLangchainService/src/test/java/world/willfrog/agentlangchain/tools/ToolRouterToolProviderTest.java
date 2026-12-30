package world.willfrog.agentlangchain.tools;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.invocation.InvocationParameters;
import dev.langchain4j.service.tool.ToolExecutor;
import dev.langchain4j.service.tool.ToolProviderRequest;
import dev.langchain4j.service.tool.ToolProviderResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.agent.platform.config.AgentLlmProperties;
import world.willfrog.agent.platform.artifact.ToolOutputRefService;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.agent.platform.service.AgentRunEventService;
import world.willfrog.agent.platform.service.AgentPromptService;
import world.willfrog.agent.tools.compaction.RereadToolHandler;
import world.willfrog.agent.tools.dataset.DatasetRegistry;
import world.willfrog.agent.tools.dataset.DatasetWriter;
import world.willfrog.agent.tools.dataset.ListMyDataTool;
import world.willfrog.agent.tools.dataset.ManifestWriter;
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
import world.willfrog.agent.platform.capability.UserCapabilities;
import world.willfrog.agent.platform.capability.UserCapabilityResolver;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.mapper.AgentRunMapper;
import world.willfrog.alphafrogmicro.common.pojo.user.User;

import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ToolRouterToolProviderTest {

    @Mock
    private ToolRouter toolRouter;

    @Mock
    private AgentRunEventService eventService;

    @Mock
    private AgentPromptService promptService;

    private ToolRouterToolProvider provider;
    private ObjectMapper objectMapper;
    private MarketDataTools marketDataTools;
    private RagTools ragTools;
    private SearchTools searchTools;
    private PythonSandboxTools pythonSandboxTools;
    private DatasetQueryTools datasetQueryTools;
    private MarketDbQueryTools marketDbQueryTools;
    private ListMyDataTool listMyDataTool;
    private PromoteDatasetTool promoteDatasetTool;
    private LoadToolGuideTool loadToolGuideTool;
    private RereadToolHandler rereadToolHandler;

    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper();
        marketDataTools = new MarketDataTools(
                mock(DatasetWriter.class),
                mock(DatasetRegistry.class),
                mock(ManifestWriter.class),
                null,
                new AgentLlmProperties(),
                objectMapper
        );
        ragTools = new RagTools(objectMapper);
        searchTools = new SearchTools(objectMapper);
        pythonSandboxTools = new PythonSandboxTools(objectMapper);
        datasetQueryTools = new DatasetQueryTools(objectMapper);
        marketDbQueryTools = new MarketDbQueryTools(objectMapper);
        listMyDataTool = new ListMyDataTool(objectMapper);
        promoteDatasetTool = new PromoteDatasetTool(objectMapper);
        loadToolGuideTool = new LoadToolGuideTool(objectMapper);
        rereadToolHandler = new RereadToolHandler(mock(ToolOutputRefService.class), objectMapper);

        provider = new ToolRouterToolProvider(
                toolRouter,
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
                objectMapper,
                eventService,
                new LangchainToolConcurrencyThrottle(false, 20, 60),
                mock(world.willfrog.agent.platform.tooljob.ToolJobDispatchStore.class),
                null,
                promptService
        );
        ReflectionTestUtils.setField(provider, "agentRunMapper", legacyRunMapper());
        AgentContext.setRunId("run-provider-test");
        lenient().when(promptService.subAgentEnabled()).thenReturn(true);
    }

    /** 没有 allowed_tools、没有 form_experiment 的旧形态运行替身：可见性校验按旧形态放行。 */
    private static AgentRunMapper legacyRunMapper() {
        AgentRunMapper mapper = mock(AgentRunMapper.class);
        lenient().when(mapper.findById(anyString())).thenAnswer(invocation -> {
            AgentRun run = new AgentRun();
            run.setId(invocation.getArgument(0));
            run.setExt("{}");
            return run;
        });
        return mapper;
    }

    @AfterEach
    void tearDown() {
        AgentContext.clear();
        LangchainDatasetRefContext.clear();
        LangchainRepeatedToolCallContext.clear();
    }

    @Test
    void provideTools_shouldExposeResolveFinanceMethodsAlways() {
        ToolProviderResult result = provider.provideTools(request(Map.of(
                LangchainToolInvocationKeys.WEB_SEARCH_ENABLED, false,
                LangchainToolInvocationKeys.CODE_INTERPRETER_ENABLED, false
        )));

        Set<String> toolNames = result.tools().keySet().stream()
                .map(ToolSpecification::name)
                .collect(Collectors.toSet());

        assertTrue(toolNames.contains("resolveFinanceMethods"),
                "resolveFinanceMethods is an advisory tool and must not depend on webSearch/codeInterpreter flags");
        assertNotNull(result.toolExecutorByName("resolveFinanceMethods"),
                "AiService must be able to execute a resolveFinanceMethods tool_call");
    }

    @Test
    void provideTools_shouldExposeSubAgentControlsForParentRun() {
        ToolProviderResult result = provider.provideTools(request(Map.of()));
        Set<String> toolNames = result.tools().keySet().stream()
                .map(ToolSpecification::name)
                .collect(Collectors.toSet());

        assertTrue(toolNames.contains("spawnSubAgent"));
        assertTrue(toolNames.contains("waitForSubAgent"));
        assertNotNull(result.toolExecutorByName("spawnSubAgent"));
        assertNotNull(result.toolExecutorByName("waitForSubAgent"));
    }

    @Test
    void provideTools_shouldFollowSubAgentFeatureToggleForEachModelCall() {
        when(promptService.subAgentEnabled()).thenReturn(false, true);

        Set<String> disabledNames = provider.provideTools(request(Map.of())).tools().keySet().stream()
                .map(ToolSpecification::name).collect(Collectors.toSet());
        assertFalse(disabledNames.contains("spawnSubAgent"));
        assertFalse(disabledNames.contains("waitForSubAgent"));

        Set<String> enabledNames = provider.provideTools(request(Map.of())).tools().keySet().stream()
                .map(ToolSpecification::name).collect(Collectors.toSet());
        assertTrue(enabledNames.contains("spawnSubAgent"));
        assertTrue(enabledNames.contains("waitForSubAgent"));
    }

    @Test
    void provideTools_shouldHideSubAgentControlsInsideChildPhase() {
        AgentContext.setPhase(world.willfrog.agent.platform.service.AgentRunObservabilityService.PHASE_SUB_AGENT);

        ToolProviderResult result = provider.provideTools(request(Map.of()));
        Set<String> toolNames = result.tools().keySet().stream()
                .map(ToolSpecification::name)
                .collect(Collectors.toSet());

        assertFalse(toolNames.contains("spawnSubAgent"));
        assertFalse(toolNames.contains("waitForSubAgent"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void persistentChildRunCannotSeeSubAgentControlsEvenOutsideLegacyChildPhase() {
        PersistentSubAgentToolBridge bridge = mock(PersistentSubAgentToolBridge.class);
        ObjectProvider<PersistentSubAgentToolBridge> bridgeProvider = mock(ObjectProvider.class);
        when(bridgeProvider.getIfAvailable()).thenReturn(bridge);
        AgentContext.setRunId("child-run-1");
        when(bridge.isChildRun("child-run-1")).thenReturn(true);
        ToolRouterToolProvider childProvider = new ToolRouterToolProvider(
                toolRouter, marketDataTools, ragTools, searchTools, pythonSandboxTools, datasetQueryTools, marketDbQueryTools,
                listMyDataTool, promoteDatasetTool, loadToolGuideTool, rereadToolHandler, objectMapper, eventService,
                new LangchainToolConcurrencyThrottle(false, 20, 60),
                mock(world.willfrog.agent.platform.tooljob.ToolJobDispatchStore.class),
                bridgeProvider, promptService);
        ReflectionTestUtils.setField(childProvider, "agentRunMapper", legacyRunMapper());

        Set<String> names = childProvider.provideTools(request(Map.of())).tools().keySet().stream()
                .map(ToolSpecification::name).collect(Collectors.toSet());

        assertFalse(names.contains("spawnSubAgent"));
        assertFalse(names.contains("waitForSubAgent"));
    }

    @Test
    void provideTools_shouldHideSearchWhenWebSearchDisabled() {
        ToolProviderResult result = provider.provideTools(request(Map.of(
                LangchainToolInvocationKeys.WEB_SEARCH_ENABLED, false,
                LangchainToolInvocationKeys.CODE_INTERPRETER_ENABLED, false
        )));

        Set<String> toolNames = result.tools().keySet().stream()
                .map(ToolSpecification::name)
                .collect(Collectors.toSet());

        assertFalse(toolNames.contains("searchWeb"));
        assertFalse(toolNames.contains("executePython"));
        assertTrue(toolNames.contains("getStockInfo"));
        assertFalse(toolNames.contains("checkParallelLimits"));
        assertFalse(toolNames.contains("ragSearch"), "智能检索默认关闭时不应暴露 ragSearch");
        assertFalse(toolNames.contains("loadDocument"), "智能检索默认关闭时不应暴露 loadDocument");
        assertTrue(toolNames.contains("listMyData"));
        assertTrue(toolNames.contains("rereadToolResult"));
    }

    @Test
    void provideTools_shouldExposeListMyDataEvenWhenSearchAndCodeInterpreterDisabled() {
        ToolProviderResult result = provider.provideTools(request(Map.of(
                LangchainToolInvocationKeys.WEB_SEARCH_ENABLED, false,
                LangchainToolInvocationKeys.CODE_INTERPRETER_ENABLED, false
        )));

        Set<String> toolNames = result.tools().keySet().stream()
                .map(ToolSpecification::name)
                .collect(Collectors.toSet());

        assertTrue(toolNames.contains("listMyData"),
                "listMyData is a run metadata tool and must not depend on webSearch/codeInterpreter flags");
        assertNotNull(result.toolExecutorByName("listMyData"),
                "AiService must be able to execute a listMyData tool_call instead of treating it as hallucinated");
        assertTrue(toolNames.contains("rereadToolResult"),
                "rereadToolResult is a rawRef metadata tool and must not depend on webSearch/codeInterpreter flags");
        assertNotNull(result.toolExecutorByName("rereadToolResult"),
                "AiService must be able to execute a rereadToolResult tool_call instead of treating it as hallucinated");
    }

    @Test
    void provideTools_shouldExposeParallelLimitToolAndDynamicBatchGuidance() {
        ToolProviderResult result = provider.provideTools(request(Map.of()));
        Map<String, ToolSpecification> specsByName = result.tools().keySet().stream()
                .collect(Collectors.toMap(ToolSpecification::name, specification -> specification));

        assertFalse(specsByName.containsKey("checkParallelLimits"));
        assertTrue(specsByName.containsKey("getTradingDaysSummary"));
        assertTrue(specsByName.containsKey("isTradingDay"));
        assertTrue(specsByName.get("getTradingDaysSummary").description().contains("YYYYMMDD"));
        assertTrue(specsByName.get("isTradingDay").description().contains("calendar_record_found"));
        assertTrue(specsByName.get("isTradingDay").description().contains("data.mode=batch"));
        assertTrue(specsByName.containsKey("rereadToolResult"));
        String rereadDescription = specsByName.get("rereadToolResult").description();
        assertTrue(rereadDescription.contains("rawRef"));
        assertTrue(rereadDescription.contains("keyword"));
        assertTrue(rereadDescription.contains("offset"));

        String dailyDescription = specsByName.get("getExchangeAssetDaily").description();
        assertFalse(dailyDescription.contains("checkParallelLimits"));
        assertFalse(dailyDescription.contains("默认最多2个"));
        assertFalse(dailyDescription.contains("默认最多3个"));
    }

    @Test
    void provideTools_shouldExposeOptionalToolsWhenEnabled() {
        ToolProviderResult result = provider.provideTools(request(Map.of(
                LangchainToolInvocationKeys.WEB_SEARCH_ENABLED, true,
                LangchainToolInvocationKeys.CODE_INTERPRETER_ENABLED, true
        )));

        Set<String> toolNames = result.tools().keySet().stream()
                .map(ToolSpecification::name)
                .collect(Collectors.toSet());

        assertTrue(toolNames.contains("searchWeb"));
        assertTrue(toolNames.contains("executePython"));
    }

    @Test
    void toolExecutor_shouldDelegateToToolRouter() {
        when(toolRouter.invokeWithMeta(eq("searchWeb"), anyMap()))
                .thenReturn(ToolRouter.ToolInvocationResult.builder()
                        .output("{\"ok\":true}")
                        .success(true)
                        .durationMs(1)
                        .build());

        ToolProviderResult result = provider.provideTools(request(Map.of(
                LangchainToolInvocationKeys.WEB_SEARCH_ENABLED, true
        )));

        ToolExecutor executor = result.toolExecutorByName("searchWeb");
        assertNotNull(executor);

        String output = executor.execute(
                ToolExecutionRequest.builder()
                        .name("searchWeb")
                        .arguments("{\"query\":\"512800\"}")
                        .build(),
                "memory-1"
        );

        assertEquals("{\"ok\":true}", output);
        verify(toolRouter).invokeWithMeta(eq("searchWeb"), eq(Map.of("query", "512800")));
    }

    @Test
    void toolExecutor_shouldAppendDatasetRetryHintForInvalidExecutePythonDataset() {
        LangchainDatasetRefContext.set(new java.util.LinkedHashMap<>(Map.of(
                "dataset-hs300", "/sandbox/input/dataset-hs300",
                "dataset-zz500", "/sandbox/input/dataset-zz500"
        )));
        when(toolRouter.invokeWithMeta(eq("executePython"), anyMap()))
                .thenReturn(ToolRouter.ToolInvocationResult.builder()
                        .output("{\"ok\":false,\"error\":{\"code\":\"TASK_FAILED\",\"message\":\"dataset_id directory not found\"}}")
                        .success(false)
                        .durationMs(1)
                        .build());

        ToolProviderResult result = provider.provideTools(request(Map.of(
                LangchainToolInvocationKeys.CODE_INTERPRETER_ENABLED, true
        )));

        ToolExecutor executor = result.toolExecutorByName("executePython");
        assertNotNull(executor);

        String output = executor.execute(
                ToolExecutionRequest.builder()
                        .name("executePython")
                        .arguments("{\"dataset_ids\":\"placeholder\",\"code\":\"print(1)\"}")
                        .build(),
                "memory-1"
        );

        assertTrue(output.contains("_retry_hint_"));
        assertTrue(output.contains("dataset-hs300"));
        assertTrue(output.contains("dataset-zz500"));
        assertTrue(output.contains("run-level"));
        assertTrue(output.contains("listMyData"));
        assertTrue(output.contains("dataset_ids"));
        assertTrue(output.contains("manifest_ids"));
        assertTrue(output.contains("Resolve them through listMyData instead of passing them directly."));
    }

    @Test
    void toolExecutor_shouldNotBlockRepeatedNonDatabaseToolCalls() {
        when(toolRouter.invokeWithMeta(eq("searchWeb"), anyMap()))
                .thenReturn(ToolRouter.ToolInvocationResult.builder()
                        .output("{\"ok\":true}")
                        .success(true)
                        .durationMs(1)
                        .build());

        ToolProviderResult result = provider.provideTools(request(Map.of(
                LangchainToolInvocationKeys.WEB_SEARCH_ENABLED, true
        )));
        ToolExecutor executor = result.toolExecutorByName("searchWeb");
        assertNotNull(executor);
        ToolExecutionRequest toolRequest = ToolExecutionRequest.builder()
                .name("searchWeb")
                .arguments("{\"query\":\"512800\",\"limit\":3}")
                .build();

        String first = executor.execute(toolRequest, "memory-1");
        String second = executor.execute(toolRequest, "memory-1");
        String third = executor.execute(toolRequest, "memory-1");

        assertEquals("{\"ok\":true}", first);
        assertEquals("{\"ok\":true}", second);
        assertEquals("{\"ok\":true}", third);
        verify(toolRouter, times(3)).invokeWithMeta(eq("searchWeb"), eq(Map.of("query", "512800", "limit", 3)));
    }

    @Test
    void toolExecutor_shouldWarnThenBlockRepeatedIdenticalDatabaseToolCalls() {
        when(toolRouter.invokeWithMeta(eq("getIndexDaily"), anyMap()))
                .thenReturn(ToolRouter.ToolInvocationResult.builder()
                        .output("{\"ok\":true}")
                        .success(true)
                        .durationMs(1)
                        .build());

        ToolProviderResult result = provider.provideTools(request(Map.of()));
        ToolExecutor executor = result.toolExecutorByName("getIndexDaily");
        assertNotNull(executor);
        ToolExecutionRequest toolRequest = ToolExecutionRequest.builder()
                .name("getIndexDaily")
                .arguments("{\"tsCode\":\"000300.SH\",\"startDateStr\":\"20250101\",\"endDateStr\":\"20250630\"}")
                .build();

        String first = executor.execute(toolRequest, "memory-1");
        String second = executor.execute(toolRequest, "memory-1");
        String third = executor.execute(toolRequest, "memory-1");

        assertEquals("{\"ok\":true}", first);
        assertTrue(second.contains("_retry_hint_"));
        assertTrue(second.contains("Do not call getIndexDaily again with identical arguments"));
        assertTrue(third.contains("\"code\":\"REPEATED_TOOL_CALL\""));
        assertTrue(third.contains("_retry_hint_"));
        verify(toolRouter, times(2)).invokeWithMeta(eq("getIndexDaily"), eq(Map.of(
                "tsCode", "000300.SH",
                "startDateStr", "20250101",
                "endDateStr", "20250630"
        )));
    }

    @Test
    void infoCollectionSnapshotHidesExecutePython() throws Exception {
        User user = new User();
        user.setRoleKey("info_collection");
        UserCapabilities caps = new UserCapabilityResolver(objectMapper, null, true, "")
                .resolve(user);
        AgentRun run = new AgentRun();
        run.setId("run-info");
        run.setExt(objectMapper.writeValueAsString(caps.toRunExtSnapshot()));
        AgentRunMapper mapper = mock(AgentRunMapper.class);
        when(mapper.findById("run-info")).thenReturn(run);
        AgentContext.setRunId("run-info");
        ToolRouterToolProvider filtered = new ToolRouterToolProvider(
                toolRouter, marketDataTools, ragTools, searchTools, pythonSandboxTools, datasetQueryTools,
                marketDbQueryTools, listMyDataTool, promoteDatasetTool, loadToolGuideTool, rereadToolHandler,
                objectMapper, eventService, new LangchainToolConcurrencyThrottle(false, 20, 60),
                mock(world.willfrog.agent.platform.tooljob.ToolJobDispatchStore.class),
                null, promptService, null, mapper, null, null);

        Set<String> names = filtered.provideTools(request(Map.of(
                LangchainToolInvocationKeys.WEB_SEARCH_ENABLED, true,
                LangchainToolInvocationKeys.CODE_INTERPRETER_ENABLED, true
        ))).tools().keySet().stream().map(ToolSpecification::name).collect(Collectors.toSet());

        assertFalse(names.contains("executePython"));
        assertFalse(names.contains("queryMarketDb"));
        assertTrue(names.contains("searchWeb"));
    }

    @Test
    void provideTools_shouldExposeRagToolsOnlyWhenSmartRetrievalEnabledWithSources() {
        ToolProviderResult enabled = provider.provideTools(request(Map.of(
                LangchainToolInvocationKeys.SMART_RETRIEVAL_ENABLED, true,
                LangchainToolInvocationKeys.RETRIEVAL_SOURCES, java.util.List.of("announcement")
        )));
        Set<String> enabledNames = enabled.tools().keySet().stream()
                .map(ToolSpecification::name).collect(Collectors.toSet());
        assertTrue(enabledNames.contains("ragSearch"));
        assertTrue(enabledNames.contains("loadDocument"));

        ToolProviderResult emptySources = provider.provideTools(request(Map.of(
                LangchainToolInvocationKeys.SMART_RETRIEVAL_ENABLED, true,
                LangchainToolInvocationKeys.RETRIEVAL_SOURCES, java.util.List.of()
        )));
        Set<String> emptyNames = emptySources.tools().keySet().stream()
                .map(ToolSpecification::name).collect(Collectors.toSet());
        assertFalse(emptyNames.contains("ragSearch"));
        assertFalse(emptyNames.contains("loadDocument"));

        ToolProviderResult disabledWithSources = provider.provideTools(request(Map.of(
                LangchainToolInvocationKeys.SMART_RETRIEVAL_ENABLED, false,
                LangchainToolInvocationKeys.RETRIEVAL_SOURCES, java.util.List.of("announcement")
        )));
        Set<String> disabledNames = disabledWithSources.tools().keySet().stream()
                .map(ToolSpecification::name).collect(Collectors.toSet());
        assertFalse(disabledNames.contains("ragSearch"));
    }

    @Test
    void provideTools_shouldPreferInvocationParametersOverAgentContextForSmartRetrieval() {
        AgentContext.setRunId("run-smart");
        AgentContext.setUserId("user-smart");
        AgentContext.setSmartRetrievalEnabled(false);
        AgentContext.setRetrievalSources(java.util.List.of());

        ToolProviderResult fromParameters = provider.provideTools(request(Map.of(
                LangchainToolInvocationKeys.SMART_RETRIEVAL_ENABLED, true,
                LangchainToolInvocationKeys.RETRIEVAL_SOURCES, java.util.List.of("research_report")
        )));
        Set<String> parameterNames = fromParameters.tools().keySet().stream()
                .map(ToolSpecification::name).collect(Collectors.toSet());
        assertTrue(parameterNames.contains("ragSearch"), "调用参数优先于线程上下文");
        assertTrue(parameterNames.contains("loadDocument"));

        AgentContext.setSmartRetrievalEnabled(true);
        AgentContext.setRetrievalSources(java.util.List.of("announcement"));
        ToolProviderResult fromContext = provider.provideTools(request(Map.of()));
        Set<String> contextNames = fromContext.tools().keySet().stream()
                .map(ToolSpecification::name).collect(Collectors.toSet());
        assertTrue(contextNames.contains("ragSearch"), "参数缺失时应回退到线程上下文");
        assertTrue(contextNames.contains("loadDocument"));

        ToolProviderResult disabledByParameters = provider.provideTools(request(Map.of(
                LangchainToolInvocationKeys.SMART_RETRIEVAL_ENABLED, false
        )));
        Set<String> disabledNames = disabledByParameters.tools().keySet().stream()
                .map(ToolSpecification::name).collect(Collectors.toSet());
        assertFalse(disabledNames.contains("ragSearch"), "调用参数显式关闭时覆盖线程上下文的开启值");
    }

    @Test
    void isDynamic_shouldBeTrue() {
        assertTrue(provider.isDynamic());
    }


    @Test
    void provideTools_exposesSkillFileToolsOnlyWhenRootExtLocksSkillMode() {
        AgentRunMapper runMapper = mock(AgentRunMapper.class);
        AgentRun skillRun = new AgentRun();
        skillRun.setId("run-skill");
        skillRun.setExt("{\"form_experiment\":{\"applied\":{\"mode\":\"SKILL_ON_DEMAND\"}},"
                + "\"allowed_tools\":[\"executePython\",\"searchWeb\",\"listFiles\",\"readFile\","
                + "\"writeFile\",\"editFile\",\"deleteFile\",\"grepFiles\",\"queryBusinessData\"]}");
        when(runMapper.findById("run-skill")).thenReturn(skillRun);
        AgentContext.setRunId("run-skill");
        ToolRouterToolProvider skillProvider = providerWithSandboxFileTools(runMapper, new SandboxFileTools(objectMapper));

        Set<String> skillNames = skillProvider.provideTools(request(Map.of())).tools().keySet().stream()
                .map(ToolSpecification::name).collect(Collectors.toSet());
        assertTrue(skillNames.containsAll(Set.of(
                "listFiles", "readFile", "writeFile", "editFile", "deleteFile", "grepFiles", "queryBusinessData")),
                "技能形态锁定且文件工具 Bean 存在时，六项文件工具与统一业务数据入口进入模型目录");
        assertFalse(skillNames.contains("getStockInfo"), "技能形态只暴露 allowed_tools 名单内的工具");

        AgentRun legacyRun = new AgentRun();
        legacyRun.setId("run-legacy");
        legacyRun.setExt("{\"allowed_tools\":[\"getStockInfo\"]}");
        when(runMapper.findById("run-legacy")).thenReturn(legacyRun);
        AgentContext.setRunId("run-legacy");

        Set<String> legacyNames = skillProvider.provideTools(request(Map.of())).tools().keySet().stream()
                .map(ToolSpecification::name).collect(Collectors.toSet());
        assertTrue(legacyNames.contains("getStockInfo"));
        assertFalse(legacyNames.contains("listFiles"), "旧形态即使注入文件工具 Bean 也不展示六项文件工具");
        assertFalse(legacyNames.contains("queryBusinessData"), "旧形态不展示统一业务数据入口");
    }

    private ToolRouterToolProvider providerWithSandboxFileTools(AgentRunMapper agentRunMapper,
                                                               SandboxFileTools sandboxFileTools) {
        return new ToolRouterToolProvider(
                toolRouter,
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
                objectMapper,
                eventService,
                new LangchainToolConcurrencyThrottle(false, 20, 60),
                mock(world.willfrog.agent.platform.tooljob.ToolJobDispatchStore.class),
                null,
                promptService,
                null,
                agentRunMapper,
                null,
                sandboxFileTools
        );
    }

    private static ToolProviderRequest request(Map<String, Object> params) {
        return ToolProviderRequest.builder()
                .userMessage(UserMessage.from("test"))
                .invocationContext(InvocationContext.builder()
                        .userMessage(UserMessage.from("test"))
                        .invocationParameters(InvocationParameters.from(params))
                        .timestampNow()
                        .build())
                .build();
    }
}
