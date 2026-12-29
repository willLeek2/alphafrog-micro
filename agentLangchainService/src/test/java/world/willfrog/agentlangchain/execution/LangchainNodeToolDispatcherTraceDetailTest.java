package world.willfrog.agentlangchain.execution;

import world.willfrog.agentlangchain.support.LegacyRunPermissionFixture;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.service.tool.ToolExecutor;
import dev.langchain4j.service.tool.ToolProvider;
import dev.langchain4j.service.tool.ToolProviderRequest;
import dev.langchain4j.service.tool.ToolProviderResult;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.agent.platform.config.AgentLlmProperties;
import world.willfrog.agent.platform.config.StressTestProperties;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.agent.platform.display.ToolSummaryRefinerCoordinator;
import world.willfrog.agent.platform.service.AgentRunEventService;
import world.willfrog.agent.platform.service.AgentRunObservabilityService;
import world.willfrog.agent.platform.service.AgentRunTraceDetailWriter;
import world.willfrog.agent.platform.service.ToolTraceDetailIdContext;
import world.willfrog.agent.platform.tooljob.ToolJobDispatchStore;
import world.willfrog.agent.platform.workitem.NodeWorkItemIdentity;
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
import world.willfrog.agentlangchain.tools.LangchainRepeatedToolCallContext;
import world.willfrog.agentlangchain.tools.ToolRouterToolExecutor;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlocked;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlockedException;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 双池内联同步工具长期明细稳定编号的入口级测试。
 *
 * <p>走真实的派发器、{@code ToolRouterToolExecutor} 与 {@code ToolRouter} 链路，只替换工具实现、
 * 观测服务、事件服务与长期明细写入器，验证：</p>
 * <ul>
 *   <li>模型未给编号或拿到 {@code waitcall-<序号>}/{@code inlinecall-<序号>} 合成编号时，
 *       长期明细使用 {@link AgentRunTraceDetailWriter#stableInlineTraceId} 稳定编号，
 *       而执行请求编号、SSE 事件编号与观测轨迹编号仍保持原合成编号；</li>
 *   <li>同一运行内不同模型回合、调用序号或工具名得到不同稳定编号，相同输入重试编号不变；</li>
 *   <li>真实模型编号原样使用，不被稳定编号替换；</li>
 *   <li>调用抛异常后线程上下文被清理，同一线程紧接着的真实编号调用不会被残留编号覆盖；</li>
 *   <li>缺少分段身份时无法计算稳定编号也不抛异常，长期明细沿用原调用编号。</li>
 * </ul>
 */
class LangchainNodeToolDispatcherTraceDetailTest {

    private static final String RUN_ID = "run-trace-detail-1";
    private static final String USER_ID = "user-trace-detail-1";
    private static final NodeWorkItemIdentity SEGMENT =
            new NodeWorkItemIdentity(RUN_ID, 3, "todo-1", 1, 0);
    private static final String OK_JSON = "{\"ok\":true,\"data\":{}}";

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final Map<String, ToolExecutor> executors = new LinkedHashMap<>();
    private final List<String> observabilityTraceIds = new ArrayList<>();
    private final AtomicReference<String> toolExecutionToolCallId = new AtomicReference<>();

    private MarketDataTools marketDataTools;
    private FinanceMethodTools financeMethodTools;
    private LoadToolGuideTool loadToolGuideTool;
    private ToolResultCacheService cacheService;
    private AgentRunObservabilityService observabilityService;
    private AgentRunEventService eventService;
    private AgentRunTraceDetailWriter writer;
    private ToolSummaryRefinerCoordinator refiner;
    private LangchainNodeToolDispatcher dispatcher;

    @BeforeEach
    void setUp() {
        AgentContext.clear();
        AgentContext.setRunId(RUN_ID);
        AgentContext.setUserId(USER_ID);
        AgentContext.setPhase("dual_pool_node_execution");
        LangchainRepeatedToolCallContext.clear();

        marketDataTools = mock(MarketDataTools.class);
        financeMethodTools = mock(FinanceMethodTools.class);
        loadToolGuideTool = mock(LoadToolGuideTool.class);
        cacheService = mock(ToolResultCacheService.class);
        observabilityService = mock(AgentRunObservabilityService.class);
        eventService = mock(AgentRunEventService.class);
        writer = mock(AgentRunTraceDetailWriter.class);
        refiner = mock(ToolSummaryRefinerCoordinator.class);

        when(observabilityService.recordToolCall(any(), any(), any(), anyMap(), any(), anyLong(),
                anyBoolean(), anyBoolean(), anyBoolean(), any(), any(), anyLong(), anyLong(), any(),
                any(), any())).thenAnswer(invocation -> {
                    // 生产实现的观测 traceId 取自 AgentContext.toolCallId；这里同样返回它，
                    // 便于断言长期明细之外的写入系统仍拿到原来的调用编号。
                    String toolCallId = AgentContext.getToolCallId();
                    observabilityTraceIds.add(toolCallId);
                    return toolCallId;
                });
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
        when(marketDataTools.getStockInfo(anyString())).thenAnswer(inv -> {
            toolExecutionToolCallId.set(AgentContext.getToolCallId());
            return OK_JSON;
        });
        when(financeMethodTools.resolveFinanceMethods(anyString(), anyString())).thenAnswer(inv -> {
            toolExecutionToolCallId.set(AgentContext.getToolCallId());
            return OK_JSON;
        });
        when(loadToolGuideTool.loadToolGuide(anyString())).thenAnswer(inv -> {
            toolExecutionToolCallId.set(AgentContext.getToolCallId());
            return OK_JSON;
        });

        ToolRouter router = new ToolRouter(
                marketDataTools,
                mock(RagTools.class),
                mock(SearchTools.class),
                mock(PythonSandboxTools.class),
                mock(DatasetQueryTools.class),
                mock(MarketDbQueryTools.class),
                financeMethodTools,
                loadToolGuideTool,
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
        ReflectionTestUtils.setField(router, "toolSummaryRefinerCoordinator", refiner);
        ToolRouterToolExecutor routerExecutor = new ToolRouterToolExecutor(router, objectMapper,
                eventService, new LangchainToolConcurrencyThrottle(false, 20, 60),
                mock(ToolJobDispatchStore.class));
        for (String tool : List.of("getStockInfo", "resolveFinanceMethods", "loadToolGuide")) {
            executors.put(tool, routerExecutor);
        }
        dispatcher = new LangchainNodeToolDispatcher(toolProvider(), objectMapper);
    }

    @AfterEach
    void tearDown() {
        AgentContext.clear();
        LangchainRepeatedToolCallContext.clear();
        assertThat(ToolTraceDetailIdContext.current())
                .as("每个用例结束后不能残留长期明细线程上下文").isNull();
    }

    // ==================== a. 合成编号只替换长期明细 trace_id ====================

    static Stream<Arguments> syntheticCallIdCases() {
        return Stream.of(
                Arguments.of("waitcall-2", "waitcall-2", 1, 2, "getStockInfo",
                        "{\"tsCode\":\"600519.SH\"}"),
                Arguments.of(null, "inlinecall-4", 0, 4, "loadToolGuide",
                        "{\"topic\":\"python_sandbox\"}"),
                Arguments.of("", "inlinecall-5", 0, 5, "loadToolGuide",
                        "{\"topic\":\"dataset_manifest\"}"),
                Arguments.of("inlinecall-6", "inlinecall-6", 0, 6, "loadToolGuide",
                        "{\"topic\":\"advanced_market_data\"}"));
    }

    @ParameterizedTest
    @MethodSource("syntheticCallIdCases")
    void syntheticCallIdUsesStableTraceDetailIdAndKeepsOriginalWriteIds(
            String requestToolCallId,
            String expectedExecutionId,
            int modelTurn,
            int callIndex,
            String toolName,
            String argumentsJson) {
        NodeToolDispatcher.DispatchOutcome outcome = dispatcher.dispatchInline(
                new NodeToolDispatcher.InlineDispatchRequest(RUN_ID, SEGMENT, modelTurn, callIndex,
                        requestToolCallId, toolName, argumentsJson));

        assertThat(outcome).isInstanceOfSatisfying(NodeToolDispatcher.DispatchOutcome.Completed.class,
                completed -> assertThat(completed.output()).contains("\"ok\":true"));
        String expectedStableId = AgentRunTraceDetailWriter.stableInlineTraceId(
                SEGMENT, modelTurn, callIndex, toolName);
        assertThat(expectedStableId).isNotEqualTo(expectedExecutionId);

        verify(writer).writeToolCallText(eq(RUN_ID), eq(expectedStableId), any(OffsetDateTime.class),
                anyString(), eq(OK_JSON));
        verify(writer, never()).writeToolCall(anyString(), anyString(), any(), any(), any());
        assertThat(observabilityTraceIds)
                .as("现有观测轨迹 traceId 仍保持原执行请求编号").containsExactly(expectedExecutionId);
        verify(refiner).refineAsync(eq(RUN_ID), eq(expectedExecutionId), any(), any());
        assertThat(toolExecutionToolCallId.get())
                .as("ToolExecutionRequest.id 及执行期 AgentContext 仍保持原编号")
                .isEqualTo(expectedExecutionId);
        assertThat(startedEventToolCallIds()).containsExactly(expectedExecutionId);
    }

    // ==================== b. 稳定编号的区分与重试稳定性 ====================

    @Test
    void stableTraceDetailIdsDifferAcrossTurnsCallsToolsAndStayStableOnRetry() {
        dispatchInline(1, 0, null, "resolveFinanceMethods", "{\"query\":\"q1\",\"context\":\"c\"}");
        dispatchInline(2, 0, null, "resolveFinanceMethods", "{\"query\":\"q1\",\"context\":\"c\"}");
        dispatchInline(1, 1, null, "resolveFinanceMethods", "{\"query\":\"q1\",\"context\":\"c\"}");
        dispatchInline(1, 0, null, "loadToolGuide", "{\"topic\":\"t\"}");
        dispatchInline(1, 0, null, "resolveFinanceMethods", "{\"query\":\"q1\",\"context\":\"c\"}");

        List<String> ids = writtenTraceDetailIds(5);
        assertThat(ids.get(0)).isEqualTo(AgentRunTraceDetailWriter.stableInlineTraceId(
                SEGMENT, 1, 0, "resolveFinanceMethods"));
        assertThat(ids.get(1)).isEqualTo(AgentRunTraceDetailWriter.stableInlineTraceId(
                SEGMENT, 2, 0, "resolveFinanceMethods"));
        assertThat(ids.get(2)).isEqualTo(AgentRunTraceDetailWriter.stableInlineTraceId(
                SEGMENT, 1, 1, "resolveFinanceMethods"));
        assertThat(ids.get(3)).isEqualTo(AgentRunTraceDetailWriter.stableInlineTraceId(
                SEGMENT, 1, 0, "loadToolGuide"));
        assertThat(ids.get(4)).as("相同输入重试得到相同稳定编号").isEqualTo(ids.get(0));
        assertThat(new HashSet<>(ids.subList(0, 4)))
                .as("不同模型回合、调用序号或工具名得到不同稳定编号").hasSize(4);
    }

    // ==================== c. 真实模型编号原样使用 ====================

    @Test
    void realModelCallIdIsUsedAsIsForTraceDetail() {
        NodeToolDispatcher.DispatchOutcome outcome = dispatchInline(
                7, 3, "call-model-42", "resolveFinanceMethods", "{\"query\":\"q\",\"context\":\"c\"}");

        assertThat(outcome).isInstanceOf(NodeToolDispatcher.DispatchOutcome.Completed.class);
        verify(writer).writeToolCallText(eq(RUN_ID), eq("call-model-42"), any(OffsetDateTime.class),
                anyString(), eq(OK_JSON));
        assertThat("call-model-42").isNotEqualTo(AgentRunTraceDetailWriter.stableInlineTraceId(
                SEGMENT, 7, 3, "resolveFinanceMethods"));
        assertThat(observabilityTraceIds).containsExactly("call-model-42");
        assertThat(toolExecutionToolCallId.get()).isEqualTo("call-model-42");
        assertThat(startedEventToolCallIds()).containsExactly("call-model-42");
    }

    // ==================== d. 异常后线程上下文清理 ====================

    @Test
    void contextIsClearedAfterToolExceptionSoNextRealCallIdIsNotOverridden() {
        doThrow(new ModelSendBlockedException(ModelSendBlocked.PROMPT_SOURCE_MISSING, "repro"))
                .doAnswer(inv -> {
                    toolExecutionToolCallId.set(AgentContext.getToolCallId());
                    return OK_JSON;
                })
                .when(financeMethodTools).resolveFinanceMethods(anyString(), anyString());

        assertThatThrownBy(() -> dispatchInline(
                1, 0, "waitcall-0", "resolveFinanceMethods", "{\"query\":\"q\",\"context\":\"c\"}"))
                .isInstanceOf(ModelSendBlockedException.class);
        assertThat(ToolTraceDetailIdContext.current())
                .as("工具抛异常后线程上下文必须立即清理").isNull();
        verify(writer, never()).writeToolCallText(any(), any(), any(), any(), any());

        NodeToolDispatcher.DispatchOutcome outcome = dispatchInline(
                1, 1, "call-after-error", "resolveFinanceMethods", "{\"query\":\"q\",\"context\":\"c\"}");

        assertThat(outcome).isInstanceOf(NodeToolDispatcher.DispatchOutcome.Completed.class);
        String failedCallStableId = AgentRunTraceDetailWriter.stableInlineTraceId(
                SEGMENT, 1, 0, "resolveFinanceMethods");
        List<String> ids = writtenTraceDetailIds(1);
        assertThat(ids.get(0))
                .as("紧接着的真实编号调用不能被上次失败的稳定编号残留覆盖")
                .isEqualTo("call-after-error")
                .isNotEqualTo(failedCallStableId);
        assertThat(toolExecutionToolCallId.get()).isEqualTo("call-after-error");
        assertThat(ToolTraceDetailIdContext.current()).isNull();
    }

    // ==================== 缺少分段身份时安全回退 ====================

    @Test
    void missingSegmentFallsBackToOriginalTraceIdWithoutFailing() {
        NodeToolDispatcher.DispatchOutcome outcome = dispatcher.dispatchInline(
                new NodeToolDispatcher.InlineDispatchRequest(RUN_ID, null, 1, 0,
                        "waitcall-3", "resolveFinanceMethods", "{\"query\":\"q\",\"context\":\"c\"}"));

        assertThat(outcome).isInstanceOf(NodeToolDispatcher.DispatchOutcome.Completed.class);
        verify(writer).writeToolCallText(eq(RUN_ID), eq("waitcall-3"), any(OffsetDateTime.class),
                anyString(), eq(OK_JSON));
        assertThat(observabilityTraceIds).containsExactly("waitcall-3");
        assertThat(toolExecutionToolCallId.get()).isEqualTo("waitcall-3");
        assertThat(startedEventToolCallIds()).containsExactly("waitcall-3");
    }

    // ==================== 测试脚手架 ====================

    private NodeToolDispatcher.DispatchOutcome dispatchInline(int modelTurn,
                                                              int callIndex,
                                                              String toolCallId,
                                                              String toolName,
                                                              String argumentsJson) {
        return dispatcher.dispatchInline(new NodeToolDispatcher.InlineDispatchRequest(
                RUN_ID, SEGMENT, modelTurn, callIndex, toolCallId, toolName, argumentsJson));
    }

    private List<String> writtenTraceDetailIds(int expectedCalls) {
        ArgumentCaptor<String> traceIds = ArgumentCaptor.forClass(String.class);
        verify(writer, times(expectedCalls)).writeToolCallText(eq(RUN_ID), traceIds.capture(),
                any(OffsetDateTime.class), any(), any());
        return traceIds.getAllValues();
    }

    private List<String> startedEventToolCallIds() {
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> payloads = ArgumentCaptor.forClass(Map.class);
        verify(eventService, atLeastOnce()).append(eq(RUN_ID), eq(USER_ID),
                eq("TOOL_CALL_STARTED"), payloads.capture());
        return payloads.getAllValues().stream()
                .map(payload -> String.valueOf(payload.get("tool_call_id")))
                .toList();
    }

    /** 工具目录：按名字取执行器，与生产目录的取法一致。 */
    private ObjectProvider<ToolProvider> toolProvider() {
        ToolProvider provider = new ToolProvider() {
            @Override
            public ToolProviderResult provideTools(ToolProviderRequest request) {
                Map<ToolSpecification, ToolExecutor> map = new LinkedHashMap<>();
                executors.forEach((name, executor) -> map.put(
                        ToolSpecification.builder().name(name).build(), executor));
                return new ToolProviderResult(map);
            }
        };
        return new ObjectProvider<>() {
            @Override
            public ToolProvider getObject() {
                return provider;
            }

            @Override
            public ToolProvider getObject(Object... args) {
                return provider;
            }

            @Override
            public ToolProvider getIfAvailable() {
                return provider;
            }

            @Override
            public ToolProvider getIfUnique() {
                return provider;
            }
        };
    }
}
