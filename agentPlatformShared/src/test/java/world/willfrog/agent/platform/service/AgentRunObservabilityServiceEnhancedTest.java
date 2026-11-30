package world.willfrog.agent.platform.service;

import world.willfrog.agent.platform.service.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.model.output.TokenUsage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.agent.platform.model.AgentRunStatus;
import world.willfrog.agent.platform.prompt.PromptRunSelection;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static world.willfrog.agent.platform.service.AgentCallDetailPersistence.OBSERVABILITY_PREVIEW_MAX_CHARS;

import org.mockito.ArgumentCaptor;

/**
 * 可观测性增强测试：验证 5.2~5.5 的核心改动。
 */
@ExtendWith(MockitoExtension.class)
class AgentRunObservabilityServiceEnhancedTest {

    private AgentRunObservabilityService service;
    private ObjectMapper objectMapper;

    @Mock
    private AgentRunStateStore stateStore;

    @Mock
    private AgentObservabilityDebugFileWriter debugFileWriter;

    private AtomicReference<String> savedJson;

    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper();
        service = new AgentRunObservabilityService(stateStore, objectMapper, debugFileWriter);
        ReflectionTestUtils.setField(service, "llmTraceEnabled", true);
        ReflectionTestUtils.setField(service, "llmTraceMaxCalls", 100);
        ReflectionTestUtils.setField(service, "llmTraceMaxTextChars", 20000);
        ReflectionTestUtils.setField(service, "captureCachedTokens", true);
        ReflectionTestUtils.setField(service, "llmTraceReasoningMaxChars", 20000);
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

    @Test
    void promptSelectionIdentity_shouldRemainOnOrdinaryAndRawMinimalTraces() throws Exception {
        ReflectionTestUtils.setField(service, "llmTraceEnabled", false);
        PromptRunSelection selection = new PromptRunSelection(
                PromptRunSelection.SCHEMA_VERSION,
                "default-v1", "control", "bundle-digest", "capability-digest",
                LocalDate.of(2025, 2, 3));
        AgentContext.setPromptRunSelection(selection);

        setupStateStore("prompt-ordinary");
        service.recordLlmCall("prompt-ordinary", "planning", new TokenUsage(1, 2, 3),
                10L, 100L, 110L, null, "endpoint-a", "model-a",
                Map.of("messages", List.of()), "response");
        AgentRunObservabilityService.ObservabilityState ordinary = objectMapper.readValue(
                savedJson.get(), AgentRunObservabilityService.ObservabilityState.class);
        assertPromptSelection(ordinary.getDiagnostics().getLlmTraces().get(0));

        savedJson.set(null);
        setupStateStore("prompt-raw");
        service.recordLlmCallWithRawHttp(
                "prompt-raw", "execution", new TokenUsage(1, 2, 3), null,
                10L, 100L, 110L, "endpoint-b", "model-b", null,
                null, null, null);
        AgentRunObservabilityService.ObservabilityState raw = objectMapper.readValue(
                savedJson.get(), AgentRunObservabilityService.ObservabilityState.class);
        assertPromptSelection(raw.getDiagnostics().getLlmTraces().get(0));
    }

    private static void assertPromptSelection(AgentRunObservabilityService.LlmTrace trace) {
        assertEquals("default-v1", trace.getPromptBundleVersion());
        assertEquals("control", trace.getPromptVariant());
        assertEquals("bundle-digest", trace.getPromptBundleDigest());
        assertEquals("capability-digest", trace.getPromptCapabilityCatalogDigest());
    }

    // ==================== 5.2 LLM inputMessages / outputText ====================

