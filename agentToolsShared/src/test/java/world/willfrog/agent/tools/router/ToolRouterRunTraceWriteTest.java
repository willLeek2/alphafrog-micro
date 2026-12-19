package world.willfrog.agent.tools.router;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.agent.platform.artifact.RawPayloadLocator;
import world.willfrog.agent.platform.artifact.ToolOutputReadResult;
import world.willfrog.agent.platform.artifact.ToolOutputRefService;
import world.willfrog.agent.platform.config.AgentLlmProperties;
import world.willfrog.agent.platform.config.StressTestProperties;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.agent.platform.display.ToolSummaryRefinerCoordinator;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.exception.RunBudgetException;
import world.willfrog.agent.platform.mapper.AgentRunMapper;
import world.willfrog.agent.platform.service.AgentLlmLocalConfigLoader;
import world.willfrog.agent.platform.service.AgentRunBudgetService;
import world.willfrog.agent.platform.service.AgentRunObservabilityService;
import world.willfrog.agent.platform.service.AgentRunTraceDetailWriter;
import world.willfrog.agent.platform.service.ToolTraceDetailIdContext;
import world.willfrog.agent.platform.treebudget.PerToolCallBudgetStore;
import world.willfrog.agent.tools.compaction.RereadToolHandler;
import world.willfrog.agent.tools.compaction.ToolOutputCompactionService;
import world.willfrog.agent.tools.dataanalysis.DatasetQueryTools;
import world.willfrog.agent.tools.dataanalysis.MarketDbQueryTools;
import world.willfrog.agent.tools.dataset.ListMyDataTool;
import world.willfrog.agent.tools.docs.LoadToolGuideTool;
import world.willfrog.agent.tools.finance.FinanceMethodTools;
import world.willfrog.agent.tools.market.MarketDataTools;
import world.willfrog.agent.tools.python.PythonSandboxTools;
import world.willfrog.agent.tools.rag.RagTools;
import world.willfrog.agent.tools.search.SearchTools;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 同步工具入口运行轨迹长期留存挂接测试。
 *
 * <p>覆盖：成功/失败结果都写、原始参数与完整输出、一次提交与 traceId/occurredAt、
 * 压缩缓存命中后台读取 rawRef、四类拒绝路径不写、写入服务异常不影响工具返回和现有轨迹。</p>
 */
class ToolRouterRunTraceWriteTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    private MarketDataTools marketDataTools;
    private SearchTools searchTools;
    private AgentRunObservabilityService observabilityService;
    private ToolResultCacheService cacheService;
    private AgentRunTraceDetailWriter writer;
    private ToolOutputRefService toolOutputRefService;

    @BeforeEach
    void setUp() {
        AgentContext.clear();
        AgentContext.setRunId("run-sync-1");
        AgentContext.setUserId("user-sync-1");
        AgentContext.setPhase("dual_pool_node_execution");
        marketDataTools = mock(MarketDataTools.class);
        searchTools = mock(SearchTools.class);
        observabilityService = mock(AgentRunObservabilityService.class);
        cacheService = mock(ToolResultCacheService.class);
        writer = mock(AgentRunTraceDetailWriter.class);
        toolOutputRefService = mock(ToolOutputRefService.class);
        when(observabilityService.recordToolCall(any(), any(), any(), anyMap(), any(), anyLong(),
                anyBoolean(), anyBoolean(), anyBoolean(), any(), any(), anyLong(), anyLong(), any(),
                any(), any())).thenReturn("trace-sync-1");
    }

    @AfterEach
    void tearDown() {
        AgentContext.clear();
    }

    private ToolRouter router(ToolResultCacheService cache) {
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
                cache,
                mock(RereadToolHandler.class),
                observabilityService,
                objectMapper,
                new SimpleMeterRegistry(),
                new StressTestProperties()
        );
        ReflectionTestUtils.setField(router, "runTraceDetailWriter", writer);
        ReflectionTestUtils.setField(router, "toolOutputRefService", toolOutputRefService);
        return router;
    }

    /** 让 mock 缓存层按未命中回源执行真实路由器，返回结果直通观测与模型。 */
    private void passThroughCache(ToolResultCacheService cache) {
        when(cache.executeWithCache(anyString(), anyMap(), anyString(), any(Supplier.class)))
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

    @Test
    void successfulToolWritesOriginalParamsAndFullOutputInOneSubmission() throws Exception {
        String okJson = "{\"ok\":true,\"tool\":\"getStockInfo\",\"data\":{\"ts_code\":\"600519.SH\"}}";
        when(marketDataTools.getStockInfo("600519.SH")).thenReturn(okJson);
        passThroughCache(cacheService);

        OffsetDateTime before = OffsetDateTime.now(ZoneOffset.UTC);
        ToolRouter.ToolInvocationResult result = router(cacheService).invokeWithMeta(
                "getStockInfo", Map.of("tsCode", "600519.SH"));
        OffsetDateTime after = OffsetDateTime.now(ZoneOffset.UTC);

        assertTrue(result.isSuccess());
        assertEquals(okJson, result.getOutput());

        ArgumentCaptor<OffsetDateTime> occurredCaptor = ArgumentCaptor.forClass(OffsetDateTime.class);
        ArgumentCaptor<String> paramsCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> outputCaptor = ArgumentCaptor.forClass(String.class);
        verify(writer).writeToolCallText(eq("run-sync-1"), eq("trace-sync-1"),
                occurredCaptor.capture(), paramsCaptor.capture(), outputCaptor.capture());
        verify(writer, never()).writeToolCall(anyString(), anyString(), any(), any(), any());

        JsonNode params = objectMapper.readTree(paramsCaptor.getValue());
        assertEquals("600519.SH", params.path("tsCode").asText());
        assertFalse(params.has("weightLimitWaitMillis"), "TOOL_PARAMS 必须是 invokeWithMeta 原始参数，不含观测诊断字段");
        assertEquals(okJson, outputCaptor.getValue(), "TOOL_OUTPUT 使用 observabilityResult 完整原文");
        OffsetDateTime occurred = occurredCaptor.getValue();
        assertFalse(occurred.isBefore(before), "occurredAt 不早于调用开始");
        assertFalse(occurred.isAfter(after), "occurredAt 不晚于调用完成之后的时刻");

        // 现有观测轨迹仍使用带诊断字段的 observed 参数，行为不变。
        ArgumentCaptor<Map<String, Object>> observedCaptor = ArgumentCaptor.forClass(Map.class);
        verify(observabilityService).recordToolCall(eq("run-sync-1"), any(), eq("getStockInfo"),
                observedCaptor.capture(), eq(okJson), anyLong(), eq(true), anyBoolean(), anyBoolean(),
                anyString(), anyString(), anyLong(), anyLong(), isNull(), any(), any());
        assertTrue(observedCaptor.getValue().containsKey("weightLimitWaitMillis"));
        assertEquals("600519.SH", observedCaptor.getValue().get("tsCode"));
    }

    @Test
    void failedToolStillWritesErrorOutput() throws Exception {
        when(marketDataTools.getStockInfo(anyString())).thenThrow(new IllegalStateException("行情源不可用"));
        passThroughCache(cacheService);

        ToolRouter.ToolInvocationResult result = router(cacheService).invokeWithMeta(
                "getStockInfo", Map.of("tsCode", "000001.SZ"));

        assertFalse(result.isSuccess());
        ArgumentCaptor<String> paramsCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> outputCaptor = ArgumentCaptor.forClass(String.class);
        verify(writer).writeToolCallText(eq("run-sync-1"), eq("trace-sync-1"),
                any(OffsetDateTime.class), paramsCaptor.capture(), outputCaptor.capture());
        assertEquals("000001.SZ", objectMapper.readTree(paramsCaptor.getValue()).path("tsCode").asText());
        assertTrue(outputCaptor.getValue().contains("TOOL_INVOCATION_ERROR"));
        assertTrue(outputCaptor.getValue().contains("行情源不可用"));
        verify(observabilityService).recordToolCall(eq("run-sync-1"), any(), eq("getStockInfo"),
                anyMap(), eq(outputCaptor.getValue()), anyLong(), eq(false), anyBoolean(), anyBoolean(),
                anyString(), anyString(), anyLong(), anyLong(), eq(outputCaptor.getValue()), any(), any());
    }

    @Test
    void rawArgumentWrapperIsWrittenAsParamsJson() throws Exception {
        when(marketDataTools.getStockInfo(anyString())).thenReturn("{\"ok\":true}");
        passThroughCache(cacheService);

        router(cacheService).invokeWithMeta("getStockInfo", Map.of("raw", "{not-json"));

        ArgumentCaptor<String> paramsCaptor = ArgumentCaptor.forClass(String.class);
        verify(writer).writeToolCallText(eq("run-sync-1"), eq("trace-sync-1"),
                any(OffsetDateTime.class), paramsCaptor.capture(), anyString());
        JsonNode params = objectMapper.readTree(paramsCaptor.getValue());
        assertEquals("{not-json", params.path("raw").asText());
    }

    @Test
    void cacheMissCompactedResultWritesFullObservabilityOutputAsText() throws Exception {
        String fullRaw = "{\"ok\":true,\"tool\":\"getStockDaily\",\"data\":{\"rows\":1000}}";
        String envelope = "{\"ok\":true,\"tool\":\"getStockDaily\",\"data\":{\"format\":\"tool_result truncated\","
                + "\"rawRef\":\"raw-new\",\"summary\":\"short\"}}";
        when(cacheService.executeWithCache(eq("getStockDaily"), anyMap(), anyString(), any(Supplier.class)))
                .thenReturn(ToolResultCacheService.CachedToolCallResult.builder()
                        .result(envelope)
                        .observabilityResult(fullRaw)
                        .success(true)
                        .durationMs(12L)
                        .cacheMeta(ToolResultCacheService.CacheMeta.builder()
                                .eligible(true).hit(false).key("k").ttlRemainingMs(-1L)
                                .source("none").estimatedSavedDurationMs(0L).build())
                        .build());

        router(cacheService).invokeWithMeta("getStockDaily", Map.of("tsCode", "600519.SH"));

        ArgumentCaptor<String> outputCaptor = ArgumentCaptor.forClass(String.class);
        verify(writer).writeToolCallText(eq("run-sync-1"), eq("trace-sync-1"),
                any(OffsetDateTime.class), anyString(), outputCaptor.capture());
        assertEquals(fullRaw, outputCaptor.getValue(), "非缓存命中的压缩结果仍写完整原文");
        verify(writer, never()).writeToolCall(anyString(), anyString(), any(), any(), any());
        verifyNoInteractions(toolOutputRefService);
    }

    @Test
    void compressedCacheHitDoesNotReadRawRefOnCallingThreadAndCallbackReadsExplicitContext() throws Exception {
        String compressedEnvelope = "{\"ok\":true,\"tool\":\"searchStock\",\"data\":{"
                + "\"format\":\"tool_result truncated\",\"rawRef\":\"raw_new\",\"summary\":\"short\",\"truncated\":true}}";
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> valueOperations = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        Map<String, Object> cachedPayload = new LinkedHashMap<>();
        cachedPayload.put("result", "{\"ok\":true,\"tool\":\"searchStock\",\"data\":{"
                + "\"format\":\"tool_result truncated\",\"summary\":\"short\",\"truncated\":true}}");
        cachedPayload.put("originalDurationMs", 10);
        cachedPayload.put("cachedAtMillis", System.currentTimeMillis());
        cachedPayload.put("compactionApplied", true);
        cachedPayload.put("rawLocator", Map.of("path", "raw_old"));
        when(valueOperations.get(anyString())).thenReturn(objectMapper.writeValueAsString(cachedPayload));

        ToolOutputCompactionService compactionService = mock(ToolOutputCompactionService.class);
        when(compactionService.rebindForCacheHit(anyString(), any(RawPayloadLocator.class)))
                .thenReturn(compressedEnvelope);
        AgentLlmLocalConfigLoader localConfigLoader = mock(AgentLlmLocalConfigLoader.class);
        when(localConfigLoader.current()).thenReturn(Optional.empty());
        ToolResultCacheService realCache = new ToolResultCacheService(redisTemplate, objectMapper,
                localConfigLoader, compactionService, new SimpleMeterRegistry());
        realCache.init();
        ReflectionTestUtils.setField(realCache, "defaultVersion", "v1");
        ReflectionTestUtils.setField(realCache, "defaultSearchTtlSeconds", 3600);

        ToolRouter.ToolInvocationResult result = router(realCache).invokeWithMeta(
                "searchStock", Map.of("keyword", "abc"));

        assertTrue(result.isSuccess());
        assertEquals(compressedEnvelope, result.getOutput());
        // 关键断言：调用线程绝不通过 ToolOutputRefService 读取 rawRef 原文。
        verifyNoInteractions(toolOutputRefService);

        ArgumentCaptor<String> paramsCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<AgentRunTraceDetailWriter.ToolOutputSource> sourceCaptor =
                ArgumentCaptor.forClass(AgentRunTraceDetailWriter.ToolOutputSource.class);
        verify(writer).writeToolCall(eq("run-sync-1"), eq("trace-sync-1"),
                any(OffsetDateTime.class), paramsCaptor.capture(), sourceCaptor.capture());
        verify(writer, never()).writeToolCallText(anyString(), anyString(), any(), any(), any());
        JsonNode params = objectMapper.readTree(paramsCaptor.getValue());
        assertEquals("abc", params.path("keyword").asText());
        assertFalse(params.has("weightLimitWaitMillis"));
        AgentRunTraceDetailWriter.ToolOutputSource source = sourceCaptor.getValue();
        assertEquals(Boolean.TRUE, ReflectionTestUtils.invokeMethod(source, "isCompressed"));
        assertEquals(compressedEnvelope, ReflectionTestUtils.invokeMethod(source, "text"));
        assertEquals("raw_new", ReflectionTestUtils.invokeMethod(source, "rawRef"));
        Object readerObject = ReflectionTestUtils.invokeMethod(source, "rawReader");
        assertNotNull(readerObject, "压缩缓存命中必须带后台读取回调");
        AgentRunTraceDetailWriter.RawToolOutputReader reader =
                (AgentRunTraceDetailWriter.RawToolOutputReader) readerObject;

        // 模拟后台写入线程：清空调用线程上下文后再执行回调，仍须用显式 runId/userId 分页读完。
        AgentContext.clear();
        when(toolOutputRefService.read("run-sync-1", "user-sync-1", "raw_new", 0, 0, null))
                .thenReturn(ToolOutputReadResult.builder()
                        .content("part-1-").hasMore(true).nextOffset(7).totalLength(12).build());
        when(toolOutputRefService.read("run-sync-1", "user-sync-1", "raw_new", 7, 0, null))
                .thenReturn(ToolOutputReadResult.builder()
                        .content("part-2").hasMore(false).nextOffset(12).totalLength(12).build());
        AtomicReference<String> readResult = new AtomicReference<>();
        AtomicReference<Throwable> readFailure = new AtomicReference<>();
        ExecutorService background = Executors.newSingleThreadExecutor(r -> new Thread(r, "run-trace-writer-sim"));
        try {
            Future<?> future = background.submit(() -> {
                try {
                    readResult.set(reader.read());
                } catch (Throwable t) {
                    readFailure.set(t);
                }
            });
            future.get(5, TimeUnit.SECONDS);
        } finally {
            background.shutdownNow();
        }
        assertEquals(null, readFailure.get());
        assertEquals("part-1-part-2", readResult.get(), "后台回调应按 nextOffset 分页拼回完整原文");
        verify(toolOutputRefService).read("run-sync-1", "user-sync-1", "raw_new", 0, 0, null);
        verify(toolOutputRefService).read("run-sync-1", "user-sync-1", "raw_new", 7, 0, null);
    }

    @Test
    void compressedCacheHitReadFailureIsSurfacedToWriterForDegrade() throws Exception {
        String compressedEnvelope = "{\"ok\":true,\"tool\":\"searchStock\",\"data\":{"
                + "\"format\":\"tool_result truncated\",\"rawRef\":\"raw_fail\",\"summary\":\"short\"}}";
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> valueOperations = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        Map<String, Object> cachedPayload = new LinkedHashMap<>();
        cachedPayload.put("result", "{\"ok\":true,\"tool\":\"searchStock\",\"data\":{\"summary\":\"short\"}}");
        cachedPayload.put("originalDurationMs", 10);
        cachedPayload.put("cachedAtMillis", System.currentTimeMillis());
        cachedPayload.put("compactionApplied", true);
        cachedPayload.put("rawLocator", Map.of("path", "raw_old"));
        when(valueOperations.get(anyString())).thenReturn(objectMapper.writeValueAsString(cachedPayload));
        ToolOutputCompactionService compactionService = mock(ToolOutputCompactionService.class);
        when(compactionService.rebindForCacheHit(anyString(), any(RawPayloadLocator.class)))
                .thenReturn(compressedEnvelope);
        AgentLlmLocalConfigLoader localConfigLoader = mock(AgentLlmLocalConfigLoader.class);
        when(localConfigLoader.current()).thenReturn(Optional.empty());
        ToolResultCacheService realCache = new ToolResultCacheService(redisTemplate, objectMapper,
                localConfigLoader, compactionService, new SimpleMeterRegistry());
        realCache.init();
        ReflectionTestUtils.setField(realCache, "defaultVersion", "v1");
        ReflectionTestUtils.setField(realCache, "defaultSearchTtlSeconds", 3600);
        when(toolOutputRefService.read(anyString(), anyString(), anyString(), anyInt(), anyInt(),
                any())).thenThrow(new IllegalStateException("rawRef not readable"));

        router(realCache).invokeWithMeta("searchStock", Map.of("keyword", "abc"));

        ArgumentCaptor<AgentRunTraceDetailWriter.ToolOutputSource> sourceCaptor =
                ArgumentCaptor.forClass(AgentRunTraceDetailWriter.ToolOutputSource.class);
        verify(writer).writeToolCall(eq("run-sync-1"), eq("trace-sync-1"),
                any(OffsetDateTime.class), anyString(), sourceCaptor.capture());
        Object readerObject = ReflectionTestUtils.invokeMethod(sourceCaptor.getValue(), "rawReader");
        assertNotNull(readerObject);
        AgentRunTraceDetailWriter.RawToolOutputReader reader =
                (AgentRunTraceDetailWriter.RawToolOutputReader) readerObject;
        AgentContext.clear();
        assertThrows(Exception.class, reader::read, "读取失败抛给写入服务，由其降级保存信封并计数");
        assertEquals(compressedEnvelope, ReflectionTestUtils.invokeMethod(sourceCaptor.getValue(), "text"));
    }

    @Test
    void writerThrowableDoesNotChangeToolReturnOrExistingTrace() {
        String okJson = "{\"ok\":true,\"tool\":\"getStockInfo\",\"data\":{}}";
        when(marketDataTools.getStockInfo("600519.SH")).thenReturn(okJson);
        passThroughCache(cacheService);
        doThrow(new IllegalStateException("writer boom"))
                .when(writer).writeToolCallText(anyString(), anyString(), any(), any(), any());

        ToolRouter.ToolInvocationResult result = router(cacheService).invokeWithMeta(
                "getStockInfo", Map.of("tsCode", "600519.SH"));

        assertTrue(result.isSuccess());
        assertEquals(okJson, result.getOutput());
        verify(observabilityService).recordToolCall(eq("run-sync-1"), any(), eq("getStockInfo"),
                anyMap(), eq(okJson), anyLong(), eq(true), anyBoolean(), anyBoolean(), anyString(),
                anyString(), anyLong(), anyLong(), isNull(), any(), any());
    }

    @Test
    void threadContextStableTraceIdOverridesOnlyTraceDetailWrite() {
        String okJson = "{\"ok\":true,\"tool\":\"getStockInfo\",\"data\":{}}";
        when(marketDataTools.getStockInfo("600519.SH")).thenReturn(okJson);
        passThroughCache(cacheService);
        ToolSummaryRefinerCoordinator refiner = mock(ToolSummaryRefinerCoordinator.class);
        ToolRouter router = router(cacheService);
        ReflectionTestUtils.setField(router, "toolSummaryRefinerCoordinator", refiner);

        try (ToolTraceDetailIdContext.Scope ignored =
                     ToolTraceDetailIdContext.install("stable-inline-trace-1")) {
            ToolRouter.ToolInvocationResult result = router.invokeWithMeta(
                    "getStockInfo", Map.of("tsCode", "600519.SH"));
            assertTrue(result.isSuccess());
        }

        verify(writer).writeToolCallText(eq("run-sync-1"), eq("stable-inline-trace-1"),
                any(OffsetDateTime.class), anyString(), eq(okJson));
        verify(observabilityService).recordToolCall(eq("run-sync-1"), any(), eq("getStockInfo"),
                anyMap(), eq(okJson), anyLong(), eq(true), anyBoolean(), anyBoolean(), anyString(),
                anyString(), anyLong(), anyLong(), isNull(), any(), any());
        verify(refiner).refineAsync(eq("run-sync-1"), eq("trace-sync-1"), any(), any());
        assertEquals(null, ToolTraceDetailIdContext.current(), "作用域结束后线程上下文必须清除");
    }

    @Test
    void blankThreadContextFallsBackToObservabilityTraceId() {
        String okJson = "{\"ok\":true,\"tool\":\"getStockInfo\",\"data\":{}}";
        when(marketDataTools.getStockInfo("600519.SH")).thenReturn(okJson);
        passThroughCache(cacheService);

        try (ToolTraceDetailIdContext.Scope ignored = ToolTraceDetailIdContext.install("   ")) {
            router(cacheService).invokeWithMeta("getStockInfo", Map.of("tsCode", "600519.SH"));
        }

        verify(writer).writeToolCallText(eq("run-sync-1"), eq("trace-sync-1"),
                any(OffsetDateTime.class), anyString(), eq(okJson));
        assertEquals(null, ToolTraceDetailIdContext.current());
    }

    // ==================== 四类被拒绝路径不写长期明细 ====================

    @Test
    void weightLimitRejectionDoesNotWriteTraceDetail() {
        ToolWeightedLimitService limitService = mock(ToolWeightedLimitService.class);
        when(limitService.tryAcquire(eq("getStockInfo"), anyMap())).thenReturn(Optional.empty());
        when(limitService.previewEffectiveWeight("getStockInfo", Map.of("tsCode", "600519.SH"))).thenReturn(4);
        ToolRouter router = router(cacheService);
        ReflectionTestUtils.setField(router, "toolWeightedLimitService", limitService);

        ToolRouter.ToolInvocationResult result = router.invokeWithMeta(
                "getStockInfo", Map.of("tsCode", "600519.SH"));

        assertFalse(result.isSuccess());
        assertTrue(result.isThrottleRejected());
        verifyNoInteractions(writer);
        verifyNoInteractions(observabilityService);
        verifyNoInteractions(cacheService);
    }

    @Test
    void perToolBudgetExhaustionDoesNotWriteTraceDetail() {
        PerToolCallBudgetStore budgetStore = mock(PerToolCallBudgetStore.class);
        when(budgetStore.tryConsume(anyString(), anyInt(), eq("searchWeb"), anyString(), anyInt()))
                .thenReturn(PerToolCallBudgetStore.Decision.EXCEEDED);
        AgentRunMapper runMapper = mock(AgentRunMapper.class);
        AgentRun run = new AgentRun();
        run.setId("run-sync-1");
        run.setExt("{\"tool_call_budgets\":{\"searchWeb\":1},\"default_tool_call_budget\":10,"
                + "\"turn_generation\":1}");
        when(runMapper.findById("run-sync-1")).thenReturn(run);
        ToolRouter router = router(cacheService);
        ReflectionTestUtils.setField(router, "perToolCallBudgetStore", budgetStore);
        ReflectionTestUtils.setField(router, "agentRunMapper", runMapper);

        ToolRouter.ToolInvocationResult result = router.invokeWithMeta("searchWeb", Map.of("query", "q"));

        assertFalse(result.isSuccess());
        assertFalse(result.isExecuted());
        verifyNoInteractions(writer);
        verifyNoInteractions(observabilityService);
        verifyNoInteractions(cacheService);
    }

    @Test
    void runBudgetRejectionDoesNotWriteTraceDetail() {
        AgentRunBudgetService budgetService = mock(AgentRunBudgetService.class);
        doThrow(new RunBudgetException("tool_calls", 11, 10, false))
                .when(budgetService).checkBeforeToolCall();
        ToolRouter router = router(cacheService);
        ReflectionTestUtils.setField(router, "budgetService", budgetService);

        assertThrows(RunBudgetException.class, () -> router.invokeWithMeta(
                "getStockInfo", Map.of("tsCode", "600519.SH")));

        verifyNoInteractions(writer);
        verifyNoInteractions(observabilityService);
        verifyNoInteractions(cacheService);
    }

    @Test
    void missingWriterBeanSkipsTraceDetailWithoutChangingToolResult() {
        String okJson = "{\"ok\":true,\"tool\":\"getStockInfo\",\"data\":{}}";
        when(marketDataTools.getStockInfo("600519.SH")).thenReturn(okJson);
        passThroughCache(cacheService);
        ToolRouter router = router(cacheService);
        ReflectionTestUtils.setField(router, "runTraceDetailWriter", null);

        ToolRouter.ToolInvocationResult result = router.invokeWithMeta(
                "getStockInfo", Map.of("tsCode", "600519.SH"));

        assertTrue(result.isSuccess());
        assertEquals(okJson, result.getOutput());
        verify(observabilityService).recordToolCall(any(), any(), any(), anyMap(), any(), anyLong(),
                anyBoolean(), anyBoolean(), anyBoolean(), any(), any(), anyLong(), anyLong(), any(), any(), any());
    }
}
