package world.willfrog.agent.platform.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.agent.platform.context.AgentContext;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ToolDisplayTraceTest {

    @Mock
    private AgentRunStateStore stateStore;

    @Mock
    private AgentObservabilityDebugFileWriter debugFileWriter;

    private AgentRunObservabilityService service;
    private ObjectMapper objectMapper;
    private AtomicReference<String> savedJson;

    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper();
        service = new AgentRunObservabilityService(stateStore, objectMapper, debugFileWriter);
        ReflectionTestUtils.setField(service, "toolTraceMaxOutputChars", 100000);
        savedJson = new AtomicReference<>();
        AgentContext.clear();
    }

    private void setupStateStore(String runId) {
        when(stateStore.loadObservability(eq(runId))).thenAnswer(inv -> {
            String json = savedJson.get();
            return json == null ? Optional.empty() : Optional.of(json);
        });
        doAnswer(inv -> {
            savedJson.set(inv.getArgument(1));
            return null;
        }).when(stateStore).saveObservability(eq(runId), anyString());
    }

    private AgentRunObservabilityService.ObservabilityState load() throws Exception {
        return objectMapper.readValue(savedJson.get(), AgentRunObservabilityService.ObservabilityState.class);
    }

    @Test
    void recordToolCall_storesDisplayFieldsAndScrubPreservesThem() throws Exception {
        String runId = "run-display-1";
        setupStateStore(runId);
        AgentContext.setToolCallId("tool-call-1");
        String traceId = service.recordToolCall(
                runId, "tool_execution", "searchWeb",
                Map.of("query", "新能源"), "{\"ok\":true,\"data\":{\"hits\":[{},{}]}}",
                120L, true, false, false, "", "", -1L, 0L, null,
                "网页搜索", "网页搜索「新能源」，命中 2 条外部资讯");
        assertEquals("tool-call-1", traceId);

        AgentRunObservabilityService.ObservabilityState state = load();
        AgentRunObservabilityService.ToolTrace trace = state.getDiagnostics().getToolTraces().get(0);
        assertEquals("网页搜索", trace.getToolDisplayName());
        assertEquals("网页搜索「新能源」，命中 2 条外部资讯", trace.getDisplaySummary());

        AgentRunObservabilityService.ToolTrace scrubbed = new AgentRunObservabilityService.ToolTrace();
        scrubbed.setTraceId(trace.getTraceId());
        scrubbed.setParams(trace.getParams());
        scrubbed.setOutput(trace.getOutput());
        scrubbed.setToolDisplayName(trace.getToolDisplayName());
        scrubbed.setDisplaySummary(trace.getDisplaySummary());
        AgentCallDetailPersistence.scrubToolTrace(scrubbed, true);
        assertNull(scrubbed.getParams());
        assertNull(scrubbed.getOutput());
        assertEquals("网页搜索", scrubbed.getToolDisplayName());
        assertEquals("网页搜索「新能源」，命中 2 条外部资讯", scrubbed.getDisplaySummary());
        assertNotNull(AgentCallDetailPersistence.toToolDetailBlob(scrubbed).get("displaySummary"));
    }

    @Test
    void scrubObservabilityMap_keepsToolDisplayFields() {
        Map<String, Object> toolTrace = new LinkedHashMap<>();
        toolTrace.put("traceId", "t1");
        toolTrace.put("params", Map.of("q", "x"));
        toolTrace.put("output", "raw");
        toolTrace.put("toolDisplayName", "网页搜索");
        toolTrace.put("displaySummary", "网页搜索「新能源」，命中 2 条外部资讯");
        Map<String, Object> diagnostics = new LinkedHashMap<>();
        diagnostics.put("toolTraces", List.of(toolTrace));
        Map<String, Object> observability = new LinkedHashMap<>();
        observability.put("diagnostics", diagnostics);

        AgentCallDetailPersistence.scrubObservabilityMap(observability);

        @SuppressWarnings("unchecked")
        Map<String, Object> scrubbed = ((List<Map<String, Object>>) diagnostics.get("toolTraces")).get(0);
        assertFalse(scrubbed.containsKey("params"));
        assertFalse(scrubbed.containsKey("output"));
        assertEquals("网页搜索", scrubbed.get("toolDisplayName"));
        assertEquals("网页搜索「新能源」，命中 2 条外部资讯", scrubbed.get("displaySummary"));
    }

    @Test
    void upsertAsyncToolSummary_createsOnceThenUpdatesSameTrace() throws Exception {
        String runId = "run-async-1";
        setupStateStore(runId);
        AgentContext.setToolCallId("async-call-1");
        AgentContext.setPhase("execution");
        service.upsertAsyncToolSummary(runId, "async-call-1", "executePython", false, -1L,
                "Python 计算与绘图", "Python 计算与绘图调用失败");
        service.upsertAsyncToolSummary(runId, "async-call-1", "executePython", true, 1800L,
                "Python 计算与绘图", "执行 Python 计算完成（生成 2 份图表/数据文件，耗时 1.8s）");

        AgentRunObservabilityService.ObservabilityState state = load();
        List<AgentRunObservabilityService.ToolTrace> traces = state.getDiagnostics().getToolTraces();
        assertEquals(1, traces.size(), "upsert by tool_call_id must not append duplicates");
        AgentRunObservabilityService.ToolTrace trace = traces.get(0);
        assertEquals("async-call-1", trace.getTraceId());
        assertEquals("Python 计算与绘图", trace.getToolDisplayName());
        assertEquals("执行 Python 计算完成（生成 2 份图表/数据文件，耗时 1.8s）", trace.getDisplaySummary());
        assertTrue(trace.isSuccess());
        assertEquals(1800L, trace.getDurationMs());
    }

    @Test
    void dispatchThenAsyncCompletion_keepsSingleTraceAndUpdatesSummary() throws Exception {
        String runId = "run-dispatch-async";
        setupStateStore(runId);
        AgentContext.setToolCallId("async-call-2");
        service.recordToolCall(runId, "execution", "executePython", Map.of("code", "print(1)"),
                "{\"status\":\"PENDING\"}", 5L, true, false, false, "", "", -1L, 0L, null,
                "Python 计算与绘图", "正在执行 Python 计算");
        service.upsertAsyncToolSummary(runId, "async-call-2", "executePython", true, 1800L,
                "Python 计算与绘图", "执行 Python 计算完成（生成 2 份图表/数据文件，耗时 1.8s）");

        List<AgentRunObservabilityService.ToolTrace> traces =
                load().getDiagnostics().getToolTraces();
        assertEquals(1, traces.size());
        assertEquals("async-call-2", traces.get(0).getTraceId());
        assertEquals("执行 Python 计算完成（生成 2 份图表/数据文件，耗时 1.8s）",
                traces.get(0).getDisplaySummary());
    }

    @Test
    void upsertAsyncToolSummary_blankDisplayFieldsDoNotOverwriteExisting() throws Exception {
        String runId = "run-async-blank";
        setupStateStore(runId);
        AgentContext.setToolCallId("async-call-blank");
        service.recordToolCall(runId, "execution", "searchWeb", Map.of("query", "新能源"),
                "{\"ok\":true,\"data\":{\"hits\":[{}]}}", 10L, true, false, false, "", "", -1L, 0L, null,
                "网页搜索", "网页搜索「新能源」，命中 1 条外部资讯");
        service.upsertAsyncToolSummary(runId, "async-call-blank", "searchWeb", true, -1L, "  ", null);
        AgentRunObservabilityService.ToolTrace trace = load().getDiagnostics().getToolTraces().get(0);
        assertEquals("网页搜索", trace.getToolDisplayName());
        assertEquals("网页搜索「新能源」，命中 1 条外部资讯", trace.getDisplaySummary());
    }

    @Test
    void updateToolDisplaySummary_updatesExistingTraceSummary() throws Exception {
        String runId = "run-refine-1";
        setupStateStore(runId);
        AgentContext.setToolCallId("refine-call-1");
        service.recordToolCall(runId, "tool_execution", "searchWeb", Map.of("query", "新能源"),
                "{\"ok\":true,\"data\":{\"hits\":[{}]}}", 10L, true, false, false, "", "", -1L, 0L, null,
                "网页搜索", "网页搜索「新能源」，命中 1 条外部资讯");
        assertTrue(service.updateToolDisplaySummary(runId, "refine-call-1", "润色后的单行摘要"));
        AgentRunObservabilityService.ToolTrace trace = load().getDiagnostics().getToolTraces().get(0);
        assertEquals("润色后的单行摘要", trace.getDisplaySummary());
        assertFalse(service.updateToolDisplaySummary(runId, "missing", "x"));
    }
}
