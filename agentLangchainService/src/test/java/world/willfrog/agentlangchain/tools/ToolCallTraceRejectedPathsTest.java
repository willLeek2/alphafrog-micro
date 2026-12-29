package world.willfrog.agentlangchain.tools;

import world.willfrog.agentlangchain.support.LegacyRunPermissionFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.agent.platform.config.AgentLlmProperties;
import world.willfrog.agent.platform.config.StressTestProperties;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.agent.platform.exception.RunBudgetException;
import world.willfrog.agent.platform.service.AgentRunBudgetService;
import world.willfrog.agent.platform.service.AgentRunEventService;
import world.willfrog.agent.platform.service.AgentRunObservabilityService;
import world.willfrog.agent.platform.service.AgentRunTraceDetailWriter;
import world.willfrog.agent.platform.tooljob.ToolJobDispatchStore;
import world.willfrog.agent.platform.treebudget.PerToolCallBudgetStore;
import world.willfrog.agent.tools.compaction.RereadToolHandler;
import world.willfrog.agent.tools.dataanalysis.DatasetQueryTools;
import world.willfrog.agent.tools.dataanalysis.MarketDbQueryTools;
import world.willfrog.agent.tools.dataset.ListMyDataTool;
import world.willfrog.agent.tools.docs.LoadToolGuideTool;
import world.willfrog.agent.tools.finance.FinanceMethodTools;
import world.willfrog.agent.tools.market.MarketDataTools;
import world.willfrog.agent.tools.python.PythonSandboxTools;
import world.willfrog.agent.tools.rag.RagTools;
import world.willfrog.agent.tools.router.ToolResultCacheService;
import world.willfrog.agent.tools.router.ToolRouter;
import world.willfrog.agent.tools.search.SearchTools;
import world.willfrog.agentlangchain.config.LangchainToolConcurrencyThrottle;
import world.willfrog.agentlangchain.execution.RootTreeCallBudget;
import world.willfrog.agentlangchain.execution.ToolThrottleResult;

import java.util.Map;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 工具调用四类被拒绝路径不写运行轨迹长期明细的入口级测试。
 *
 * <p>四类路径：权重/并发限流拒绝（LC4j 信号量与权重层）、单工具预算耗尽（LC4j 层与 Router 层）、
 * 重复调用拦截、运行预算拒绝。同时核对既有 TOOL_CALL_FINISHED 事件仍照常产生。</p>
 */
class ToolCallTraceRejectedPathsTest {

    private static final String RUN_ID = "run-reject-1";
    private static final String USER_ID = "user-reject-1";

    private final ObjectMapper objectMapper = new ObjectMapper();
    private MarketDataTools marketDataTools;
    private SearchTools searchTools;
    private ToolResultCacheService cacheService;
    private AgentRunObservabilityService observabilityService;
    private AgentRunTraceDetailWriter writer;
    private AgentRunEventService eventService;
    private ToolJobDispatchStore dispatchStore;