    @Test
    void recordLlmCall_shouldScrubRawFieldsAndPersistDetailBlob() throws Exception {
        String runId = "test-input-msg-1";
        setupStateStore(runId);

        Map<String, Object> requestSnapshot = Map.of(
                "messages", List.of(
                        Map.of("role", "system", "content", "你是一个助手"),
                        Map.of("role", "user", "content", "查询沪深300")
                )
        );
        String responseText = "计划分为3个并行任务";

        service.recordLlmCall(runId, "planning", new TokenUsage(500, 100, 600),
                300L, 100L, 400L, null, null, null,
                requestSnapshot, responseText);

        AgentRunObservabilityService.ObservabilityState state =
                objectMapper.readValue(savedJson.get(), AgentRunObservabilityService.ObservabilityState.class);
        AgentRunObservabilityService.LlmTrace trace = state.getDiagnostics().getLlmTraces().get(0);

        assertNull(trace.getInputMessages(), "raw inputMessages must not remain in observability trace");
        assertNull(trace.getOutputText(), "raw outputText must not remain in observability trace");
        assertNull(trace.getRequest(), "deprecated request field is scrubbed from snapshot");
        assertEquals(responseText, trace.getResponsePreview(), "safe preview kept on trace index");
        assertTrue(trace.isDetailBlobStored(), "detail blob should be stored when persist succeeds");

        ArgumentCaptor<String> blobCaptor = ArgumentCaptor.forClass(String.class);
        verify(stateStore).saveLlmCallDetail(eq(runId), eq(trace.getTraceId()), blobCaptor.capture());
        @SuppressWarnings("unchecked")
        Map<String, Object> blob = objectMapper.readValue(blobCaptor.getValue(), Map.class);
        assertNotNull(blob.get("inputMessages"), "full input belongs in Redis detail blob");
        assertEquals(responseText, blob.get("outputText"));
    }

    @Test
    void recordLlmCallWithRawHttp_shouldReturnProviderTraceIdWithoutMutatingState() {
        String runId = "test-provider-dedup-raw";
        AgentContext.setProviderLlmTraceId("provider-trace-1");

        String traceId = service.recordLlmCallWithRawHttp(
                runId,
                "execution",
                new TokenUsage(1, 2, 3),
                null,
                100L,
                10L,
                110L,
                "openrouter",
                "model-a",
                null,
                null,
                null,
                null,
                null,
                null,
                List.of()
        );

        assertEquals("provider-trace-1", traceId);
        assertNull(savedJson.get(), "provider 已记录 trace 时不应重复写 observability");
    }

    @Test
    void loadObservabilityJson_shouldPreferRedisCache() {
        String runId = "test-load-from-redis";
        when(stateStore.loadObservability(eq(runId))).thenReturn(Optional.of("{\"summary\":{\"status\":\"EXECUTING\"}}"));

        String json = service.loadObservabilityJson(runId, "{\"observability\":{\"summary\":{\"status\":\"FAILED\"}}}");

        assertEquals("{\"summary\":{\"status\":\"EXECUTING\"}}", json);
    }

    @Test
    void loadObservabilityJson_shouldFallbackToSnapshotWhenRedisMissing() {
        String runId = "test-load-from-snapshot";
        when(stateStore.loadObservability(eq(runId))).thenReturn(Optional.empty());

        String json = service.loadObservabilityJson(runId, "{\"observability\":{\"summary\":{\"status\":\"WAITING\"}}}");

        assertTrue(json.contains("\"WAITING\""));
    }

    @Test
    void loadObservabilityJson_shouldReturnEmptyWhenBothSourcesMissing() {
        String runId = "test-load-empty";
        when(stateStore.loadObservability(eq(runId))).thenReturn(Optional.empty());

        String json = service.loadObservabilityJson(runId, "{\"answer\":\"no_observability\"}");

        assertEquals("", json);
    }

    @Test
    void loadObservabilityJson_whenRedisThrows_doesNotFallbackToSnapshot() {
        String runId = "test-load-timeout";
        when(stateStore.loadObservability(eq(runId)))
                .thenThrow(new IllegalStateException("redis timeout"));

        assertThrows(IllegalStateException.class,
                () -> service.loadObservabilityJson(runId, "{\"observability\":{\"summary\":{\"status\":\"FAILED\"}}}"));
    }

    @Test
    void isFullObservabilityAvailable_whenRedisThrows_returnsFalse() {
        String runId = "test-full-timeout";
        when(stateStore.loadObservability(eq(runId)))
                .thenThrow(new IllegalStateException("redis timeout"));

        assertFalse(service.isFullObservabilityAvailable(runId, "{\"observability\":{}}"));
    }

