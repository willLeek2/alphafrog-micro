package world.willfrog.agent.tools.router;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.agent.platform.capability.UserCapabilities;
import world.willfrog.agent.platform.config.AgentLlmProperties;
import world.willfrog.agent.platform.config.StressTestProperties;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.mapper.AgentRunMapper;
import world.willfrog.agent.platform.service.AgentRunObservabilityService;
import world.willfrog.agent.platform.treebudget.PerToolCallBudgetStore;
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

import java.util.Map;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ToolRouterPerToolBudgetTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private ToolResultCacheService cacheService;

    @BeforeEach
    void setUp() {
        AgentContext.setRunId("run-budget-1");
        AgentContext.setUserId("user-budget-1");
        cacheService = mock(ToolResultCacheService.class);
        when(cacheService.executeWithCache(anyString(), anyMap(), anyString(), any(Supplier.class)))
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

    @AfterEach
    void tearDown() {
        AgentContext.clear();
    }

    @Test
    void exceededBudgetDoesNotExecuteAndSiblingToolStillRuns() throws Exception {
        SearchTools searchTools = mock(SearchTools.class);
        MarketDataTools marketDataTools = mock(MarketDataTools.class);
        when(marketDataTools.getStockInfo(anyString())).thenReturn("{\"ok\":true,\"tool\":\"getStockInfo\"}");
        PerToolCallBudgetStore store = mock(PerToolCallBudgetStore.class);
        when(store.tryConsume(anyString(), anyInt(), eq("searchWeb"), anyString(), anyInt()))
                .thenReturn(PerToolCallBudgetStore.Decision.EXCEEDED);
        when(store.tryConsume(anyString(), anyInt(), eq("getStockInfo"), anyString(), anyInt()))
                .thenReturn(PerToolCallBudgetStore.Decision.CONFIRMED);
        AgentRunMapper runMapper = mock(AgentRunMapper.class);
        AgentRun run = new AgentRun();
        run.setId("run-budget-1");
        run.setExt("{\"tool_call_budgets\":{\"searchWeb\":1,\"getStockInfo\":5},"
                + "\"default_tool_call_budget\":50,\"turn_generation\":1}");
        when(runMapper.findById("run-budget-1")).thenReturn(run);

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
                mock(AgentRunObservabilityService.class),
                objectMapper,
                new SimpleMeterRegistry(),
                new StressTestProperties()
        );
        ToolRouterTestCaseSupport.installLegacyRun(router);
        ReflectionTestUtils.setField(router, "perToolCallBudgetStore", store);
        ReflectionTestUtils.setField(router, "agentRunMapper", runMapper);

        ToolRouter.ToolInvocationResult exceeded = router.invokeWithMeta("searchWeb", Map.of("query", "q"));
        ToolRouter.ToolInvocationResult sibling = router.invokeWithMeta("getStockInfo", Map.of("tsCode", "000001.SZ"));

        assertFalse(exceeded.isExecuted());
        JsonNode exceededBody = objectMapper.readTree(exceeded.getOutput());
        assertEquals(UserCapabilities.TOOL_CALL_BUDGET_EXCEEDED, exceededBody.path("error").path("code").asText());
        assertTrue(sibling.isExecuted());
        verifyNoInteractions(searchTools);
        verify(marketDataTools).getStockInfo("000001.SZ");
        verify(store, never()).release(anyString(), anyInt(), eq("searchWeb"), anyString());
    }

    @Test
    void unexecutedCapabilityDisabledResultReleasesReservedPerToolBudgetOnce() throws Exception {
        SearchTools searchTools = mock(SearchTools.class);
        PerToolCallBudgetStore store = mock(PerToolCallBudgetStore.class);
        when(store.tryConsume(anyString(), anyInt(), eq("searchWeb"), anyString(), anyInt()))
                .thenReturn(PerToolCallBudgetStore.Decision.CONFIRMED,
                        PerToolCallBudgetStore.Decision.ALREADY_COUNTED);
        AgentRunMapper runMapper = mock(AgentRunMapper.class);
        AgentRun run = new AgentRun();
        run.setId("run-budget-1");
        run.setExt("{\"allowed_tools\":[\"searchWeb\"],\"tool_call_budgets\":{\"searchWeb\":2},"
                + "\"default_tool_call_budget\":50,\"turn_generation\":1}");
        when(runMapper.findById("run-budget-1")).thenReturn(run);
        AgentContext.clearWebSearchEnabled();

        ToolRouter router = new ToolRouter(
                mock(MarketDataTools.class),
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
                mock(AgentRunObservabilityService.class),
                objectMapper,
                new SimpleMeterRegistry(),
                new StressTestProperties()
        );
        ToolRouterTestCaseSupport.installLegacyRun(router);
        ReflectionTestUtils.setField(router, "perToolCallBudgetStore", store);
        ReflectionTestUtils.setField(router, "agentRunMapper", runMapper);

        ToolRouter.ToolInvocationResult result = router.invokeWithMeta("searchWeb", Map.of("query", "q"));

        assertFalse(result.isExecuted());
        JsonNode body = objectMapper.readTree(result.getOutput());
        assertEquals("CAPABILITY_DISABLED", body.path("error").path("code").asText());
        verifyNoInteractions(searchTools);
        verify(store, org.mockito.Mockito.times(2)).tryConsume(
                eq("run-budget-1"), eq(1), eq("searchWeb"),
                eq("per-tool:run-budget-1:1:searchWeb:anon"), eq(2));
        verify(store, org.mockito.Mockito.times(1)).release(
                "run-budget-1", 1, "searchWeb", "per-tool:run-budget-1:1:searchWeb:anon");
    }
}
