package world.willfrog.agentlangchain.tools;

import world.willfrog.agentlangchain.support.LegacyRunPermissionFixture;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import world.willfrog.agent.platform.config.AgentLlmProperties;
import world.willfrog.agent.platform.config.StressTestProperties;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.agent.platform.service.AgentRunEventService;
import world.willfrog.agent.platform.service.AgentRunObservabilityService;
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 工具输出被压缩成引用信封时，实时事件摘要与观测轨迹摘要必须使用同一份未压缩原文。
 *
 * <p>路由器把原文交给观测轨迹，同时把压缩信封交给模型；两者如果走不同输入，事件摘要会退化成
 * 「XX完成」，与详情、轨迹里的完整摘要对不上。</p>
 */
class CompactedToolSummaryConsistencyTest {

    @AfterEach
    void tearDown() {
        AgentContext.clear();
    }

    @Test
    void compactedToolOutput_eventSummaryMatchesTraceSummaryAndKeepsDailyFields() {
        AgentContext.setRunId("run-consistency");
        AgentContext.setUserId("user-consistency");
        AgentContext.setPhase("dual_pool_node_execution");
        AgentContext.setStage("todo_execution");

        String raw = "{\"ok\":true,\"tool\":\"getStockDaily\",\"data\":{"
                + "\"ts_code\":\"600519.SH\",\"start_date\":\"20260105\",\"end_date\":\"20260630\","
                + "\"rows\":116,\"fields\":[\"ts_code\",\"trade_date\",\"close\"]}}";
        String compacted = "{\"ok\":true,\"tool\":\"getStockDaily\",\"data\":{"
                + "\"format\":\"tool_result truncated\",\"rawRef\":\"raw-ref:demo\","
                + "\"summary\":\"{\\\"ok\\\":true\",\"truncated\":true}}";

        ToolResultCacheService cacheService = mock(ToolResultCacheService.class);
        when(cacheService.executeWithCache(eq("getStockDaily"), anyMap(), anyString(), any()))
                .thenReturn(ToolResultCacheService.CachedToolCallResult.builder()
                        .result(compacted)
                        .observabilityResult(raw)
                        .success(true)
                        .durationMs(25L)
                        .build());
        AgentRunObservabilityService observabilityService = mock(AgentRunObservabilityService.class);

        ToolRouter router = new ToolRouter(
                mock(MarketDataTools.class),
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
                new ObjectMapper(),
                new SimpleMeterRegistry(),
                new StressTestProperties());
        LegacyRunPermissionFixture.install(router);

        AgentRunEventService eventService = mock(AgentRunEventService.class);
        ToolRouterToolExecutor executor = new ToolRouterToolExecutor(router, new ObjectMapper(), eventService,
                new LangchainToolConcurrencyThrottle(false, 20, 60), mock(ToolJobDispatchStore.class));

        ToolRouterToolExecutor.InvocationResult result = executor.executeWithResult(
                ToolExecutionRequest.builder()
                        .id("call-daily")
                        .name("getStockDaily")
                        .arguments("{\"tsCode\":\"600519.SH\",\"startDateStr\":\"20260105\",\"endDateStr\":\"20260630\"}")
                        .build(),
                null);

        assertEquals(compacted, result.output(), "模型侧仍应收到压缩信封");

        ArgumentCaptor<Map<String, Object>> finished = ArgumentCaptor.forClass(Map.class);
        verify(eventService).append(eq("run-consistency"), eq("user-consistency"),
                eq("TOOL_CALL_FINISHED"), finished.capture());
        ArgumentCaptor<String> traceSummary = ArgumentCaptor.forClass(String.class);
        verify(observabilityService).recordToolCall(
                eq("run-consistency"), eq("dual_pool_node_execution"), eq("getStockDaily"),
                anyMap(), eq(raw), anyLong(), eq(true), anyBoolean(), anyBoolean(),
                anyString(), anyString(), anyLong(), anyLong(), isNull(), eq("股票历史日线"),
                traceSummary.capture());

        String expected = "获取 600519.SH 日线 116 条（20260105–20260630）";
        assertEquals("股票历史日线", finished.getValue().get("tool_display_name"));
        assertEquals(expected, finished.getValue().get("display_summary"));
        assertEquals(expected, traceSummary.getValue());
        assertEquals(traceSummary.getValue(), finished.getValue().get("display_summary"),
                "事件摘要与轨迹摘要必须来自同一份未压缩原文");
    }
}
