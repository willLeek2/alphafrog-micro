package world.willfrog.agent.tools.router;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import world.willfrog.agent.platform.config.AgentLlmProperties;
import world.willfrog.agent.platform.config.StressTestProperties;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.agent.platform.service.AgentRunObservabilityService;
import world.willfrog.agent.platform.service.AgentLlmLocalConfigLoader;
import world.willfrog.agent.tools.compaction.RereadToolHandler;
import world.willfrog.agent.tools.dataset.ListMyDataTool;
import world.willfrog.agent.tools.docs.LoadToolGuideTool;
import world.willfrog.agent.tools.finance.FinanceMethodTools;
import world.willfrog.agent.tools.market.MarketDataTools;
import world.willfrog.agent.tools.dataanalysis.DatasetQueryTools;
import world.willfrog.agent.tools.dataanalysis.MarketDbQueryTools;
import world.willfrog.agent.tools.python.PythonSandboxTools;
import world.willfrog.agent.tools.rag.RagTools;
import world.willfrog.agent.tools.search.SearchTools;
import world.willfrog.agent.tools.support.ToolPromptTestFixture;
import world.willfrog.agent.platform.prompt.AgentPromptTextReader;

import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * D07 工具路由限流拒绝契约测试。
 *
 * <p>验证 {@link ToolRouter#invokeWithMeta} 在权重限流失败时的行为：</p>
 * <ul>
 *   <li>返回带 {@code throttleRejected=true} 的标准错误结果，error.code 为 TOOL_WEIGHT_LIMIT_EXCEEDED；</li>
 *   <li>不向 observability 写入 tool trace（不抬高 toolCalls / 不消耗预算）；</li>
 *   <li>只增加 {@code tool.call.throttle.rejected} counter，不记录 {@code tool.call} Timer；</li>
 *   <li>正常调用走成功路径；</li>
 *   <li>成功调用不产生限流拒绝计数；</li>
 *   <li>Router→cache scope 接线：user+run→{@code user:<id>}、仅 run→{@code run:<id>}、
 *       皆无→blank（由缓存层 fail-closed，Router 不得改写为 global）。</li>
 * </ul>
 */
class ToolRouterThrottleRejectionContractTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private AgentRunObservabilityService observabilityService;
    private SimpleMeterRegistry meterRegistry;
    private ToolResultCacheService cacheService;

    @BeforeEach
    void setUp() {
        AgentContext.setRunId("run-d07-1");
        AgentContext.setUserId("user-d07-1");
        observabilityService = mock(AgentRunObservabilityService.class);
        meterRegistry = new SimpleMeterRegistry();
        cacheService = mock(ToolResultCacheService.class);
    }

    @AfterEach
    void tearDown() {
        AgentContext.clear();
    }

    @Test
    void weightRejection_returnsThrottleRejectedWithoutObservabilityAndTimer() throws Exception {
        ToolWeightedLimitService limitService = mock(ToolWeightedLimitService.class);
        when(limitService.tryAcquire(eq("getStockInfo"), anyMap())).thenReturn(Optional.empty());
        when(limitService.previewEffectiveWeight(eq("getStockInfo"), anyMap())).thenReturn(6);

        ToolRouter router = createRouter(limitService);

        ToolRouter.ToolInvocationResult result = router.invokeWithMeta("getStockInfo", Map.of("tsCode", "000001.SZ"));

        // 结果语义
        assertFalse(result.isSuccess());
        assertTrue(result.isThrottleRejected());
        assertFalse(result.isExecuted());
        assertTrue(result.getWeightLimitWaitMillis() >= 0L);
        JsonNode root = objectMapper.readTree(result.getOutput());
        assertEquals("TOOL_WEIGHT_LIMIT_EXCEEDED", root.path("error").path("code").asText());
        assertEquals(6, root.path("error").path("details").path("effectiveWeight").asInt());

        // 未写入 observability
        verify(observabilityService, never()).recordToolCall(
                anyString(), anyString(), anyString(), anyMap(), anyString(), anyLong(), anyBoolean(),
                anyBoolean(), anyBoolean(), anyString(), anyString(), anyLong(), anyLong(), anyString(),
                any(), any()
        );

        // 拒绝计数器存在且为 1
        Counter counter = meterRegistry.find("tool.call.throttle.rejected")
                .tag("toolName", "getStockInfo")
                .tag("layer", "weight_limit")
                .counter();
        assertNotNull(counter, "应注册 tool.call.throttle.rejected counter");
        assertEquals(1.0, counter.count(), 0.0001, "拒绝计数器应只增加一次");

        // 该工具没有 tool.call Timer 记录
        Timer timer = meterRegistry.find("tool.call")
                .tag("toolName", "getStockInfo")
                .timer();
        assertNull(timer, "限流拒绝不应注册/记录 tool.call Timer");
    }

    @Test
    void weightRejection_usesPromptPolicyTextVerbatim() throws Exception {
        ToolWeightedLimitService limitService = mock(ToolWeightedLimitService.class);
        when(limitService.tryAcquire(eq("getStockInfo"), anyMap())).thenReturn(Optional.empty());
        when(limitService.previewEffectiveWeight(eq("getStockInfo"), anyMap())).thenReturn(6);

        // 生产路径：路由器注入了 ToolRouterPromptPreparation 时，拒绝正文必须从政策片段读取，
        // 而不是走 ToolRouter 内置的英文兜底文案。
        AgentPromptTextReader reader = ToolPromptTestFixture.reader();
        ToolRouter router = createRouter(limitService);
        org.springframework.test.util.ReflectionTestUtils.setField(router, "promptPreparation",
                new ToolRouterPromptPreparation(reader, objectMapper));

        ToolRouter.ToolInvocationResult result =
                router.invokeWithMeta("getStockInfo", Map.of("tsCode", "000001.SZ"));

        assertTrue(result.isThrottleRejected());
        JsonNode root = objectMapper.readTree(result.getOutput());
        assertEquals("TOOL_WEIGHT_LIMIT_EXCEEDED", root.path("error").path("code").asText());
        // 逐字比较政策正文；正文来自测试资源 prompt-fixtures/router-results/toolWeightLimitAdvice.json 的 body。
        assertEquals(routerResultBody("toolWeightLimitAdvice"), root.path("error").path("message").asText());
        assertEquals(6, root.path("error").path("details").path("effectiveWeight").asInt());

        // 证明生产路径确实按 fragment 名走了政策读取，而不是直接拼了内置兜底。
        verify(reader).read(any(AgentPromptTextReader.RootPrompts.class),
                eq(Map.of("toolWeightLimitAdvice", "toolWeightLimitAdvice")));
    }

    private String routerResultBody(String fragment) throws Exception {
        try (var stream = getClass().getResourceAsStream(
                "/prompt-fixtures/router-results/" + fragment + ".json")) {
            assertNotNull(stream, "测试资源缺失：" + fragment);
            return objectMapper.readTree(stream).path("body").asText();
        }
    }

    @Test
    void normalSuccess_recordsObservabilityAndTimerAndNoThrottleCounter() throws Exception {
        ToolWeightedLimitService limitService = mock(ToolWeightedLimitService.class);
        when(limitService.tryAcquire(eq("getStockInfo"), anyMap()))
                .thenReturn(Optional.of(ToolWeightedLimitService.WeightLease.noop()));

        String okJson = "{\"ok\":true,\"tool\":\"getStockInfo\",\"data\":{},\"error\":null}";
        when(cacheService.executeWithCache(eq("getStockInfo"), anyMap(), anyString(), any(Supplier.class)))
                .thenAnswer(inv -> {
                    Supplier<ToolResultCacheService.ToolExecutionOutcome> supplier = inv.getArgument(3);
                    ToolResultCacheService.ToolExecutionOutcome outcome = supplier.get();
                    return ToolResultCacheService.CachedToolCallResult.builder()
                            .result(outcome.getResult())
                            .observabilityResult(outcome.getResult())
                            .durationMs(outcome.getDurationMs())
                            .success(outcome.isSuccess())
                            .build();
                });

        ToolRouter router = createRouter(limitService);
        ToolRouter.ToolInvocationResult result = router.invokeWithMeta("getStockInfo", Map.of("tsCode", "000001.SZ"));

        assertTrue(result.isSuccess());
        assertFalse(result.isThrottleRejected());
        assertTrue(result.isExecuted());
        assertEquals(okJson, result.getOutput());

        // observability 被记录一次
        ArgumentCaptor<String> toolNameCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> displayNameCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> displaySummaryCaptor = ArgumentCaptor.forClass(String.class);
        verify(observabilityService).recordToolCall(
                eq("run-d07-1"), any(), toolNameCaptor.capture(), anyMap(), anyString(),
                anyLong(), eq(true), anyBoolean(), anyBoolean(), anyString(), anyString(), anyLong(), anyLong(), any(),
                displayNameCaptor.capture(), displaySummaryCaptor.capture()
        );
        assertEquals("getStockInfo", toolNameCaptor.getValue());
        assertEquals("股票基本信息", displayNameCaptor.getValue());
        assertEquals("股票基本信息完成", displaySummaryCaptor.getValue());

        // tool.call Timer 已记录
        Timer timer = meterRegistry.find("tool.call")
                .tag("toolName", "getStockInfo")
                .timer();
        assertNotNull(timer, "成功调用应注册 tool.call Timer");
        assertEquals(1, timer.count(), "Timer 应记录一次");

        // 拒绝计数器不存在
        Counter counter = meterRegistry.find("tool.call.throttle.rejected")
                .tag("toolName", "getStockInfo")
                .tag("layer", "weight_limit")
                .counter();
        assertNull(counter, "成功调用不应产生限流拒绝计数器");
    }

    @Test
    void capabilityDisabled_getEtfAdj_marksNotExecuted() throws Exception {
        ToolRouter router = createRouter(passingLimitService("getEtfAdj"));
        stubCachePassthrough("getEtfAdj");

        ToolRouter.ToolInvocationResult result = router.invokeWithMeta("getEtfAdj",
                Map.of("tsCode", "510300.SH", "startDate", "20240101", "endDate", "20240131"));

        assertFalse(result.isSuccess());
        assertFalse(result.isExecuted());
        assertFalse(result.isThrottleRejected());
        JsonNode root = objectMapper.readTree(result.getOutput());
        assertEquals("CAPABILITY_DISABLED", root.path("error").path("code").asText());
    }

    @Test
    void capabilityDisabled_searchWeb_marksNotExecuted() throws Exception {
        ToolRouter router = createRouter(passingLimitService("searchWeb"));

        ToolRouter.ToolInvocationResult result = router.invokeWithMeta("searchWeb", Map.of("query", "foo"));

        assertFalse(result.isSuccess());
        assertFalse(result.isExecuted());
        JsonNode root = objectMapper.readTree(result.getOutput());
        assertEquals("CAPABILITY_DISABLED", root.path("error").path("code").asText());
    }

    // ── D07 Router→cache scope 接线反测：resolveScope 回归为 global 时此处应失败 ──

    @Test
    void cacheScope_userAndRunPresent_prefersUserScope() {
        // setUp 已同时设置 runId/userId：用户身份优先于 run
        ToolRouter router = createRouter(passingLimitService("getStockInfo"));
        stubCachePassthrough("getStockInfo");

        ToolRouter.ToolInvocationResult result = router.invokeWithMeta("getStockInfo", Map.of("tsCode", "000001.SZ"));

        assertTrue(result.isSuccess());
        assertEquals("user:user-d07-1", captureScopeFor("getStockInfo"));
    }

    @Test
    void cacheScope_onlyRunPresent_usesRunScope() {
        AgentContext.clear();
        AgentContext.setRunId("run-d07-anon");
        ToolRouter router = createRouter(passingLimitService("getStockInfo"));
        stubCachePassthrough("getStockInfo");

        router.invokeWithMeta("getStockInfo", Map.of("tsCode", "000001.SZ"));

        assertEquals("run:run-d07-anon", captureScopeFor("getStockInfo"));
    }

    @Test
    void cacheScope_noUserNoRun_permissionCheckFailsClosedBeforeCache() throws Exception {
        AgentContext.clear();
        ToolRouter router = createRouter(passingLimitService("getStockInfo"));
        stubCachePassthrough("getStockInfo");

        ToolRouter.ToolInvocationResult result = router.invokeWithMeta("getStockInfo", Map.of("tsCode", "000001.SZ"));

        // 没有运行上下文时读不到权限信息：权限二次校验失败关闭，不进入缓存层
        assertEquals(false, result.isExecuted());
        assertEquals("TOOL_PERMISSION_CHECK_UNAVAILABLE",
                new com.fasterxml.jackson.databind.ObjectMapper().readTree(result.getOutput())
                        .path("error").path("code").asText());
        verify(cacheService, never()).executeWithCache(anyString(), any(), anyString(), any());
    }

    private ToolWeightedLimitService passingLimitService(String toolName) {
        ToolWeightedLimitService limitService = mock(ToolWeightedLimitService.class);
        when(limitService.tryAcquire(eq(toolName), anyMap()))
                .thenReturn(Optional.of(ToolWeightedLimitService.WeightLease.noop()));
        return limitService;
    }

    private void stubCachePassthrough(String toolName) {
        when(cacheService.executeWithCache(eq(toolName), anyMap(), anyString(), any(Supplier.class)))
                .thenAnswer(inv -> {
                    Supplier<ToolResultCacheService.ToolExecutionOutcome> supplier = inv.getArgument(3);
                    ToolResultCacheService.ToolExecutionOutcome outcome = supplier.get();
                    return ToolResultCacheService.CachedToolCallResult.builder()
                            .result(outcome.getResult())
                            .observabilityResult(outcome.getResult())
                            .durationMs(outcome.getDurationMs())
                            .success(outcome.isSuccess())
                            .build();
                });
    }

    private String captureScopeFor(String toolName) {
        ArgumentCaptor<String> scopeCaptor = ArgumentCaptor.forClass(String.class);
        verify(cacheService).executeWithCache(eq(toolName), anyMap(), scopeCaptor.capture(), any(Supplier.class));
        return scopeCaptor.getValue();
    }

    private ToolRouter createRouter(ToolWeightedLimitService limitService) {
        MarketDataTools marketDataTools = mock(MarketDataTools.class);
        when(marketDataTools.getStockInfo(anyString())).thenReturn(
                "{\"ok\":true,\"tool\":\"getStockInfo\",\"data\":{},\"error\":null}");

        ToolRouter router = new ToolRouter(
                marketDataTools,
                mock(RagTools.class),
                mock(SearchTools.class),
                mock(PythonSandboxTools.class),
                mock(DatasetQueryTools.class), mock(MarketDbQueryTools.class),
                mock(FinanceMethodTools.class),
                mock(LoadToolGuideTool.class),
                mock(ListMyDataTool.class),
                llmPropertiesWithAllEnabled(),
                cacheService,
                mock(RereadToolHandler.class),
                observabilityService,
                objectMapper,
                meterRegistry,
                new StressTestProperties()
        );
        ToolRouterTestCaseSupport.installLegacyRun(router);
        // 非 final 依赖通过反射注入
        org.springframework.test.util.ReflectionTestUtils.setField(router, "toolWeightedLimitService", limitService);
        org.springframework.test.util.ReflectionTestUtils.setField(router, "budgetService", null);
        org.springframework.test.util.ReflectionTestUtils.setField(router, "localConfigLoader", null);
        return router;
    }

    private AgentLlmProperties llmPropertiesWithAllEnabled() {
        AgentLlmProperties properties = new AgentLlmProperties();
        AgentLlmProperties.Runtime runtime = new AgentLlmProperties.Runtime();
        AgentLlmProperties.Execution execution = new AgentLlmProperties.Execution();
        execution.setAdjFactorEnabled(false);
        runtime.setExecution(execution);
        properties.setRuntime(runtime);
        return properties;
    }
}
