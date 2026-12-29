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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import world.willfrog.agent.platform.artifact.PersistentArtifactRegistration;
import world.willfrog.agent.platform.artifact.RawPayloadLocator;
import world.willfrog.agent.platform.artifact.ToolOutputReadResult;
import world.willfrog.agent.platform.artifact.ToolOutputRefService;
import world.willfrog.agent.platform.config.AgentLlmProperties;
import world.willfrog.agent.platform.config.AgentRunTraceProperties;
import world.willfrog.agent.platform.config.AgentRunTraceSettings;
import world.willfrog.agent.platform.config.StressTestProperties;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.agent.platform.display.ToolSummaryRefinerCoordinator;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.entity.AgentRunTraceContentType;
import world.willfrog.agent.platform.entity.AgentRunTraceDetail;
import world.willfrog.agent.platform.exception.RunBudgetException;
import world.willfrog.agent.platform.mapper.AgentRunMapper;
import world.willfrog.agent.platform.mapper.AgentRunTraceDetailMapper;
import world.willfrog.agent.platform.service.AgentLlmLocalConfigLoader;
import world.willfrog.agent.platform.service.AgentRunBudgetService;
import world.willfrog.agent.platform.service.AgentRunObservabilityService;
import world.willfrog.agent.platform.service.AgentRunTraceCallSeqAllocator;
import world.willfrog.agent.platform.service.AgentRunTraceDetailWriter;
import world.willfrog.agent.platform.service.AgentRunTraceMetrics;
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
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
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
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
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
        return router(cache, new StressTestProperties());
    }

    private ToolRouter router(ToolResultCacheService cache, StressTestProperties stressTestProperties) {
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
                stressTestProperties
        );
        ToolRouterTestCaseSupport.installLegacyRun(router);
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
                    readResult.set(reader.read(100_002));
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
        assertThrows(Exception.class, () -> reader.read(100_002), "读取失败抛给写入服务，由其降级保存信封并计数");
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

    @Test
    void toolParamsSnapshotIsImmuneToLaterParamsMutation() throws Exception {
        Map<String, Object> mutableParams = new LinkedHashMap<>();
        mutableParams.put("tsCode", "600519.SH");
        String okJson = "{\"ok\":true,\"tool\":\"getStockInfo\",\"data\":{}}";
        when(marketDataTools.getStockInfo("600519.SH")).thenReturn(okJson);
        when(cacheService.executeWithCache(anyString(), anyMap(), anyString(), any(Supplier.class)))
                .thenAnswer(inv -> {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> received = inv.getArgument(1);
                    // 模拟个别工具/缓存层在执行过程中直接修改传入的参数 Map。
                    received.put("mutatedByTool", true);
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

        ToolRouter.ToolInvocationResult result = router(cacheService).invokeWithMeta("getStockInfo", mutableParams);

        assertTrue(result.isSuccess());
        assertTrue(mutableParams.containsKey("mutatedByTool"), "测试确实发生了对原参数 Map 的修改");
        ArgumentCaptor<String> paramsCaptor = ArgumentCaptor.forClass(String.class);
        verify(writer).writeToolCallText(eq("run-sync-1"), eq("trace-sync-1"),
                any(OffsetDateTime.class), paramsCaptor.capture(), eq(okJson));
        JsonNode params = objectMapper.readTree(paramsCaptor.getValue());
        assertEquals("600519.SH", params.path("tsCode").asText());
        assertFalse(params.has("mutatedByTool"), "TOOL_PARAMS 必须是调用前的原始参数副本，不受后续 Map 修改影响");
    }

    @Test
    void stressInjectedFailureKeepsObservabilityButDoesNotWriteTraceDetail() {
        StressTestProperties stress = new StressTestProperties();
        stress.setToolFailureRate(1.0);
        ToolRouter router = router(cacheService, stress);

        ToolRouter.ToolInvocationResult result = router.invokeWithMeta(
                "getStockInfo", Map.of("tsCode", "600519.SH"));

        assertFalse(result.isSuccess());
        assertFalse(result.isExecuted());
        assertTrue(result.getOutput().contains("Simulated failure for stress test"));
        verify(observabilityService).recordToolCall(eq("run-sync-1"), any(), eq("getStockInfo"),
                anyMap(), eq(result.getOutput()), anyLong(), eq(false), anyBoolean(), anyBoolean(),
                anyString(), anyString(), anyLong(), anyLong(), any(), any(), any());
        verifyNoInteractions(writer);
        verifyNoInteractions(cacheService);
    }

    @Test
    void compressedRawOutputReadsOnlyNeededPagesAndWriterTruncatesLongOutput() throws Exception {
        String envelope = "{\"ok\":true,\"tool\":\"searchStock\",\"data\":{"
                + "\"format\":\"tool_result truncated\",\"rawRef\":\"raw_long\",\"summary\":\"short\"}}";
        stubCompressedCacheHit(cacheService, envelope, "raw_long");
        // 210000 字符、每页 30000 字符共 7 页；配置上限 100000 时只需读到第 4 页（120000 字符）即停。
        String fullRaw = "x".repeat(200_000) + "y".repeat(10_000);
        FakePagingToolOutputRefService fakeRefService =
                new FakePagingToolOutputRefService(fullRaw, 30_000);
        List<AgentRunTraceDetail> rows = new CopyOnWriteArrayList<>();
        CountDownLatch written = new CountDownLatch(1);
        AgentRunTraceDetailWriter realWriter = realWriter(rows, written, 100_000);
        ToolRouter router = router(cacheService);
        ReflectionTestUtils.setField(router, "runTraceDetailWriter", realWriter);
        ReflectionTestUtils.setField(router, "toolOutputRefService", fakeRefService);
        try {
            ToolRouter.ToolInvocationResult result = router.invokeWithMeta(
                    "searchStock", Map.of("keyword", "abc"));
            assertTrue(result.isSuccess());
            assertTrue(written.await(5, TimeUnit.SECONDS), "后台写入线程应完成写入");

            assertEquals(List.of(0, 30_000, 60_000, 90_000), fakeRefService.requestedOffsets,
                    "读取到第 4 页累计 120000 字符已达到上限 100002 即停止，不能把 7 页全部读完");
            List<AgentRunTraceDetail> outputs = rowsOfType(rows, AgentRunTraceContentType.TOOL_OUTPUT);
            assertFalse(outputs.isEmpty());
            for (AgentRunTraceDetail row : outputs) {
                assertEquals(Boolean.TRUE, row.getContentTruncated(), "截断内容的所有分片都应标记截断");
            }
            assertEquals("x".repeat(100_000) + AgentRunTraceDetailWriter.TRUNCATED_SUFFIX,
                    joinedContentOfType(rows, AgentRunTraceContentType.TOOL_OUTPUT),
                    "超出配置上限的原文应由写入服务截断为前 100000 字符加截断标记");
        } finally {
            realWriter.shutdown();
        }
    }

    @Test
    void shortRawOutputIsReadInFullWithoutTruncation() throws Exception {
        String envelope = "{\"ok\":true,\"tool\":\"searchStock\",\"data\":{"
                + "\"format\":\"tool_result truncated\",\"rawRef\":\"raw_short\",\"summary\":\"short\"}}";
        stubCompressedCacheHit(cacheService, envelope, "raw_short");
        String fullRaw = "b".repeat(45_000);
        FakePagingToolOutputRefService fakeRefService =
                new FakePagingToolOutputRefService(fullRaw, 30_000);
        List<AgentRunTraceDetail> rows = new CopyOnWriteArrayList<>();
        CountDownLatch written = new CountDownLatch(1);
        AgentRunTraceDetailWriter realWriter = realWriter(rows, written, 100_000);
        ToolRouter router = router(cacheService);
        ReflectionTestUtils.setField(router, "runTraceDetailWriter", realWriter);
        ReflectionTestUtils.setField(router, "toolOutputRefService", fakeRefService);
        try {
            ToolRouter.ToolInvocationResult result = router.invokeWithMeta(
                    "searchStock", Map.of("keyword", "abc"));
            assertTrue(result.isSuccess());
            assertTrue(written.await(5, TimeUnit.SECONDS), "后台写入线程应完成写入");

            assertEquals(List.of(0, 30_000), fakeRefService.requestedOffsets,
                    "原文短于上限时应分页读到 hasMore=false 完整读取");
            AgentRunTraceDetail output = rowOfType(rows, AgentRunTraceContentType.TOOL_OUTPUT);
            assertEquals(fullRaw, output.getContent());
            assertEquals(Boolean.FALSE, output.getContentTruncated(), "未超过上限不应标记截断");
        } finally {
            realWriter.shutdown();
        }
    }

    private void stubCompressedCacheHit(ToolResultCacheService cache, String envelope, String rawRef) {
        when(cache.executeWithCache(eq("searchStock"), anyMap(), anyString(), any(Supplier.class)))
                .thenReturn(ToolResultCacheService.CachedToolCallResult.builder()
                        .result(envelope)
                        .observabilityResult(envelope)
                        .success(true)
                        .durationMs(10L)
                        .cacheMeta(ToolResultCacheService.CacheMeta.builder()
                                .eligible(true)
                                .hit(true)
                                .key("k")
                                .ttlRemainingMs(-1L)
                                .source("redis")
                                .estimatedSavedDurationMs(0L)
                                .build())
                        .observabilityCompressed(true)
                        .observabilityRawRef(rawRef)
                        .build());
    }

    private static AgentRunTraceDetail rowOfType(List<AgentRunTraceDetail> rows, AgentRunTraceContentType type) {
        for (AgentRunTraceDetail row : rows) {
            if (type.code().equals(row.getContentType())) {
                return row;
            }
        }
        throw new AssertionError("没有找到内容类型 " + type + " 的行");
    }

    private static List<AgentRunTraceDetail> rowsOfType(List<AgentRunTraceDetail> rows,
                                                        AgentRunTraceContentType type) {
        List<AgentRunTraceDetail> matched = new ArrayList<>();
        for (AgentRunTraceDetail row : rows) {
            if (type.code().equals(row.getContentType())) {
                matched.add(row);
            }
        }
        return matched;
    }

    private static String joinedContentOfType(List<AgentRunTraceDetail> rows,
                                              AgentRunTraceContentType type) {
        List<AgentRunTraceDetail> matched = rowsOfType(rows, type);
        matched.sort(Comparator.comparingInt(AgentRunTraceDetail::getChunkNo));
        StringBuilder joined = new StringBuilder();
        for (AgentRunTraceDetail row : matched) {
            joined.append(row.getContent());
        }
        return joined.toString();
    }

    /** 用真实写入服务配合替身 Mapper/配置/事务管理器，验证从 ToolRouter 回调到写入截断的完整链路。 */
    private static AgentRunTraceDetailWriter realWriter(List<AgentRunTraceDetail> rows,
                                                        CountDownLatch writtenLatch,
                                                        int toolOutputMaxChars) {
        AgentRunTraceDetailMapper mapper = mock(AgentRunTraceDetailMapper.class);
        doAnswer(inv -> {
            @SuppressWarnings("unchecked")
            List<AgentRunTraceDetail> inserted = inv.getArgument(0);
            rows.addAll(inserted);
            writtenLatch.countDown();
            return inserted.size();
        }).when(mapper).insertIgnoreBatch(anyList());
        AgentRunTraceSettings settings = mock(AgentRunTraceSettings.class);
        when(settings.snapshot()).thenReturn(new AgentRunTraceSettings.Snapshot(
                180, false, 0, 1_572_864, toolOutputMaxChars, true));
        when(settings.platformModelApiKeys()).thenReturn(List.of());
        AgentRunTraceCallSeqAllocator allocator = mock(AgentRunTraceCallSeqAllocator.class);
        when(allocator.next(anyString())).thenReturn(1001L);
        AgentRunTraceProperties properties = new AgentRunTraceProperties();
        properties.getWriter().setShutdownAwaitSeconds(0);
        PlatformTransactionManager transactionManager = mock(PlatformTransactionManager.class);
        when(transactionManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        return new AgentRunTraceDetailWriter(mapper, settings, properties, allocator,
                new AgentRunTraceMetrics(new SimpleMeterRegistry()), transactionManager);
    }

    /** 分页读取替身：按固定页大小从内存原文切片，记录每次请求的偏移用于断言读了多少页。 */
    private static final class FakePagingToolOutputRefService implements ToolOutputRefService {
        private final String fullContent;
        private final int pageSize;
        private final List<Integer> requestedOffsets = new CopyOnWriteArrayList<>();

        private FakePagingToolOutputRefService(String fullContent, int pageSize) {
            this.fullContent = fullContent;
            this.pageSize = pageSize;
        }

        @Override
        public ToolOutputReadResult read(String runId, String userId, String rawRef,
                                         int offset, int limit, String keyword) {
            requestedOffsets.add(offset);
            int total = fullContent.length();
            int safeOffset = Math.max(0, Math.min(offset, total));
            int end = Math.min(total, safeOffset + pageSize);
            return ToolOutputReadResult.builder()
                    .content(fullContent.substring(safeOffset, end))
                    .hasMore(end < total)
                    .nextOffset(end)
                    .totalLength(total)
                    .build();
        }

        @Override
        public ToolOutputReadResult read(String rawRef, int offset, int limit, String keyword) {
            throw new UnsupportedOperationException("测试替身只支持显式上下文分页读取");
        }

        @Override
        public PersistentArtifactRegistration registerRawOutput(String logicalId, String displayName, String content) {
            throw new UnsupportedOperationException("测试替身不支持注册");
        }

        @Override
        public PersistentArtifactRegistration registerRawOutput(String runId, String userId, String logicalId,
                                                                 String displayName, String content) {
            throw new UnsupportedOperationException("测试替身不支持注册");
        }

        @Override
        public PersistentArtifactRegistration rebindFromLocator(String logicalId, String displayName,
                                                                 RawPayloadLocator locator) {
            throw new UnsupportedOperationException("测试替身不支持重新绑定");
        }

        @Override
        public RawPayloadLocator locatorFor(String rawRef) {
            throw new UnsupportedOperationException("测试替身不支持定位");
        }

        @Override
        public RawPayloadLocator locatorFor(String runId, String userId, String rawRef) {
            throw new UnsupportedOperationException("测试替身不支持定位");
        }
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
