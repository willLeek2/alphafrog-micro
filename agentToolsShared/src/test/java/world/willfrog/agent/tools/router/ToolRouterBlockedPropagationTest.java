package world.willfrog.agent.tools.router;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.agent.platform.config.AgentLlmProperties;
import world.willfrog.agent.platform.config.StressTestProperties;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.agent.platform.service.AgentLlmLocalConfigLoader;
import world.willfrog.agent.platform.service.AgentRunObservabilityService;
import world.willfrog.agent.tools.compaction.RereadToolHandler;
import world.willfrog.agent.tools.dataanalysis.DatasetQueryTools;
import world.willfrog.agent.tools.dataanalysis.MarketDbQueryTools;
import world.willfrog.agent.tools.dataset.DatasetRegistry;
import world.willfrog.agent.tools.dataset.DatasetWriter;
import world.willfrog.agent.tools.dataset.ListMyDataTool;
import world.willfrog.agent.tools.dataset.ManifestWriter;
import world.willfrog.agent.tools.docs.LoadToolGuideTool;
import world.willfrog.agent.tools.finance.FinanceMethodTools;
import world.willfrog.agent.tools.market.MarketDataPromptPolicy;
import world.willfrog.agent.tools.market.MarketDataTools;
import world.willfrog.agent.tools.python.PythonSandboxTools;
import world.willfrog.agent.tools.rag.RagTools;
import world.willfrog.agent.tools.search.SearchTools;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlocked;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlockedException;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletionException;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 工具层读取提示词失败（{@link ModelSendBlockedException}）必须停止本次模型发送，
 * 不能被路由器改写成普通的工具失败 JSON。
 *
 * <p>批量行情工具在工作线程里取数，{@code CompletableFuture.join()} 会把工作线程里的
 * 阻止异常包成 {@link CompletionException}；路由器必须按原因链识别并原样上抛。</p>
 */
class ToolRouterBlockedPropagationTest {

    private static ModelSendBlockedException blocked() {
        return new ModelSendBlockedException(ModelSendBlocked.PROMPT_SOURCE_MISSING, "repro: policy fragment unreadable");
    }

    @AfterEach
    void clear() {
        AgentContext.clear();
    }

    /** 批量路径的 join() 包装：路由器仍应抛出 ModelSendBlockedException。 */
    @Test
    void wrappedBlockedIsRethrownInsteadOfFailureEnvelope() {
        MarketDataTools mockTools = mock(MarketDataTools.class);
        when(mockTools.getStockInfo(anyString())).thenThrow(new CompletionException(blocked()));

        ModelSendBlockedException thrown = assertThrows(ModelSendBlockedException.class,
                () -> routerWith(mockTools).invokeWithMeta("getStockInfo", Map.of("tsCode", "000001.SZ")));

        assertEquals(ModelSendBlocked.PROMPT_SOURCE_MISSING, thrown.code());
    }

    /** 工具直接抛出的阻止异常：路由器同样原样上抛。 */
    @Test
    void directBlockedIsRethrown() {
        MarketDataTools mockTools = mock(MarketDataTools.class);
        when(mockTools.getStockInfo(anyString())).thenThrow(blocked());

        assertThrows(ModelSendBlockedException.class,
                () -> routerWith(mockTools).invokeWithMeta("getStockInfo", Map.of("tsCode", "000001.SZ")));
    }

    /** 对照用例：普通故障仍然收敛为标准失败 JSON，证明上面的上抛不是无条件放行。 */
    @Test
    void ordinaryExceptionStillBecomesToolInvocationErrorResult() throws Exception {
        MarketDataTools mockTools = mock(MarketDataTools.class);
        when(mockTools.getStockInfo(anyString())).thenThrow(new IllegalStateException("boom"));

        ToolRouter.ToolInvocationResult result =
                routerWith(mockTools).invokeWithMeta("getStockInfo", Map.of("tsCode", "000001.SZ"));

        assertFalse(result.isSuccess());
        JsonNode root = new ObjectMapper().readTree(result.getOutput());
        assertEquals("TOOL_INVOCATION_ERROR", root.path("error").path("code").asText());
    }

    /** 真实批量工具 + 读政策失败：工作线程里抛出的阻止异常经 join() 包装后仍被识别。 */
    @Test
    void realBatchMarketToolWrappedFailureIsRethrown() {
        MarketDataPromptPolicy policy = mock(MarketDataPromptPolicy.class);
        when(policy.read(anyString(), anyMap())).thenThrow(blocked());
        MarketDataTools tools = new MarketDataTools(mock(DatasetWriter.class), mock(DatasetRegistry.class),
                mock(ManifestWriter.class), mock(AgentLlmLocalConfigLoader.class), new AgentLlmProperties(),
                new ObjectMapper());
        ReflectionTestUtils.setField(tools, "promptPolicy", policy);

        // tsCode 含 "|" 走批量路径：每个代码在 work 线程里查，异常经 CompletableFuture.join() 包装。
        assertThrows(ModelSendBlockedException.class,
                () -> routerWith(tools).invokeWithMeta("getStockInfo", Map.of("tsCode", "000001.SZ|000002.SZ")));
    }

    private static ToolRouter routerWith(MarketDataTools marketDataTools) {
        AgentContext.setRunId("run-blocked");
        AgentContext.setUserId("user-blocked");
        ToolWeightedLimitService limitService = mock(ToolWeightedLimitService.class);
        when(limitService.tryAcquire(anyString(), anyMap()))
                .thenReturn(Optional.of(ToolWeightedLimitService.WeightLease.noop()));
        ToolResultCacheService cacheService = mock(ToolResultCacheService.class);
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
        AgentLlmProperties properties = new AgentLlmProperties();
        AgentLlmProperties.Runtime runtime = new AgentLlmProperties.Runtime();
        AgentLlmProperties.Execution execution = new AgentLlmProperties.Execution();
        execution.setAdjFactorEnabled(false);
        runtime.setExecution(execution);
        properties.setRuntime(runtime);
        ToolRouter router = new ToolRouter(
                marketDataTools,
                mock(RagTools.class),
                mock(SearchTools.class),
                mock(PythonSandboxTools.class),
                mock(DatasetQueryTools.class), mock(MarketDbQueryTools.class),
                mock(FinanceMethodTools.class),
                mock(LoadToolGuideTool.class),
                mock(ListMyDataTool.class),
                properties,
                cacheService,
                mock(RereadToolHandler.class),
                mock(AgentRunObservabilityService.class),
                new ObjectMapper(),
                new SimpleMeterRegistry(),
                new StressTestProperties()
        );
        ToolRouterTestCaseSupport.installLegacyRun(router);
        ReflectionTestUtils.setField(router, "toolWeightedLimitService", limitService);
        ReflectionTestUtils.setField(router, "budgetService", null);
        ReflectionTestUtils.setField(router, "localConfigLoader", null);
        return router;
    }
}