    @Test
    void recordLlmCallWithRawHttp_shouldParseInputMessagesIntoDetailBlobNotTrace() throws Exception {
        String runId = "test-raw-http-input";
        setupStateStore(runId);

        String requestBody = "{\"model\":\"test-model\",\"messages\":[{\"role\":\"user\",\"content\":\"hello\"}]}";
        String responseBody = "{\"choices\":[{\"message\":{\"content\":\"world\"}}]}";

        RawHttpLogger.HttpRequestRecord httpRequest = RawHttpLogger.HttpRequestRecord.builder()
                .url("https://api.example.com/chat")
                .method("POST")
                .body(requestBody)
                .headers(Map.of("Content-Type", "application/json"))
                .build();

        RawHttpLogger.HttpResponseRecord httpResponse = RawHttpLogger.HttpResponseRecord.builder()
                .statusCode(200)
                .body(responseBody)
                .build();

        service.recordLlmCallWithRawHttp(runId, "planning",
                new TokenUsage(100, 50, 150), null,
                200L, 100L, 300L,
                "test-endpoint", "test-model", null,
                httpRequest, httpResponse, "curl ...");

        AgentRunObservabilityService.ObservabilityState state =
                objectMapper.readValue(savedJson.get(), AgentRunObservabilityService.ObservabilityState.class);
        AgentRunObservabilityService.LlmTrace trace = state.getDiagnostics().getLlmTraces().get(0);

        assertNull(trace.getInputMessages(), "parsed inputMessages must not remain on trace");
        assertNull(trace.getOutputText(), "parsed outputText must not remain on trace");
        assertNull(trace.getHttpRequest(), "raw httpRequest must not remain on trace");
        assertTrue(trace.isDetailBlobStored());

        ArgumentCaptor<String> blobCaptor = ArgumentCaptor.forClass(String.class);
        verify(stateStore).saveLlmCallDetail(eq(runId), eq(trace.getTraceId()), blobCaptor.capture());
        @SuppressWarnings("unchecked")
        Map<String, Object> blob = objectMapper.readValue(blobCaptor.getValue(), Map.class);
        @SuppressWarnings("unchecked")
        Map<String, Object> inputMessages = (Map<String, Object>) blob.get("inputMessages");
        assertNotNull(inputMessages, "HTTP body should be parsed into safe detail blob");
        assertTrue(inputMessages.containsKey("messages"));
        assertNotNull(blob.get("outputText"));
        assertNull(blob.get("httpRequest"), "raw httpRequest must live in raw content blob, not safe detail blob");
        assertNull(blob.get("httpResponse"), "raw httpResponse must live in raw content blob, not safe detail blob");

        ArgumentCaptor<String> rawCaptor = ArgumentCaptor.forClass(String.class);
        verify(stateStore).saveLlmCallRawContent(eq(runId), eq(trace.getTraceId()), rawCaptor.capture());
        @SuppressWarnings("unchecked")
        Map<String, Object> rawBlob = objectMapper.readValue(rawCaptor.getValue(), Map.class);
        assertNotNull(rawBlob.get("httpRequest"), "raw httpRequest should be persisted to raw content blob");
        assertNotNull(rawBlob.get("httpResponse"), "raw httpResponse should be persisted to raw content blob");
    }

    // ==================== 5.3 DAG 节点 ID 写入 LlmTrace ====================

    @Test
    void recordLlmCall_shouldCaptureTodoIdFromAgentContext() throws Exception {
        String runId = "test-todo-id-1";
        setupStateStore(runId);

        AgentContext.setTodoContext("todo_search_index", 1);

        service.recordLlmCall(runId, "tool_execution", new TokenUsage(200, 80, 280),
                150L, 0L, 0L, null, null, null,
                null, "执行搜索操作");

        AgentRunObservabilityService.ObservabilityState state =
                objectMapper.readValue(savedJson.get(), AgentRunObservabilityService.ObservabilityState.class);
        AgentRunObservabilityService.LlmTrace trace = state.getDiagnostics().getLlmTraces().get(0);

        assertEquals("todo_search_index", trace.getTodoId(), "todoId should come from AgentContext");
        assertEquals(1, trace.getTodoSequence(), "todoSequence should come from AgentContext");

        AgentContext.clearTodoContext();
    }

