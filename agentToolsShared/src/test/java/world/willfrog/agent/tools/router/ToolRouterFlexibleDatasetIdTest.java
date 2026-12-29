package world.willfrog.agent.tools.router;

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
import world.willfrog.agent.tools.dataset.PromoteDatasetTool;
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

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ToolRouterFlexibleDatasetIdTest {

    @BeforeEach
    void setRunContext() {
        AgentContext.setRunId("run-flexible-test");
    }

    @AfterEach
    void clear() {
        AgentContext.clear();
    }

    @Test
    void executePythonOriginalDatasetIdDoesNotCallLoadToolGuide() {
        PythonSandboxTools pythonSandboxTools = mock(PythonSandboxTools.class);
        when(pythonSandboxTools.executePython(anyString(), anyString(), any(), any(), isNull()))
                .thenReturn("{\"ok\":true,\"tool\":\"executePython\"}");
        LoadToolGuideTool loadToolGuideTool = mock(LoadToolGuideTool.class);
        ToolRouter router = newRouter(
                pythonSandboxTools, loadToolGuideTool, mock(PromoteDatasetTool.class), mock(DatasetQueryTools.class));

        String originalId = "stock_daily-000001.SZ-20240101-20240105-abcd1234";
        router.invokeWithMeta("executePython", Map.of("code", "print(1)", "dataset_ids", originalId));

        verify(pythonSandboxTools, times(1)).executePython(
                eq("print(1)"), eq(originalId), eq(""), eq(""), isNull());
        verify(loadToolGuideTool, never()).loadToolGuide(anyString());
        verify(loadToolGuideTool, times(0)).loadToolGuide(anyString());
    }

    @Test
    void queryDatasetOriginalDatasetIdDoesNotCallLoadToolGuide() {
        DatasetQueryTools datasetQueryTools = mock(DatasetQueryTools.class);
        when(datasetQueryTools.queryDataset(anyString(), anyString(), anyString()))
                .thenReturn("{\"ok\":true,\"tool\":\"queryDataset\"}");
        LoadToolGuideTool loadToolGuideTool = mock(LoadToolGuideTool.class);
        ToolRouter router = newRouter(
                mock(PythonSandboxTools.class), loadToolGuideTool, mock(PromoteDatasetTool.class), datasetQueryTools);

        String originalId = "stock_daily-000001.SZ-20240101-20240105-abcd1234";
        router.invokeWithMeta("queryDataset", Map.of(
                "sql", "SELECT avg(close) FROM t1",
                "dataset_ids", originalId,
                "product_tier", "INTERACTIVE"));

        verify(datasetQueryTools, times(1)).queryDataset(
                eq("SELECT avg(close) FROM t1"), eq(originalId), eq("INTERACTIVE"));
        verify(loadToolGuideTool, never()).loadToolGuide(anyString());
        verify(loadToolGuideTool, times(0)).loadToolGuide(anyString());
    }

    @Test
    void promoteDatasetRouterKeepsOriginalDatasetId() {
        PromoteDatasetTool promoteDatasetTool = mock(PromoteDatasetTool.class);
        when(promoteDatasetTool.promoteDatasetToPlatform(anyString(), anyString(), anyString()))
                .thenReturn("{\"ok\":true,\"tool\":\"promoteDatasetToPlatform\"}");
        LoadToolGuideTool loadToolGuideTool = mock(LoadToolGuideTool.class);
        ToolRouter router = newRouter(
                mock(PythonSandboxTools.class), loadToolGuideTool, promoteDatasetTool, mock(DatasetQueryTools.class));

        String originalId = "stock_daily-000001.SZ-20240101-20240105-abcd1234";
        router.invokeWithMeta("promoteDatasetToPlatform", Map.of(
                "dataset_id", originalId,
                "name", "keep-id",
                "description", "keep original table id"));

        verify(promoteDatasetTool, times(1)).promoteDatasetToPlatform(
                eq(originalId), eq("keep-id"), eq("keep original table id"));
        verify(loadToolGuideTool, never()).loadToolGuide(anyString());
    }

    private ToolRouter newRouter(
            PythonSandboxTools pythonSandboxTools,
            LoadToolGuideTool loadToolGuideTool,
            PromoteDatasetTool promoteDatasetTool,
            DatasetQueryTools datasetQueryTools) {
        AgentLlmProperties properties = new AgentLlmProperties();
        AgentLlmProperties.Runtime runtime = new AgentLlmProperties.Runtime();
        AgentLlmProperties.Execution execution = new AgentLlmProperties.Execution();
        runtime.setExecution(execution);
        properties.setRuntime(runtime);

        ToolResultCacheService cacheService = mock(ToolResultCacheService.class);
        when(cacheService.executeWithCache(anyString(), any(), anyString(), any())).thenAnswer(inv -> {
            Supplier<ToolResultCacheService.ToolExecutionOutcome> supplier = inv.getArgument(3);
            ToolResultCacheService.ToolExecutionOutcome outcome = supplier.get();
            return ToolResultCacheService.CachedToolCallResult.builder()
                    .result(outcome.getResult())
                    .observabilityResult(outcome.getResult())
                    .durationMs(outcome.getDurationMs())
                    .success(outcome.isSuccess())
                    .build();
        });

        ToolRouter router = new ToolRouter(
                mock(MarketDataTools.class),
                mock(RagTools.class),
                mock(SearchTools.class),
                pythonSandboxTools,
                datasetQueryTools,
                mock(MarketDbQueryTools.class),
                mock(FinanceMethodTools.class),
                loadToolGuideTool,
                mock(ListMyDataTool.class),
                properties,
                cacheService,
                mock(RereadToolHandler.class),
                mock(AgentRunObservabilityService.class),
                new ObjectMapper(),
                new SimpleMeterRegistry(),
                new StressTestProperties());
        ToolRouterTestCaseSupport.installLegacyRun(router);
        org.springframework.test.util.ReflectionTestUtils.setField(router, "promoteDatasetTool", promoteDatasetTool);
        return router;
    }
}
