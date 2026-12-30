package world.willfrog.agentlangchain.tools;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.agent.platform.tooljob.ToolJobDispatchStore;
import world.willfrog.agent.platform.service.AgentRunEventService;
import world.willfrog.agent.tools.router.ToolRouter;
import world.willfrog.agentlangchain.config.LangchainToolConcurrencyThrottle;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 本类检查执行器是否在工具执行后才累加防重计数。覆盖成功返回、权重限流拒绝、抛异常、能力关闭以及行情库不可用（executed 为 false）这些路径。
 */
@ExtendWith(MockitoExtension.class)
class ToolRouterToolExecutorRepeatGuardTest {

    private static final String TOOL = "getStockDaily";
    private static final Map<String, Object> ARGS = Map.of("tsCode", "000001.SZ", "startDate", "20240101");
    private static final String ARGS_JSON = "{\"tsCode\":\"000001.SZ\",\"startDate\":\"20240101\"}";

    @Mock
    private ToolRouter toolRouter;

    @Mock
    private AgentRunEventService eventService;

    @Mock
    private ToolJobDispatchStore pythonSandboxDispatchStore;

    private ObjectMapper objectMapper;
    private ToolRouterToolExecutor executor;

    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper();
        executor = new ToolRouterToolExecutor(toolRouter, objectMapper, eventService,
                new LangchainToolConcurrencyThrottle(false, 20, 60),
                pythonSandboxDispatchStore);
        AgentContext.setRunId("run-repeat-exec");
        AgentContext.setUserId("user-repeat-exec");
        LangchainRepeatedToolCallContext.clear();
    }

    @AfterEach
    void tearDown() {
        AgentContext.clear();
        LangchainRepeatedToolCallContext.clear();
    }

    @Test
    void successThenWeightRejectThenSuccess_countStaysOneUntilSecondSuccess() {
        ToolRouter.ToolInvocationResult ok = ToolRouter.ToolInvocationResult.builder()
                .output("{\"ok\":true}").success(true).build();
        ToolRouter.ToolInvocationResult rejected = ToolRouter.ToolInvocationResult.builder()
                .output("{\"ok\":false,\"error\":{\"code\":\"TOOL_WEIGHT_LIMIT_EXCEEDED\"}}")
                .success(false)
                .throttleRejected(true)
                .executed(false)
                .weightLimitWaitMillis(150L)
                .build();
        when(toolRouter.invokeWithMeta(eq(TOOL), anyMap())).thenReturn(ok, rejected, ok);

        ToolExecutionRequest request = request();
        executor.execute(request, null);
        assertEquals(1, storedRepeatCount());

        executor.execute(request, null);
        assertEquals(1, storedRepeatCount());

        executor.execute(request, null);
        assertEquals(2, storedRepeatCount());
    }

    @Test
    void thrownRuntimeException_incrementsRepeatCount() {
        when(toolRouter.invokeWithMeta(eq(TOOL), anyMap()))
                .thenThrow(new RuntimeException("API timeout"));

        executor.execute(request(), null);

        assertEquals(1, storedRepeatCount());
    }

    @Test
    void executedFalse_doesNotIncrementRepeatCount() {
        when(toolRouter.invokeWithMeta(eq(TOOL), anyMap()))
                .thenReturn(ToolRouter.ToolInvocationResult.builder()
                        .output("{\"ok\":false,\"error\":{\"code\":\"CAPABILITY_DISABLED\"}}")
                        .success(false)
                        .executed(false)
                        .build());

        executor.execute(request(), null);

        assertEquals(0, storedRepeatCount());
    }

    @Test
    void marketDbUnavailable_threeIdenticalCalls_doNotBlockAndDoNotIncrement() {
        String unavailable = "{\"ok\":false,\"error\":{\"code\":\"MARKET_DB_UNAVAILABLE\"}}";
        when(toolRouter.invokeWithMeta(eq(TOOL), anyMap()))
                .thenReturn(ToolRouter.ToolInvocationResult.builder()
                        .output(unavailable)
                        .success(false)
                        .executed(false)
                        .build());

        ToolExecutionRequest request = request();
        String first = executor.execute(request, null);
        String second = executor.execute(request, null);
        String third = executor.execute(request, null);

        assertTrue(first.contains("MARKET_DB_UNAVAILABLE"));
        assertTrue(second.contains("MARKET_DB_UNAVAILABLE"));
        assertTrue(third.contains("MARKET_DB_UNAVAILABLE"));
        assertFalse(first.contains("REPEATED_TOOL_CALL"));
        assertFalse(second.contains("REPEATED_TOOL_CALL"));
        assertFalse(third.contains("REPEATED_TOOL_CALL"));
        assertEquals(0, storedRepeatCount());
        verify(toolRouter, times(3)).invokeWithMeta(eq(TOOL), anyMap());
    }

    @Test
    void writeStageUnexecutedCode_threeIdenticalCalls_doNotBlockAndDoNotIncrement() {
        String writeFailed = "{\"ok\":false,\"error\":{\"code\":\"WORKSPACE_BUSY\"}}";
        when(toolRouter.invokeWithMeta(eq(TOOL), anyMap()))
                .thenReturn(ToolRouter.ToolInvocationResult.builder()
                        .output(writeFailed)
                        .success(false)
                        .executed(false)
                        .build());

        ToolExecutionRequest request = request();
        String first = executor.execute(request, null);
        String second = executor.execute(request, null);
        String third = executor.execute(request, null);

        assertTrue(first.contains("WORKSPACE_BUSY"));
        assertTrue(second.contains("WORKSPACE_BUSY"));
        assertTrue(third.contains("WORKSPACE_BUSY"));
        assertFalse(first.contains("REPEATED_TOOL_CALL"));
        assertFalse(second.contains("REPEATED_TOOL_CALL"));
        assertFalse(third.contains("REPEATED_TOOL_CALL"));
        assertEquals(0, storedRepeatCount());
        verify(toolRouter, times(3)).invokeWithMeta(eq(TOOL), anyMap());
    }

    @Test
    void weightLimitReject_writesWaitMillisIntoFinishedParams() {
        when(toolRouter.invokeWithMeta(eq(TOOL), anyMap()))
                .thenReturn(ToolRouter.ToolInvocationResult.builder()
                        .output("{\"ok\":false,\"error\":{\"code\":\"TOOL_WEIGHT_LIMIT_EXCEEDED\"}}")
                        .success(false)
                        .throttleRejected(true)
                        .executed(false)
                        .weightLimitWaitMillis(150L)
                        .build());

        executor.execute(request(), null);

        ArgumentCaptor<Map<String, Object>> payloadCaptor = ArgumentCaptor.forClass(Map.class);
        verify(eventService).append(
                eq("run-repeat-exec"), eq("user-repeat-exec"), eq("TOOL_CALL_FINISHED"), payloadCaptor.capture());
        Map<String, Object> payload = payloadCaptor.getValue();
        assertEquals(150L, payload.get("weightLimitWaitMillis"));
        assertEquals(Boolean.TRUE, payload.get("rejected_by_throttle"));
        assertEquals("weight_limit", payload.get("throttle_layer"));
        @SuppressWarnings("unchecked")
        Map<String, Object> arguments = (Map<String, Object>) payload.get("arguments");
        assertEquals(150L, arguments.get("weightLimitWaitMillis"));
        assertEquals(0, storedRepeatCount());
    }

    @Test
    void unsetExecutedOnBuilder_countsAsExecuted() {
        assertTrue(ToolRouter.ToolInvocationResult.builder()
                .output("{\"ok\":true}").success(true).build().isExecuted());
        assertFalse(ToolRouter.ToolInvocationResult.builder()
                .output("{\"ok\":false}").success(false).executed(false).build().isExecuted());
    }

    private ToolExecutionRequest request() {
        return ToolExecutionRequest.builder()
                .id("tc-repeat")
                .name(TOOL)
                .arguments(ARGS_JSON)
                .build();
    }

    /** 已写入防重上下文的次数 = 下次预览次数减 1。 */
    private int storedRepeatCount() {
        return LangchainRepeatedToolCallGuard.beforeInvokeFacts(TOOL, ARGS, objectMapper).count() - 1;
    }
}