    @Test
    void recordLlmCallWithRawHttp_shouldCaptureTodoIdFromAgentContext() throws Exception {
        String runId = "test-raw-todo-id";
        setupStateStore(runId);

        AgentContext.setTodoContext("node_parallel_1", 3);

        service.recordLlmCallWithRawHttp(runId, "tool_execution",
                new TokenUsage(100, 50, 150), null,
                200L, 0L, 0L,
                "test-endpoint", "test-model", null,
                null, null, null);

        AgentRunObservabilityService.ObservabilityState state =
                objectMapper.readValue(savedJson.get(), AgentRunObservabilityService.ObservabilityState.class);
        AgentRunObservabilityService.LlmTrace trace = state.getDiagnostics().getLlmTraces().get(0);

        assertEquals("node_parallel_1", trace.getTodoId());
        assertEquals(3, trace.getTodoSequence());

        AgentContext.clearTodoContext();
    }

    // ==================== 5.4 工具输出使用独立配置限制 ====================

    @Test
    void recordToolCall_shouldUseAgentContextToolCallIdAsTraceId() throws Exception {
        String runId = "test-tool-call-id-1";
        setupStateStore(runId);
        AgentContext.setToolCallId("functions.searchWeb:0");

        service.recordToolCall(runId, "tool_execution", "searchWeb",
                Map.of("query", "512800"), "{\"ok\":true}",
                50L, true, false, false, null, null, 0, 0, null);

        AgentRunObservabilityService.ObservabilityState state =
                objectMapper.readValue(savedJson.get(), AgentRunObservabilityService.ObservabilityState.class);
        assertEquals("functions.searchWeb:0", state.getDiagnostics().getToolTraces().get(0).getTraceId());
        AgentContext.clearToolCallId();
    }

    @Test
    void recordToolCall_shouldUseToolTraceOutputLimit() throws Exception {
        String runId = "test-tool-output-1";
        setupStateStore(runId);

        // Set tool trace limit to 50 chars (much smaller than llm trace limit)
        ReflectionTestUtils.setField(service, "toolTraceMaxOutputChars", 50);

        String longOutput = "A".repeat(100);

        service.recordToolCall(runId, "tool_execution", "searchIndex",
                Map.of("keyword", "test"), longOutput,
                100L, true, false, false, null, null, 0, 0, null);

        AgentRunObservabilityService.ObservabilityState state =
                objectMapper.readValue(savedJson.get(), AgentRunObservabilityService.ObservabilityState.class);
        AgentRunObservabilityService.ToolTrace trace = state.getDiagnostics().getToolTraces().get(0);

        assertNull(trace.getOutput(), "full output must not remain on observability trace");
        assertNotNull(trace.getOutputPreview(), "safe preview kept on trace index");
        assertTrue(trace.getOutputPreview().length() < longOutput.length(),
                "preview should be truncated by tool-trace-specific limit");
        assertTrue(trace.getOutputPreview().contains("[truncated]"), "preview should contain truncation marker");
        assertTrue(trace.getOutputPreview().length() <= OBSERVABILITY_PREVIEW_MAX_CHARS + 20);
        assertTrue(trace.isDetailBlobStored());

        ArgumentCaptor<String> blobCaptor = ArgumentCaptor.forClass(String.class);
        verify(stateStore).saveToolCallDetail(eq(runId), eq(trace.getTraceId()), blobCaptor.capture());
        @SuppressWarnings("unchecked")
        Map<String, Object> blob = objectMapper.readValue(blobCaptor.getValue(), Map.class);
        String blobOutput = String.valueOf(blob.get("output"));
        assertTrue(blobOutput.length() < longOutput.length());
        assertTrue(blobOutput.contains("[truncated]"));
    }