    @BeforeEach
    void setUp() {
        AgentContext.clear();
        AgentContext.setRunId(RUN_ID);
        AgentContext.setUserId(USER_ID);
        AgentContext.setPhase("dual_pool_node_execution");
        LangchainRepeatedToolCallContext.clear();
        marketDataTools = mock(MarketDataTools.class);
        searchTools = mock(SearchTools.class);
        cacheService = mock(ToolResultCacheService.class);
        observabilityService = mock(AgentRunObservabilityService.class);
        writer = mock(AgentRunTraceDetailWriter.class);
        eventService = mock(AgentRunEventService.class);
        dispatchStore = mock(ToolJobDispatchStore.class);
        when(observabilityService.recordToolCall(any(), any(), any(), anyMap(), any(), anyLong(),
                anyBoolean(), anyBoolean(), anyBoolean(), any(), any(), anyLong(), anyLong(), any(),
                any(), any())).thenReturn("trace-reject-1");
        when(cacheService.executeWithCache(anyString(), anyMap(), anyString(), any(Supplier.class)))
                .thenAnswer(inv -> {
                    @SuppressWarnings("unchecked")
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

    @AfterEach
    void tearDown() {
        AgentContext.clear();
        LangchainRepeatedToolCallContext.clear();
    }

    private ToolRouter router() {
        ToolRouter router = new ToolRouter(
                marketDataTools,
                mock(RagTools.class),
                searchTools,
                mock(PythonSandboxTools.class),
                mock(DatasetQueryTools.class),
                mock(MarketDbQueryTools.class),
                mock(FinanceMethodTools.class),
                mock(LoadToolGuideTool.class),
                mock(ListMyDataTool.class),
                new AgentLlmProperties(),
                cacheService,
                mock(RereadToolHandler.class),
                observabilityService,
                objectMapper,
                new SimpleMeterRegistry(),
                new StressTestProperties()
        );
        LegacyRunPermissionFixture.install(router);
        ReflectionTestUtils.setField(router, "runTraceDetailWriter", writer);
        return router;
    }

    @Test
    void duplicateCallGuardBlockWritesNoTraceDetailAndStillEmitsFinishedEvent() {
        when(marketDataTools.getStockDaily(anyString(), anyString(), anyString(), anyString()))
                .thenReturn("{\"ok\":true,\"tool\":\"getStockDaily\",\"data\":{\"rows\":1}}");
        ToolRouterToolExecutor executor = new ToolRouterToolExecutor(router(), objectMapper, eventService,
                new LangchainToolConcurrencyThrottle(false, 20, 60), dispatchStore);
        ToolExecutionRequest request = ToolExecutionRequest.builder()
                .id("tc-dup")
                .name("getStockDaily")
                .arguments("{\"tsCode\":\"600519.SH\",\"startDate\":\"20260101\",\"endDate\":\"20260102\"}")
                .build();

        assertTrue(executor.executeWithResult(request, null).success());
        assertTrue(executor.executeWithResult(request, null).success());
        ToolRouterToolExecutor.InvocationResult blocked = executor.executeWithResult(request, null);

        assertFalse(blocked.success());
        assertTrue(blocked.output().contains("REPEATED_TOOL_CALL"));
        verify(writer, times(2)).writeToolCallText(eq(RUN_ID), eq("trace-reject-1"),
                any(), anyString(), anyString());
        verify(observabilityService, times(2)).recordToolCall(any(), any(), any(), anyMap(), any(),
                anyLong(), anyBoolean(), anyBoolean(), anyBoolean(), any(), any(), anyLong(), anyLong(),
                any(), any(), any());
        verify(marketDataTools, times(2)).getStockDaily(anyString(), anyString(), anyString(), anyString());
        // 重复拦截只发 FINISHED（第三次），不补发 STARTED；既有事件逻辑保持不变。
        verify(eventService, times(2)).append(eq(RUN_ID), eq(USER_ID), eq("TOOL_CALL_STARTED"), anyMap());
        ArgumentCaptor<Map<String, Object>> finishedCaptor = ArgumentCaptor.forClass(Map.class);
        verify(eventService, times(3)).append(eq(RUN_ID), eq(USER_ID), eq("TOOL_CALL_FINISHED"),
                finishedCaptor.capture());
        assertEquals(Boolean.FALSE, finishedCaptor.getAllValues().get(2).get("success"));
    }

    @Test
    void concurrencyThrottleRejectionWritesNoTraceDetailAndStillEmitsFinishedEvent() {
        LangchainToolConcurrencyThrottle throttle = mock(LangchainToolConcurrencyThrottle.class);
        when(throttle.tryAcquire("getStockInfo"))
                .thenReturn(ToolThrottleResult.timeout("getStockInfo", 10, 0));
        ToolRouterToolExecutor executor = new ToolRouterToolExecutor(router(), objectMapper, eventService,
                throttle, dispatchStore);
        ToolExecutionRequest request = ToolExecutionRequest.builder()
                .id("tc-concurrency")
                .name("getStockInfo")
                .arguments("{\"tsCode\":\"600519.SH\"}")
                .build();

        ToolRouterToolExecutor.InvocationResult result = executor.executeWithResult(request, null);

        assertFalse(result.success());
        assertTrue(result.output().contains("TOOL_WEIGHT_LIMIT_EXCEEDED"));
        verifyNoInteractions(writer);
        verifyNoInteractions(observabilityService);
        verifyNoInteractions(marketDataTools);
        ArgumentCaptor<Map<String, Object>> finishedCaptor = ArgumentCaptor.forClass(Map.class);
        verify(eventService).append(eq(RUN_ID), eq(USER_ID), eq("TOOL_CALL_FINISHED"),
                finishedCaptor.capture());
        assertEquals(Boolean.TRUE, finishedCaptor.getValue().get("rejected_by_throttle"));
        assertEquals("lc4j_semaphore", finishedCaptor.getValue().get("throttle_layer"));
    }

    @Test
    void lc4jPerToolBudgetExhaustionWritesNoTraceDetailAndStillEmitsFinishedEvent() {
        RootTreeCallBudget treeBudget = mock(RootTreeCallBudget.class);
        when(treeBudget.tryConsumePerTool(eq(RUN_ID), eq("searchWeb"), anyString()))
                .thenReturn(PerToolCallBudgetStore.Decision.EXCEEDED);
        ToolRouterToolExecutor executor = new ToolRouterToolExecutor(router(), objectMapper, eventService,
                new LangchainToolConcurrencyThrottle(false, 20, 60), dispatchStore, null, treeBudget);
        ToolExecutionRequest request = ToolExecutionRequest.builder()
                .id("tc-budget")
                .name("searchWeb")
                .arguments("{\"query\":\"q\"}")
                .build();

        ToolRouterToolExecutor.InvocationResult result = executor.executeWithResult(request, null);

        assertFalse(result.success());
        assertTrue(result.output().contains("TOOL_CALL_BUDGET_EXCEEDED"));
        verifyNoInteractions(writer);
        verifyNoInteractions(observabilityService);
        verifyNoInteractions(searchTools);
        ArgumentCaptor<Map<String, Object>> finishedCaptor = ArgumentCaptor.forClass(Map.class);
        verify(eventService).append(eq(RUN_ID), eq(USER_ID), eq("TOOL_CALL_FINISHED"),
                finishedCaptor.capture());
        assertEquals(0, finishedCaptor.getValue().get("creditsConsumed"));
    }

    @Test
    void runBudgetRejectionWritesNoTraceDetailAndStillEmitsFinishedEvent() {
        AgentRunBudgetService budgetService = mock(AgentRunBudgetService.class);
        doThrow(new RunBudgetException("tool_calls", 11, 10, false))
                .when(budgetService).checkBeforeToolCall();
        ToolRouter router = router();
        ReflectionTestUtils.setField(router, "budgetService", budgetService);
        ToolRouterToolExecutor executor = new ToolRouterToolExecutor(router, objectMapper, eventService,
                new LangchainToolConcurrencyThrottle(false, 20, 60), dispatchStore);
        ToolExecutionRequest request = ToolExecutionRequest.builder()
                .id("tc-run-budget")
                .name("getStockInfo")
                .arguments("{\"tsCode\":\"600519.SH\"}")
                .build();

        ToolRouterToolExecutor.InvocationResult result = executor.executeWithResult(request, null);

        assertFalse(result.success());
        JsonNode envelope = readTree(result.output());
        assertEquals("RUN_BUDGET_EXCEEDED", envelope.path("error").path("code").asText());
        verifyNoInteractions(writer);
        verifyNoInteractions(observabilityService);
        verifyNoInteractions(marketDataTools);
        ArgumentCaptor<Map<String, Object>> finishedCaptor = ArgumentCaptor.forClass(Map.class);
        verify(eventService).append(eq(RUN_ID), eq(USER_ID), eq("TOOL_CALL_FINISHED"),
                finishedCaptor.capture());
        assertEquals(Boolean.FALSE, finishedCaptor.getValue().get("success"));
    }

    private JsonNode readTree(String text) {
        try {
            return objectMapper.readTree(text);
        } catch (Exception e) {
            throw new AssertionError("输出不是合法 JSON: " + text, e);
        }
    }
}
