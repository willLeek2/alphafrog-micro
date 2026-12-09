package world.willfrog.agent.tools.router;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import world.willfrog.agent.platform.config.AgentLlmProperties;
import world.willfrog.agent.platform.config.StressTestProperties;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.agent.platform.service.AgentRunObservabilityService;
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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 本类检查 ToolRouter 把行情库不可用信封组装成 executed=false，与能力关闭同类。
 */
class ToolRouterUnexecutedResultContractTest {

    private static final String UNAVAILABLE_JSON =
            "{\"ok\":false,\"tool\":\"queryMarketDb\",\"data\":{},"
                    + "\"error\":{\"code\":\"MARKET_DB_UNAVAILABLE\",\"message\":\"行情库查询连接没有装配\"}}";

    private final ObjectMapper objectMapper = new ObjectMapper();
    private ToolResultCacheService cacheService;

    @BeforeEach
    void setUp() {
        AgentContext.setRunId("run-unexecuted-1");
        AgentContext.setUserId("user-unexecuted-1");
        cacheService = mock(ToolResultCacheService.class);
        when(cacheService.executeWithCache(eq("queryMarketDb"), anyMap(), anyString(), any(Supplier.class)))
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
    void marketDbUnavailable_marksNotExecuted() throws Exception {
        MarketDbQueryTools marketDbQueryTools = mock(MarketDbQueryTools.class);
        when(marketDbQueryTools.queryMarketDb(anyString(), anyString())).thenReturn(UNAVAILABLE_JSON);

        ToolRouter router = new ToolRouter(
                mock(MarketDataTools.class),
                mock(RagTools.class),
                mock(SearchTools.class),
                mock(PythonSandboxTools.class),
                mock(DatasetQueryTools.class),
                marketDbQueryTools,
                mock(FinanceMethodTools.class),
                mock(LoadToolGuideTool.class),
                mock(ListMyDataTool.class),
                new PythonStaticPrecheckService(),
                llmPropertiesWithStaticPrecheckOff(),
                cacheService,
                mock(RereadToolHandler.class),
                mock(AgentRunObservabilityService.class),
                objectMapper,
                new SimpleMeterRegistry(),
                new StressTestProperties()
        );

        ToolRouter.ToolInvocationResult result = router.invokeWithMeta("queryMarketDb",
                Map.of("sql", "SELECT 1", "product_tier", "INTERACTIVE"));

        assertFalse(result.isSuccess());
        assertFalse(result.isExecuted());
        JsonNode root = objectMapper.readTree(result.getOutput());
        assertEquals("MARKET_DB_UNAVAILABLE", root.path("error").path("code").asText());
    }

    private AgentLlmProperties llmPropertiesWithStaticPrecheckOff() {
        AgentLlmProperties properties = new AgentLlmProperties();
        AgentLlmProperties.Runtime runtime = new AgentLlmProperties.Runtime();
        AgentLlmProperties.Execution execution = new AgentLlmProperties.Execution();
        execution.setStaticPrecheckEnabled(false);
        runtime.setExecution(execution);
        properties.setRuntime(runtime);
        return properties;
    }
}