    @Test
    void recordToolCall_shouldKeepShortOutputInDetailBlobNotTrace() throws Exception {
        String runId = "test-tool-output-2";
        setupStateStore(runId);

        String shortOutput = "{\"ok\":true,\"data\":[]}";

        service.recordToolCall(runId, "tool_execution", "searchIndex",
                Map.of("keyword", "test"), shortOutput,
                100L, true, false, false, null, null, 0, 0, null);

        AgentRunObservabilityService.ObservabilityState state =
                objectMapper.readValue(savedJson.get(), AgentRunObservabilityService.ObservabilityState.class);
        AgentRunObservabilityService.ToolTrace trace = state.getDiagnostics().getToolTraces().get(0);

        assertNull(trace.getOutput(), "full output must not remain on observability trace");
        assertEquals(shortOutput, trace.getOutputPreview(), "short output preview kept on trace index");
        assertTrue(trace.isDetailBlobStored());

        ArgumentCaptor<String> blobCaptor = ArgumentCaptor.forClass(String.class);
        verify(stateStore).saveToolCallDetail(eq(runId), eq(trace.getTraceId()), blobCaptor.capture());
        @SuppressWarnings("unchecked")
        Map<String, Object> blob = objectMapper.readValue(blobCaptor.getValue(), Map.class);
        assertEquals(shortOutput, blob.get("output"));
    }

    @Test
    void attachObservabilityToSnapshot_shouldAttachRagObservabilityFromToolDetailBlob() throws Exception {
        String runId = "test-rag-observability-1";
        setupStateStore(runId);
        Map<String, String> toolDetails = new ConcurrentHashMap<>();
        doAnswer(inv -> {
            toolDetails.put(inv.getArgument(1), inv.getArgument(2));
            return null;
        }).when(stateStore).saveToolCallDetail(eq(runId), anyString(), anyString());
        when(stateStore.loadToolCallDetail(eq(runId), anyString()))
                .thenAnswer(inv -> Optional.ofNullable(toolDetails.get(inv.getArgument(1))));

        AgentContext.setToolCallId("rag-call-1");
        service.recordToolCall(runId, "tool_execution", "ragSearch",
                Map.of("query", "Alpha"),
                """
                {"ok":true,"data":{"summary":{"hit_count":1,"omitted_count":0,"visible_chars":120},"rawRef":"raw_ref_001","top_refs":[{"ref_id":"rag_ref_001","source_key":"oss://a#chunk=0"}]}}
                """,
                100L, true, false, false, null, null, 0, 0, null);
        AgentContext.clearToolCallId();

        String output = service.attachObservabilityToSnapshot(
                runId,
                "{\"answer_markdown\":\"答案 <rag-cite ref=\\\"rag_ref_001\\\" />\"}",
                AgentRunStatus.COMPLETED
        );

        JsonNode root = objectMapper.readTree(output);
        JsonNode rag = root.path("observability").path("rag_observability");
        assertFalse(rag.isMissingNode(), "RAG observability should be attached when RAG signal exists");
        assertEquals("rag_ref_001", rag.path("aggregate").path("final_answer_cited_refs").get(0).asText());
        assertEquals(1, rag.path("aggregate").path("visible_count").asInt());
    }

    @Test
    void attachObservabilityToSnapshot_withoutRagSignalShouldKeepNoRagField() throws Exception {
        String runId = "test-rag-observability-empty";
        setupStateStore(runId);

        service.initializeRun(runId, "endpoint", "model");
        String output = service.attachObservabilityToSnapshot(
                runId,
                "{\"answer_markdown\":\"普通答案 [1]\"}",
                AgentRunStatus.COMPLETED
        );

        JsonNode root = objectMapper.readTree(output);
        assertTrue(root.path("observability").path("rag_observability").isMissingNode());
    }

