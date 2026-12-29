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
import world.willfrog.agent.platform.service.AgentRunEventService;
import world.willfrog.agent.platform.service.AgentRunObservabilityService;
import world.willfrog.agent.platform.service.AgentRunTraceDetailWriter;
import world.willfrog.agent.platform.tooljob.ToolJobDispatchStore;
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

import java.util.Map;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 工具执行器接入运行轨迹长期留存的补充测试：解析失败参数 raw 包装与写入服务异常隔离。
 */
class ToolRouterToolExecutorTraceWriteTest {

    private static final String RUN_ID = "run-exec-trace";
    private static final String USER_ID = "user-exec-trace";

    private final ObjectMapper objectMapper = new ObjectMapper();
    private MarketDataTools marketDataTools;
    private ToolResultCacheService cacheService;
    private AgentRunObservabilityService observabilityService;
    private AgentRunTraceDetailWriter writer;
    private AgentRunEventService eventService;

    @BeforeEach
    void setUp() {
        AgentContext.clear();
        AgentContext.setRunId(RUN_ID);
        AgentContext.setUserId(USER_ID);
        AgentContext.setPhase("dual_pool_node_execution");
        LangchainRepeatedToolCallContext.clear();
        marketDataTools = mock(MarketDataTools.class);
        cacheService = mock(ToolResultCacheService.class);
        observabilityService = mock(AgentRunObservabilityService.class);
        writer = mock(AgentRunTraceDetailWriter.class);
        eventService = mock(AgentRunEventService.class);
        when(observabilityService.recordToolCall(any(), any(), any(), anyMap(), any(), anyLong(),
                anyBoolean(), anyBoolean(), anyBoolean(), any(), any(), anyLong(), anyLong(), any(),
                any(), any())).thenReturn("trace-exec-1");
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

    private ToolRouterToolExecutor executor() {
        ToolRouter router = new ToolRouter(
                marketDataTools,
                mock(RagTools.class),
                mock(SearchTools.class),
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
        return new ToolRouterToolExecutor(router, objectMapper, eventService,
                new LangchainToolConcurrencyThrottle(false, 20, 60), mock(ToolJobDispatchStore.class));
    }

    @Test
    void unparseableArgumentsAreWrittenAsRawWrapperParams() throws Exception {
        String okJson = "{\"ok\":true,\"tool\":\"getStockInfo\",\"data\":{}}";
        when(marketDataTools.getStockInfo("")).thenReturn(okJson);
        ToolExecutionRequest request = ToolExecutionRequest.builder()
                .id("tc-raw-args")
                .name("getStockInfo")
                .arguments("not-json")
                .build();

        ToolRouterToolExecutor.InvocationResult result = executor().executeWithResult(request, null);

        assertTrue(result.success());
        ArgumentCaptor<String> paramsCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> outputCaptor = ArgumentCaptor.forClass(String.class);
        verify(writer).writeToolCallText(eq(RUN_ID), eq("trace-exec-1"), any(),
                paramsCaptor.capture(), outputCaptor.capture());
        JsonNode params = objectMapper.readTree(paramsCaptor.getValue());
        assertEquals("not-json", params.path("raw").asText(),
                "arguments 解析失败时用包装 raw 的参数写 TOOL_PARAMS");
        assertTrue(params.size() == 1);
        assertEquals(okJson, outputCaptor.getValue());
    }

    @Test
    void writerThrowableDoesNotAffectToolReturnExistingEventsOrTrace() throws Exception {
        String okJson = "{\"ok\":true,\"tool\":\"getStockInfo\",\"data\":{\"price\":10.5}}";
        when(marketDataTools.getStockInfo("600519.SH")).thenReturn(okJson);
        doThrow(new IllegalStateException("writer boom"))
                .when(writer).writeToolCallText(any(), any(), any(), any(), any());
        ToolExecutionRequest request = ToolExecutionRequest.builder()
                .id("tc-writer-error")
                .name("getStockInfo")
                .arguments("{\"tsCode\":\"600519.SH\"}")
                .build();

        ToolRouterToolExecutor.InvocationResult result = executor().executeWithResult(request, null);

        assertTrue(result.success());
        assertEquals(okJson, result.output());
        verify(observabilityService).recordToolCall(eq(RUN_ID), any(), eq("getStockInfo"), anyMap(),
                eq(okJson), anyLong(), eq(true), anyBoolean(), anyBoolean(), anyString(), anyString(),
                anyLong(), anyLong(), any(), any(), any());
        verify(eventService).append(eq(RUN_ID), eq(USER_ID), eq("TOOL_CALL_STARTED"), anyMap());
        verify(eventService).append(eq(RUN_ID), eq(USER_ID), eq("TOOL_CALL_FINISHED"), anyMap());
    }
}
