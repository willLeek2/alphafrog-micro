package world.willfrog.agent.platform.service;

import world.willfrog.agent.platform.service.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.TokenUsage;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.agent.platform.config.AgentLlmProperties;
import world.willfrog.agent.platform.context.AgentContext;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DashScopeChatModelTest {

    @Test
    void supportsThinking_shouldOnlyMatchQwen35AndQwen36Prefixes() {
        DashScopeChatModel model = newModel("qwen3.6-max-preview", true);

        assertTrue(invokeSupportsThinking(model, "qwen3.6-max-preview"));
        assertTrue(invokeSupportsThinking(model, "qwen3.6-plus"));
        assertTrue(invokeSupportsThinking(model, "qwen3.5-plus"));
        assertTrue(invokeSupportsThinking(model, "qwen3.5-flash"));
        assertTrue(invokeSupportsThinking(model, "QWEN3.6-MAX-PREVIEW"));

        // 旧版 qwen3-max / qwq 已不再被识别为 thinking 模型
        assertFalse(invokeSupportsThinking(model, "qwen3-max"));
        assertFalse(invokeSupportsThinking(model, "qwq-plus"));
        assertFalse(invokeSupportsThinking(model, "qwen-plus"));
        assertFalse(invokeSupportsThinking(model, ""));
        assertFalse(invokeSupportsThinking(model, null));
    }

    @Test
    void applyThinkingConfig_shouldEnableWhenFeatureOnAndModelSupports() {
        DashScopeChatModel model = newModel("qwen3.6-max-preview", true);
        Map<String, Object> request = new LinkedHashMap<>();

        ReflectionTestUtils.invokeMethod(model, "applyThinkingConfig", request, java.util.List.of());

        assertEquals(Boolean.TRUE, request.get("enable_thinking"));
        assertEquals(38912, request.get("thinking_budget"));
    }

    @Test
    void applyThinkingConfig_shouldSkipWhenFeatureDisabled() {
        DashScopeChatModel model = newModel("qwen3.6-max-preview", false);
        Map<String, Object> request = new LinkedHashMap<>();

        ReflectionTestUtils.invokeMethod(model, "applyThinkingConfig", request, java.util.List.of());

        assertTrue(request.isEmpty());
    }

    @Test
    void applyThinkingConfig_shouldSkipForUnsupportedModels() {
        // 即使 enableThinking=true，但 qwen-plus 不在支持列表内
        DashScopeChatModel model = newModel("qwen-plus", true);
        Map<String, Object> request = new LinkedHashMap<>();

        ReflectionTestUtils.invokeMethod(model, "applyThinkingConfig", request, java.util.List.of());

        assertTrue(request.isEmpty());
    }

    @Test
    void applyThinkingConfig_shouldCapThinkingBudgetWhenMaxCompletionTokensTooSmall() {
        DashScopeChatModel model = newModel("qwen3.6-flash", true);
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("max_completion_tokens", 8192);

        ReflectionTestUtils.invokeMethod(model, "applyThinkingConfig", request, java.util.List.of());

        assertEquals(Boolean.TRUE, request.get("enable_thinking"));
        assertEquals(8191, request.get("thinking_budget"));
    }

    @Test
    void applyThinkingConfig_shouldKeepDefaultThinkingBudgetWhenMaxCompletionTokensLargeEnough() {
        DashScopeChatModel model = newModel("qwen3.6-flash", true);
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("max_completion_tokens", 40000);

        ReflectionTestUtils.invokeMethod(model, "applyThinkingConfig", request, java.util.List.of());

        assertEquals(Boolean.TRUE, request.get("enable_thinking"));
        assertEquals(38912, request.get("thinking_budget"));
    }

    @Test
    void extractThinkingContent_shouldSplitThinkTags() {
        DashScopeChatModel model = newModel("qwen3.6-max-preview", true);

        Object thinkingContent = ReflectionTestUtils.invokeMethod(
                model,
                "extractThinkingContent",
                "<think>先推理A</think>结论A<think>再推理B</think>结论B"
        );

        assertEquals("结论A结论B", ReflectionTestUtils.invokeMethod(thinkingContent, "content"));
        assertEquals("先推理A\n再推理B", ReflectionTestUtils.invokeMethod(thinkingContent, "thinking"));
    }

    @Test
    void extractThinkingContent_shouldHandleNullOrBlank() {
        DashScopeChatModel model = newModel("qwen3.6-max-preview", true);

        Object empty = ReflectionTestUtils.invokeMethod(model, "extractThinkingContent", (Object) null);
        assertEquals("", ReflectionTestUtils.invokeMethod(empty, "thinking"));
    }

    @Test
    void reportLlmCall_shouldPassLlmCallIdAsTraceIdOverride() {
        AgentContext.clear();
        AgentContext.setRunId("run-dashscope-trace");
        AgentRunObservabilityService observabilityService = mock(AgentRunObservabilityService.class);
        when(observabilityService.recordLlmCallWithRawHttp(
                eq("run-dashscope-trace"),
                anyString(),
                any(),
                any(),
                anyLong(),
                anyLong(),
                anyLong(),
                anyString(),
                anyString(),
                isNull(),
                isNull(),
                isNull(),
                isNull(),
                isNull(),
                isNull(),
                eq("llm-call-1")
        )).thenReturn("llm-call-1");
        DashScopeChatModel model = new DashScopeChatModel(
                new ObjectMapper(),
                "https://dashscope-intl.aliyuncs.com/compatible-mode/v1",
                "dashscope-key",
                "qwen-plus",
                0.6D,
                1024,
                mock(RawHttpLogger.class),
                observabilityService,
                "dashscope",
                true,
                mock(AgentLlmLocalConfigLoader.class),
                mock(AgentRunEventService.class),
                mock(LangchainLlmLatencyWindow.class)
        );

        String traceId = ReflectionTestUtils.invokeMethod(
                model,
                "reportLlmCall",
                "llm-call-1",
                null,
                null,
                null,
                100L,
                50L,
                null,
                null,
                null
        );

        assertEquals("llm-call-1", traceId);
        assertTrue(AgentContext.consumeProviderLlmTraceId() == null);
        AgentContext.clear();
    }

    @Test
    void recordBillingWithoutRawHttp_shouldPassTokenUsageAndTraceIdWithNullHttp() {
        AgentContext.clear();
        AgentContext.setRunId("run-dashscope-billing");
        AgentContext.setPhase("planning");
        AgentRunObservabilityService observabilityService = mock(AgentRunObservabilityService.class);
        TokenUsage tokenUsage = new TokenUsage(12, 4, 16);
        when(observabilityService.recordLlmCallWithRawHttp(
                eq("run-dashscope-billing"),
                eq("planning"),
                eq(tokenUsage),
                eq(7),
                eq(50L),
                eq(100L),
                eq(150L),
                eq("dashscope"),
                eq("qwen-plus"),
                isNull(),
                isNull(),
                isNull(),
                isNull(),
                isNull(),
                isNull(),
                eq(List.of()),
                eq("llm-call-billing")
        )).thenReturn("llm-call-billing");
        DashScopeChatModel model = new DashScopeChatModel(
                new ObjectMapper(),
                "https://dashscope-intl.aliyuncs.com/compatible-mode/v1",
                "dashscope-key",
                "qwen-plus",
                0.6D,
                1024,
                mock(RawHttpLogger.class),
                observabilityService,
                "dashscope",
                true,
                mock(AgentLlmLocalConfigLoader.class),
                mock(AgentRunEventService.class),
                mock(LangchainLlmLatencyWindow.class)
        );

        String traceId = ReflectionTestUtils.invokeMethod(
                model,
                "recordBillingWithoutRawHttp",
                "llm-call-billing",
                tokenUsage,
                7,
                100L,
                50L,
                null,
                null,
                null,
                List.of()
        );

        assertEquals("llm-call-billing", traceId);
        AgentContext.clear();
    }

    @Test
    void recordObservability_shouldBillWithoutRawHttpWhenCaptureOff() {
        AgentContext.clear();
        AgentContext.setRunId("run-dashscope-no-capture");
        AgentContext.setPhase("execution");
        AgentRunObservabilityService observabilityService = mock(AgentRunObservabilityService.class);
        TokenUsage tokenUsage = new TokenUsage(8, 2, 10);
        when(observabilityService.recordLlmCallWithRawHttp(
                eq("run-dashscope-no-capture"),
                eq("execution"),
                eq(tokenUsage),
                eq(3),
                anyLong(),
                anyLong(),
                anyLong(),
                eq("dashscope"),
                eq("qwen-plus"),
                isNull(),
                isNull(),
                isNull(),
                isNull(),
                isNull(),
                isNull(),
                eq(List.of()),
                eq("llm-call-no-capture")
        )).thenReturn("llm-call-no-capture");
        DashScopeChatModel model = new DashScopeChatModel(
                new ObjectMapper(),
                "https://dashscope-intl.aliyuncs.com/compatible-mode/v1",
                "dashscope-key",
                "qwen-plus",
                0.6D,
                1024,
                mock(RawHttpLogger.class),
                observabilityService,
                "dashscope",
                true,
                mock(AgentLlmLocalConfigLoader.class),
                mock(AgentRunEventService.class),
                mock(LangchainLlmLatencyWindow.class)
        );

        String traceId = ReflectionTestUtils.invokeMethod(
                model,
                "recordObservability",
                false,
                "llm-call-no-capture",
                tokenUsage,
                3,
                null,
                null,
                null,
                100L,
                40L,
                null,
                null,
                null,
                List.of()
        );

        assertEquals("llm-call-no-capture", traceId);
        AgentContext.clear();
    }

    @Test
    void recordObservability_shouldRecordErrorWhenCaptureOffAndNoTokens() {
        AgentContext.clear();
        AgentContext.setRunId("run-dashscope-error");
        AgentRunObservabilityService observabilityService = mock(AgentRunObservabilityService.class);
        when(observabilityService.recordLlmCallWithRawHttp(
                eq("run-dashscope-error"),
                anyString(),
                isNull(),
                isNull(),
                anyLong(),
                anyLong(),
                anyLong(),
                eq("dashscope"),
                eq("qwen-plus"),
                eq("INTERRUPTED"),
                isNull(),
                isNull(),
                isNull(),
                isNull(),
                isNull(),
                eq(List.of()),
                eq("llm-call-error")
        )).thenReturn("llm-call-error");
        DashScopeChatModel model = new DashScopeChatModel(
                new ObjectMapper(),
                "https://dashscope-intl.aliyuncs.com/compatible-mode/v1",
                "dashscope-key",
                "qwen-plus",
                0.6D,
                1024,
                mock(RawHttpLogger.class),
                observabilityService,
                "dashscope",
                true,
                mock(AgentLlmLocalConfigLoader.class),
                mock(AgentRunEventService.class),
                mock(LangchainLlmLatencyWindow.class)
        );

        String traceId = ReflectionTestUtils.invokeMethod(
                model,
                "recordObservability",
                false,
                "llm-call-error",
                null,
                null,
                null,
                null,
                null,
                100L,
                10L,
                "INTERRUPTED",
                null,
                null,
                List.of()
        );

        assertEquals("llm-call-error", traceId);
        AgentContext.clear();
    }

    @Test
    void extractCachedTokensFromUsage_shouldReadDashScopePromptDetails() {
        DashScopeChatModel model = newModel("qwen-plus", true);
        Map<String, Object> usage = new LinkedHashMap<>();
        usage.put("prompt_tokens", 5000);
        usage.put("completion_tokens", 100);
        usage.put("prompt_tokens_details", Map.of("cached_tokens", 4500));

        Integer cached = ReflectionTestUtils.invokeMethod(model, "extractCachedTokensFromUsage", usage);

        assertEquals(4500, cached);
    }

    @Test
    void doChat_shouldCheckBudgetBeforeNetworkAttempt() {
        DashScopeChatModel model = newModel("qwen-plus", true);
        AgentRunBudgetService budgetService = mock(AgentRunBudgetService.class);
        doThrow(new IllegalStateException("budget exceeded"))
                .when(budgetService).checkBeforeLlmCall();
        model.setBudgetService(budgetService);

        ChatRequest request = ChatRequest.builder()
                .messages(List.of(new UserMessage("hello")))
                .build();

        assertThrows(IllegalStateException.class, () -> model.doChat(request));
        verify(budgetService).checkBeforeLlmCall();
        verify(budgetService, never()).checkHttpAttempt(anyInt());
    }

    @Test
    void doChat_shouldReturnResponseWhenObservabilityWriteFails() throws Exception {
        AgentContext.clear();
        AgentContext.setRunId("run-obs-fail");
        AgentContext.setUserId("user-obs-fail");
        AgentContext.setPhase("execution");
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        byte[] body = ("{\"id\":\"chatcmpl-obs\",\"choices\":[{\"index\":0,"
                + "\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},\"finish_reason\":\"stop\"}],"
                + "\"usage\":{\"prompt_tokens\":8,\"completion_tokens\":2,\"total_tokens\":10}}")
                .getBytes(StandardCharsets.UTF_8);
        server.createContext("/v1/chat/completions", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            AgentRunObservabilityService observabilityService = mock(AgentRunObservabilityService.class);
            when(observabilityService.isCaptureLlmRequestsEnabled(any())).thenReturn(false);
            when(observabilityService.recordLlmCallWithRawHttp(
                    anyString(), anyString(), any(), any(), anyLong(), anyLong(), anyLong(),
                    anyString(), anyString(), any(), any(), any(), any(), any(), any(), any(), anyString()
            )).thenThrow(new IllegalStateException("redis write failed"));
            DashScopeChatModel model = new DashScopeChatModel(
                    new ObjectMapper(),
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/v1",
                    "dashscope-key",
                    "qwen-plus",
                    0.6D,
                    1024,
                    mock(RawHttpLogger.class),
                    observabilityService,
                    "dashscope",
                    true,
                    mock(AgentLlmLocalConfigLoader.class),
                    mock(AgentRunEventService.class),
                    mock(LangchainLlmLatencyWindow.class)
            );
            ChatRequest request = ChatRequest.builder()
                    .messages(List.of(new UserMessage("hello")))
                    .toolSpecifications(List.of(
                            ToolSpecification.builder().name("noop").description("noop").build()))
                    .build();

            ChatResponse response = model.doChat(request);

            assertEquals("ok", response.aiMessage().text());
            assertEquals(10, response.metadata().tokenUsage().totalTokenCount());
        } finally {
            server.stop(0);
            AgentContext.clear();
        }
    }

    // ==================== structured output 禁 thinking 回归测试 ====================

    @Test
    void applyRequestFormatting_shouldSetJsonObjectAndDisableThinking_whenStructuredOutputEnabled() {
        AgentContext.clear();
        AgentContext.setStructuredOutputSpec(
                new AgentContext.StructuredOutputSpec("test_schema", false, Map.of("type", "object"), false, true)
        );
        DashScopeChatModel model = newModel("qwen3.6-max-preview", true);
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("stream", true);

        model.applyRequestFormatting(request, List.of(), true);

        assertTrue(request.containsKey("response_format"));
        assertEquals("json_object", ((Map<?, ?>) request.get("response_format")).get("type"));
        assertFalse(request.containsKey("enable_thinking"), "structured output 时不应开启 enable_thinking");
        assertFalse(request.containsKey("thinking_budget"), "structured output 时不应设置 thinking_budget");

        AgentContext.clear();
    }

    @Test
    void applyRequestFormatting_shouldEnableThinking_whenStructuredOutputDisabled() {
        AgentContext.clear();
        // 不设置 StructuredOutputSpec，模拟普通（非结构化）请求
        DashScopeChatModel model = newModel("qwen3.6-max-preview", true);
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("stream", true);

        model.applyRequestFormatting(request, List.of(), true);

        assertEquals(Boolean.TRUE, request.get("enable_thinking"), "普通请求应开启 thinking");
        assertEquals(38912, request.get("thinking_budget"), "普通请求应设置默认 thinking_budget");
        assertFalse(request.containsKey("response_format"), "普通请求不应设置 response_format");

        AgentContext.clear();
    }

    @Test
    void applyRequestFormatting_shouldDisableThinking_whenStructuredOutputEnabledInConfig() {
        AgentContext.clear();
        AgentLlmLocalConfigLoader loader = mockStructuredOutputLoader(null);
        DashScopeChatModel model = newModel("qwen3.6-max-preview", true, mock(AgentRunEventService.class), loader);
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("stream", true);

        model.applyRequestFormatting(request, List.of(), true);

        assertFalse(request.containsKey("response_format"), "没有当前 StructuredOutputSpec 时不应强行进入 JSON Mode");
        assertFalse(request.containsKey("enable_thinking"), "配置启用 structuredOutput 后，DashScope 请求统一禁用 thinking");
        assertFalse(request.containsKey("thinking_budget"), "配置启用 structuredOutput 后，DashScope 请求统一禁用 thinking_budget");

        AgentContext.clear();
    }

    @Test
    void applyRequestFormatting_shouldEnableThinking_whenStructuredOutputDisabledInConfig() {
        AgentContext.clear();
        AgentLlmLocalConfigLoader loader = mockStructuredOutputLoader(false);
        DashScopeChatModel model = newModel("qwen3.6-max-preview", true, mock(AgentRunEventService.class), loader);
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("stream", true);

        model.applyRequestFormatting(request, List.of(), true);

        assertEquals(Boolean.TRUE, request.get("enable_thinking"));
        assertEquals(38912, request.get("thinking_budget"));
        assertFalse(request.containsKey("response_format"));

        AgentContext.clear();
    }

    @Test
    void applyRequestFormatting_shouldDisableThinking_whenStreamIsFalseEvenWithoutStructuredOutput() {
        AgentContext.clear();
        // stream=false 时，即使 structured output 未启用，也不应开启 thinking
        DashScopeChatModel model = newModel("qwen3.6-max-preview", true);
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("stream", false);

        model.applyRequestFormatting(request, List.of(), false);

        assertFalse(request.containsKey("enable_thinking"), "stream=false 时不应开启 thinking");
        assertFalse(request.containsKey("thinking_budget"), "stream=false 时不应设置 thinking_budget");
        assertFalse(request.containsKey("response_format"));

        AgentContext.clear();
    }

    @Test
    @SuppressWarnings("unchecked")
    void emitLlmEvents_shouldAppendDashScopeLiveEvents() {
        AgentContext.clear();
        AgentContext.setRunId("run-dashscope-live");
        AgentContext.setUserId("user-1");
        AgentContext.setPhase("planning");
        AgentRunEventService eventService = mock(AgentRunEventService.class);
        DashScopeChatModel model = newModel("qwen3.6-flash", true, eventService);

        ReflectionTestUtils.invokeMethod(model, "emitLlmCallStarted", "trace-live-1", true);
        ReflectionTestUtils.invokeMethod(
                model,
                "emitLlmCallDelta",
                "trace-live-1",
                new StreamingProgressTracker.StreamingProgressSnapshot(12, 8, 0, 20, 3, 2000L, 10.0)
        );
        ReflectionTestUtils.invokeMethod(
                model,
                "emitLlmCallFinished",
                "trace-live-1",
                null,
                2500L,
                null,
                "dashscope-generation-1",
                null,
                "obs-trace-1"
        );

        ArgumentCaptor<String> eventTypeCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Object> payloadCaptor = ArgumentCaptor.forClass(Object.class);
        verify(eventService, times(3)).append(
                eq("run-dashscope-live"),
                eq("user-1"),
                eventTypeCaptor.capture(),
                payloadCaptor.capture()
        );

        assertEquals(List.of("LLM_CALL_STARTED", "LLM_CALL_DELTA", "LLM_CALL_FINISHED"),
                eventTypeCaptor.getAllValues());
        Map<String, Object> startedPayload = (Map<String, Object>) payloadCaptor.getAllValues().get(0);
        assertEquals("trace-live-1", startedPayload.get("llm_call_id"));
        assertEquals("trace-live-1", startedPayload.get("trace_id"));
        Map<String, Object> deltaPayload = (Map<String, Object>) payloadCaptor.getAllValues().get(1);
        assertEquals("trace-live-1", deltaPayload.get("llm_call_id"));
        assertEquals("trace-live-1", deltaPayload.get("trace_id"));
        assertEquals(12, deltaPayload.get("content_chars"));
        assertEquals(8, deltaPayload.get("reasoning_chars"));
        assertEquals(5, deltaPayload.get("estimated_output_tokens"));
        Map<String, Object> finishedPayload = (Map<String, Object>) payloadCaptor.getAllValues().get(2);
        assertEquals("dashscope-generation-1", finishedPayload.get("generation_id"));
        assertEquals("obs-trace-1", finishedPayload.get("observability_trace_id"));

        AgentContext.clear();
    }

    private static boolean invokeSupportsThinking(DashScopeChatModel model, String name) {
        Boolean result = ReflectionTestUtils.invokeMethod(model, "supportsThinking", name);
        return Boolean.TRUE.equals(result);
    }

    private DashScopeChatModel newModel(String modelName, boolean enableThinking) {
        return newModel(modelName, enableThinking, mock(AgentRunEventService.class));
    }

    private DashScopeChatModel newModel(String modelName, boolean enableThinking, AgentRunEventService eventService) {
        return newModel(modelName, enableThinking, eventService, mock(AgentLlmLocalConfigLoader.class));
    }

    private DashScopeChatModel newModel(String modelName,
                                        boolean enableThinking,
                                        AgentRunEventService eventService,
                                        AgentLlmLocalConfigLoader localConfigLoader) {
        return new DashScopeChatModel(
                new ObjectMapper(),
                "https://dashscope-intl.aliyuncs.com/compatible-mode/v1",
                "dashscope-key",
                modelName,
                0.6D,
                1024,
                mock(RawHttpLogger.class),
                mock(AgentRunObservabilityService.class),
                "dashscope",
                enableThinking,
                localConfigLoader,
                eventService,
                mock(LangchainLlmLatencyWindow.class)
        );
    }

    private AgentLlmLocalConfigLoader mockStructuredOutputLoader(Boolean enabled) {
        AgentLlmProperties properties = new AgentLlmProperties();
        AgentLlmProperties.Runtime runtime = new AgentLlmProperties.Runtime();
        AgentLlmProperties.Planning planning = new AgentLlmProperties.Planning();
        AgentLlmProperties.StructuredOutput structuredOutput = new AgentLlmProperties.StructuredOutput();
        structuredOutput.setEnabled(enabled);
        planning.setStructuredOutput(structuredOutput);
        runtime.setPlanning(planning);
        properties.setRuntime(runtime);
        AgentLlmLocalConfigLoader loader = mock(AgentLlmLocalConfigLoader.class);
        when(loader.current()).thenReturn(Optional.of(properties));
        return loader;
    }
}