    @Test
    @SuppressWarnings("unchecked")
    void terminalPreviewIsPureAndCommitWritesOnceThenRemovesLock() throws Exception {
        String runId = "test-terminal-preview";
        setupStateStore(runId);
        service.initializeRun(runId, "endpoint", "model");
        Map<String, Object> locks = (Map<String, Object>) ReflectionTestUtils.getField(service, "locks");
        assertNotNull(locks);
        assertTrue(locks.containsKey(runId));
        String persistedSnapshotBeforePreview = savedJson.get();
        clearInvocations(stateStore);

        AgentRunObservabilityService.TerminalSnapshotCandidate candidate =
                service.prepareTerminalSnapshot(
                        runId,
                        "{\"answer_markdown\":\"failed\"}",
                        AgentRunStatus.FAILED,
                        "ExternalToolFailure",
                        "stale worker failed");

        verify(stateStore, never()).saveObservability(eq(runId), anyString());
        assertTrue(locks.containsKey(runId), "preview must not clean the run lock");
        assertEquals(persistedSnapshotBeforePreview, savedJson.get(),
                "preview must leave persisted observability unchanged");
        JsonNode persistedBeforeCas = objectMapper.readTree(savedJson.get());
        assertEquals("EXECUTING", persistedBeforeCas.path("summary").path("status").asText());
        JsonNode prepared = objectMapper.readTree(candidate.snapshotJson()).path("observability");
        assertEquals("FAILED", prepared.path("summary").path("status").asText());
        assertTrue(prepared.path("summary").path("completedAtMillis").asLong() > 0);
        assertEquals("ExternalToolFailure",
                prepared.path("diagnostics").path("lastErrorType").asText());
        assertEquals("stale worker failed",
                prepared.path("diagnostics").path("lastErrorMessage").asText());

        service.commitTerminalSnapshot(candidate);

        verify(stateStore, times(1)).saveObservability(runId, candidate.observabilityJson());
        assertFalse(locks.containsKey(runId), "winner commit must clean the run lock");
    }

    @Test
    @SuppressWarnings("unchecked")
    void nonTerminalSnapshotKeepsImmediatePersistenceAndRunLock() throws Exception {
        String runId = "test-waiting-snapshot";
        setupStateStore(runId);
        service.initializeRun(runId, "endpoint", "model");
        Map<String, Object> locks = (Map<String, Object>) ReflectionTestUtils.getField(service, "locks");
        assertNotNull(locks);
        assertTrue(locks.containsKey(runId));
        clearInvocations(stateStore);

        String output = service.attachObservabilityToSnapshot(
                runId, "{\"answer_markdown\":\"paused\"}", AgentRunStatus.WAITING);

        verify(stateStore, times(2)).saveObservability(eq(runId), anyString());
        assertTrue(locks.containsKey(runId), "non-terminal snapshot must retain the run lock");
        assertEquals("WAITING",
                objectMapper.readTree(savedJson.get()).path("summary").path("status").asText());
        assertEquals("WAITING",
                objectMapper.readTree(output).path("observability").path("summary").path("status").asText());
    }

    // ==================== ToolTrace backward compat ====================

    @Test
    void toolTrace_setOutputPreview_shouldSetPreviewFieldNotOutput() {
        AgentRunObservabilityService.ToolTrace trace = new AgentRunObservabilityService.ToolTrace();
        trace.setOutputPreview("test value");
        assertEquals("test value", trace.getOutputPreview());
        assertNull(trace.getOutput());
    }

    // ==================== LlmTrace without TodoContext ====================

    @Test
    void recordLlmCall_withoutTodoContext_shouldHaveEmptyTodoId() throws Exception {
        String runId = "test-no-todo";
        setupStateStore(runId);

        AgentContext.clear(); // ensure no context

        service.recordLlmCall(runId, "planning", new TokenUsage(100, 50, 150),
                100L, 0L, 0L, null, null, null,
                null, "some response");

        AgentRunObservabilityService.ObservabilityState state =
                objectMapper.readValue(savedJson.get(), AgentRunObservabilityService.ObservabilityState.class);
        AgentRunObservabilityService.LlmTrace trace = state.getDiagnostics().getLlmTraces().get(0);

        assertEquals("", trace.getTodoId(), "todoId should be empty when not set");
        assertNull(trace.getTodoSequence(), "todoSequence should be null when not set");
    }
}
