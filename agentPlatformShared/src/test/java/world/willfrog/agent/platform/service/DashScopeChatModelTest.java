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
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlocked;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlockedException;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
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

    // ── 运行轨迹长期留存：流式/非流式成功路径挂接、异常隔离 ──

    @Test
    void doChat_streamingSuccess_shouldWriteTraceDetailOnceWithAggregatedRawContent() throws Exception {
        AgentContext.clear();
        AgentContext.setRunId("run-ds-stream");
        AgentContext.setUserId("user-ds");
        AgentContext.setPhase("execution");
        String sse = """
                data: {"id":"gen-ds-1","object":"chat.completion.chunk","created":1,"model":"qwen-plus","choices":[{"index":0,"delta":{"role":"assistant","content":"<think>先推"},"finish_reason":null}]}

                data: {"id":"gen-ds-1","object":"chat.completion.chunk","created":1,"model":"qwen-plus","choices":[{"index":0,"delta":{"content":"理</think>最终"},"finish_reason":null}]}

                data: {"id":"gen-ds-1","object":"chat.completion.chunk","created":1,"model":"qwen-plus","choices":[{"index":0,"delta":{"content":"答案"},"finish_reason":null}]}

                data: {"id":"gen-ds-1","object":"chat.completion.chunk","created":1,"model":"qwen-plus","choices":[{"index":0,"delta":{},"finish_reason":"stop"}],"usage":{"prompt_tokens":5,"completion_tokens":6,"total_tokens":11}}

                data: [DONE]

                """;
        HttpServer server = startServer(200, "text/event-stream", sse,
                Map.of("X-Response-Trace", "ds-resp-header-1"));
        try {
            AgentRunEventService eventService = mock(AgentRunEventService.class);
            AgentRunObservabilityService observabilityService = mock(AgentRunObservabilityService.class);
            AgentRunTraceDetailWriter writer = mock(AgentRunTraceDetailWriter.class);
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            DashScopeChatModel model = newTraceModel(baseUrl, observabilityService, eventService, writer);

            OffsetDateTime before = OffsetDateTime.now();
            ChatResponse response = model.doChat(ChatRequest.builder()
                    .messages(List.of(new UserMessage("你好DashScope")))
                    .build());
            OffsetDateTime after = OffsetDateTime.now();

            // 现有 <think> 展示逻辑保持不变：返回给调用方的是去掉标签后的正文。
            assertEquals("最终答案", response.aiMessage().text());
            assertEquals(11, response.metadata().tokenUsage().totalTokenCount());

            ArgumentCaptor<String> runIdCaptor = ArgumentCaptor.forClass(String.class);
            ArgumentCaptor<String> traceIdCaptor = ArgumentCaptor.forClass(String.class);
            ArgumentCaptor<OffsetDateTime> occurredCaptor = ArgumentCaptor.forClass(OffsetDateTime.class);
            ArgumentCaptor<String> promptCaptor = ArgumentCaptor.forClass(String.class);
            ArgumentCaptor<String> reasoningCaptor = ArgumentCaptor.forClass(String.class);
            ArgumentCaptor<String> outputCaptor = ArgumentCaptor.forClass(String.class);
            ArgumentCaptor<AgentRunTraceRawHttp> rawCaptor = ArgumentCaptor.forClass(AgentRunTraceRawHttp.class);
            verify(writer, times(1)).writeModelCall(runIdCaptor.capture(), traceIdCaptor.capture(),
                    occurredCaptor.capture(), promptCaptor.capture(), reasoningCaptor.capture(),
                    outputCaptor.capture(), rawCaptor.capture());

            assertEquals("run-ds-stream", runIdCaptor.getValue());
            assertTrue(traceIdCaptor.getValue().matches("[0-9a-f]{32}"), traceIdCaptor.getValue());
            // 思维链沿用现有 <think> 提取结果；模型输出正文保留模型原始正文（含标签，不取清洗后的展示文本）。
            assertEquals("先推理", reasoningCaptor.getValue());
            assertEquals("<think>先推理</think>最终答案", outputCaptor.getValue());
            OffsetDateTime occurredAt = occurredCaptor.getValue();
            assertNotNull(occurredAt);
            assertFalse(occurredAt.isBefore(before.minusSeconds(1)));
            assertFalse(occurredAt.isAfter(after.plusSeconds(1)));

            String prompt = promptCaptor.getValue();
            assertTrue(prompt.contains("你好DashScope"), prompt);
            assertTrue(prompt.contains("\"stream\":true"), prompt);
            assertTrue(prompt.contains("\"model\":\"qwen-plus\""), prompt);

            AgentRunTraceRawHttp rawHttp = rawCaptor.getValue();
            assertNotNull(rawHttp);
            assertEquals(baseUrl + "/chat/completions", rawHttp.requestUrl());
            assertEquals("POST", rawHttp.requestMethod());
            assertEquals("Bearer dashscope-key", rawHttp.requestHeaders().get("Authorization"));
            assertEquals(prompt, rawHttp.requestBody());
            assertEquals(200, rawHttp.responseStatusCode());
            assertTrue(rawHttp.responseHeaders().entrySet().stream()
                            .anyMatch(e -> e.getKey().equalsIgnoreCase("X-Response-Trace")
                                    && "ds-resp-header-1".equals(e.getValue())),
                    rawHttp.responseHeaders().toString());
            assertTrue(rawHttp.responseBody().contains("最终答案"), rawHttp.responseBody());
            assertTrue(rawHttp.responseBody().contains("先推理"), rawHttp.responseBody());
            assertFalse(rawHttp.responseBody().startsWith("data:"));

            ArgumentCaptor<Object> payloadCaptor = ArgumentCaptor.forClass(Object.class);
            verify(eventService).append(eq("run-ds-stream"), eq("user-ds"), eq("LLM_CALL_FINISHED"),
                    payloadCaptor.capture());
            @SuppressWarnings("unchecked")
            Map<String, Object> finishedPayload = (Map<String, Object>) payloadCaptor.getValue();
            assertEquals(traceIdCaptor.getValue(), finishedPayload.get("llm_call_id"));
        } finally {
            server.stop(0);
            AgentContext.clear();
        }
    }

    @Test
    void doChat_nonStreamingSuccess_shouldWriteTraceDetailWithRawResponseBody() throws Exception {
        AgentContext.clear();
        AgentContext.setRunId("run-ds-nonstream");
        AgentContext.setUserId("user-ds");
        AgentContext.setPhase("execution");
        String responseJson = "{\"id\":\"chatcmpl-ds-nonstream\",\"object\":\"chat.completion\",\"created\":1,"
                + "\"model\":\"qwen-plus\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\","
                + "\"content\":\"<think>想法</think>答案\"},\"finish_reason\":\"stop\"}],"
                + "\"usage\":{\"prompt_tokens\":8,\"completion_tokens\":2,\"total_tokens\":10,"
                + "\"prompt_tokens_details\":{\"cached_tokens\":3},\"cost\":0.0123}}";
        HttpServer server = startServer(200, "application/json", responseJson,
                Map.of("X-Response-Trace", "ds-nonstream-header-1"));
        try {
            AgentRunEventService eventService = mock(AgentRunEventService.class);
            AgentRunObservabilityService observabilityService = mock(AgentRunObservabilityService.class);
            AgentRunTraceDetailWriter writer = mock(AgentRunTraceDetailWriter.class);
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            DashScopeChatModel model = newTraceModel(baseUrl, observabilityService, eventService, writer);
            ToolSpecification tool = ToolSpecification.builder().name("lookupTool").description("lookup").build();

            ChatResponse response = model.doChat(ChatRequest.builder()
                    .messages(List.of(new UserMessage("你好DashScope")))
                    .toolSpecifications(List.of(tool))
                    .build());

            assertEquals("答案", response.aiMessage().text());
            assertEquals(10, response.metadata().tokenUsage().totalTokenCount());

            ArgumentCaptor<String> traceIdCaptor = ArgumentCaptor.forClass(String.class);
            ArgumentCaptor<String> promptCaptor = ArgumentCaptor.forClass(String.class);
            ArgumentCaptor<String> reasoningCaptor = ArgumentCaptor.forClass(String.class);
            ArgumentCaptor<String> outputCaptor = ArgumentCaptor.forClass(String.class);
            ArgumentCaptor<AgentRunTraceRawHttp> rawCaptor = ArgumentCaptor.forClass(AgentRunTraceRawHttp.class);
            verify(writer, times(1)).writeModelCall(eq("run-ds-nonstream"), traceIdCaptor.capture(),
                    any(), promptCaptor.capture(), reasoningCaptor.capture(), outputCaptor.capture(),
                    rawCaptor.capture());

            assertTrue(traceIdCaptor.getValue().matches("[0-9a-f]{32}"));
            assertEquals("想法", reasoningCaptor.getValue());
            assertEquals("<think>想法</think>答案", outputCaptor.getValue());
            assertTrue(promptCaptor.getValue().contains("\"stream\":false"), promptCaptor.getValue());
            assertTrue(promptCaptor.getValue().contains("lookupTool"), promptCaptor.getValue());
            assertTrue(promptCaptor.getValue().contains("你好DashScope"), promptCaptor.getValue());

            AgentRunTraceRawHttp rawHttp = rawCaptor.getValue();
            assertNotNull(rawHttp);
            assertEquals(baseUrl + "/chat/completions", rawHttp.requestUrl());
            assertEquals("POST", rawHttp.requestMethod());
            assertEquals(promptCaptor.getValue(), rawHttp.requestBody());
            assertEquals(200, rawHttp.responseStatusCode());
            assertEquals(responseJson, rawHttp.responseBody());
            assertTrue(rawHttp.responseHeaders().entrySet().stream()
                            .anyMatch(e -> e.getKey().equalsIgnoreCase("X-Response-Trace")
                                    && "ds-nonstream-header-1".equals(e.getValue())),
                    rawHttp.responseHeaders().toString());

            // 非流式路径不在本批补齐 generation_id / usageMap：事件里不带 generation_id 与 actual_cost，
            // 保持补齐前的行为；分词用量计数仍照常上报。
            ArgumentCaptor<Object> payloadCaptor = ArgumentCaptor.forClass(Object.class);
            verify(eventService).append(eq("run-ds-nonstream"), eq("user-ds"), eq("LLM_CALL_FINISHED"),
                    payloadCaptor.capture());
            @SuppressWarnings("unchecked")
            Map<String, Object> finishedPayload = (Map<String, Object>) payloadCaptor.getValue();
            assertNull(finishedPayload.get("generation_id"));
            assertNull(finishedPayload.get("actual_cost"));
            assertEquals(8, finishedPayload.get("input_tokens"));
            assertEquals(2, finishedPayload.get("output_tokens"));
            assertEquals(10, finishedPayload.get("total_tokens"));

            // 未从非流式响应体构造 usageMap，cachedTokens 仍按补齐前的原路径从 completion.usage() 读取，结果为 3。
            ArgumentCaptor<Integer> cachedCaptor = ArgumentCaptor.forClass(Integer.class);
            verify(observabilityService).recordLlmCallWithRawHttp(
                    eq("run-ds-nonstream"), eq("execution"), any(), cachedCaptor.capture(),
                    anyLong(), anyLong(), anyLong(), eq("dashscope"), eq("qwen-plus"),
                    isNull(), eq("想法"), isNull(), isNull(), isNull(), isNull(),
                    any(), anyString());
            assertEquals(3, cachedCaptor.getValue());
        } finally {
            server.stop(0);
            AgentContext.clear();
        }
    }

    @Test
    void doChat_successPath_shouldWriteTraceDetailEvenWhenObservabilityServiceIsNull() throws Exception {
        AgentContext.clear();
        AgentContext.setRunId("run-ds-null-obs");
        AgentContext.setUserId("user-ds");
        HttpServer server = startServer(200, "text/event-stream", simpleSse("ok"), Map.of());
        try {
            AgentRunTraceDetailWriter writer = mock(AgentRunTraceDetailWriter.class);
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            DashScopeChatModel model = newTraceModel(baseUrl, null,
                    mock(AgentRunEventService.class), writer);

            ChatResponse response = model.doChat(ChatRequest.builder()
                    .messages(List.of(new UserMessage("hello")))
                    .build());

            assertEquals("ok", response.aiMessage().text());
            ArgumentCaptor<AgentRunTraceRawHttp> rawCaptor = ArgumentCaptor.forClass(AgentRunTraceRawHttp.class);
            verify(writer, times(1)).writeModelCall(eq("run-ds-null-obs"), any(), any(), any(), any(), any(),
                    rawCaptor.capture());
            assertEquals(200, rawCaptor.getValue().responseStatusCode());
        } finally {
            server.stop(0);
            AgentContext.clear();
        }
    }

    @Test
    void doChat_shouldSkipTraceDetailWhenRunIdBlankAndLogWarning() throws Exception {
        AgentContext.clear();
        AgentContext.setUserId("user-ds");
        HttpServer server = startServer(200, "text/event-stream", simpleSse("ok"), Map.of());
        try {
            AgentRunTraceDetailWriter writer = mock(AgentRunTraceDetailWriter.class);
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            DashScopeChatModel model = newTraceModel(baseUrl,
                    mock(AgentRunObservabilityService.class), mock(AgentRunEventService.class), writer);

            try (AgentRunTraceTestSupport.LogCapture capture =
                         new AgentRunTraceTestSupport.LogCapture(DashScopeChatModel.class.getName())) {
                ChatResponse response = model.doChat(ChatRequest.builder()
                        .messages(List.of(new UserMessage("hello")))
                        .build());

                assertEquals("ok", response.aiMessage().text());
                assertTrue(capture.messages().stream().anyMatch(m -> m.contains("runId 为空")),
                        capture.messages().toString());
            }
            verify(writer, never()).writeModelCall(any(), any(), any(), any(), any(), any(), any());
        } finally {
            server.stop(0);
            AgentContext.clear();
        }
    }

    @Test
    void doChat_shouldIgnoreWriterExceptionAndReturnSuccess() throws Exception {
        AgentContext.clear();
        AgentContext.setRunId("run-ds-writer-fail");
        AgentContext.setUserId("user-ds");
        HttpServer server = startServer(200, "text/event-stream", simpleSse("ok"), Map.of());
        try {
            AgentRunTraceDetailWriter writer = mock(AgentRunTraceDetailWriter.class);
            doThrow(new RuntimeException("writer boom")).when(writer)
                    .writeModelCall(any(), any(), any(), any(), any(), any(), any());
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            DashScopeChatModel model = newTraceModel(baseUrl,
                    mock(AgentRunObservabilityService.class), mock(AgentRunEventService.class), writer);

            ChatResponse response = model.doChat(ChatRequest.builder()
                    .messages(List.of(new UserMessage("hello")))
                    .build());

            assertEquals("ok", response.aiMessage().text());
            verify(writer, times(1)).writeModelCall(any(), any(), any(), any(), any(), any(), any());
        } finally {
            server.stop(0);
            AgentContext.clear();
        }
    }

    @Test
    void doChat_shouldIgnoreWriterErrorAndReturnOriginalSuccessResult() throws Exception {
        AgentContext.clear();
        AgentContext.setRunId("run-ds-writer-error");
        AgentContext.setUserId("user-ds");
        AgentContext.setPhase("execution");
        String sse = """
                data: {"id":"gen-ds-writer-error","object":"chat.completion.chunk","created":1,"model":"qwen-plus","choices":[{"index":0,"delta":{"role":"assistant","content":"ok"},"finish_reason":null}]}

                data: {"id":"gen-ds-writer-error","object":"chat.completion.chunk","created":1,"model":"qwen-plus","choices":[{"index":0,"delta":{},"finish_reason":"stop"}],"usage":{"prompt_tokens":5,"completion_tokens":6,"total_tokens":11}}

                data: [DONE]

                """;
        HttpServer server = startServer(200, "text/event-stream", sse, Map.of());
        try {
            AgentRunTraceDetailWriter writer = mock(AgentRunTraceDetailWriter.class);
            doThrow(new OutOfMemoryError("simulated")).when(writer)
                    .writeModelCall(any(), any(), any(), any(), any(), any(), any());
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            DashScopeChatModel model = newTraceModel(baseUrl,
                    mock(AgentRunObservabilityService.class), mock(AgentRunEventService.class), writer);

            ChatResponse response = model.doChat(ChatRequest.builder()
                    .messages(List.of(new UserMessage("hello")))
                    .build());

            assertEquals("ok", response.aiMessage().text());
            assertNotNull(response.metadata().tokenUsage());
            assertEquals(5, response.metadata().tokenUsage().inputTokenCount());
            assertEquals(6, response.metadata().tokenUsage().outputTokenCount());
            assertEquals(11, response.metadata().tokenUsage().totalTokenCount());
            verify(writer, times(1)).writeModelCall(any(), any(), any(), any(), any(), any(), any());
        } finally {
            server.stop(0);
            AgentContext.clear();
        }
    }

    @Test
    void doChat_failurePath_shouldNotWriteTraceDetail() throws Exception {
        AgentContext.clear();
        AgentContext.setRunId("run-ds-http-fail");
        AgentContext.setUserId("user-ds");
        HttpServer server = startServer(500, "application/json",
                "{\"error\":{\"message\":\"boom\"}}", Map.of());
        try {
            AgentRunTraceDetailWriter writer = mock(AgentRunTraceDetailWriter.class);
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            DashScopeChatModel model = newTraceModel(baseUrl,
                    mock(AgentRunObservabilityService.class), mock(AgentRunEventService.class), writer);

            assertThrows(IllegalStateException.class, () -> model.doChat(ChatRequest.builder()
                    .messages(List.of(new UserMessage("hello")))
                    .build()));

            verify(writer, never()).writeModelCall(any(), any(), any(), any(), any(), any(), any());
        } finally {
            server.stop(0);
            AgentContext.clear();
        }
    }

    @Test
    void doChat_blockedException_shouldRethrowSameInstanceBeforeAnyWrite() {
        AgentContext.clear();
        AgentContext.setRunId("run-ds-blocked");
        AgentContext.setUserId("user-ds");
        AgentRunEventService eventService = mock(AgentRunEventService.class);
        AgentRunObservabilityService observabilityService = mock(AgentRunObservabilityService.class);
        AgentRunTraceDetailWriter writer = mock(AgentRunTraceDetailWriter.class);
        doThrow(new RuntimeException("writer boom")).when(writer)
                .writeModelCall(any(), any(), any(), any(), any(), any(), any());
        DashScopeChatModel model = newTraceModel("http://127.0.0.1:1/v1",
                observabilityService, eventService, writer);
        ModelSendBlockedException blocked = new ModelSendBlockedException(
                ModelSendBlocked.PROMPT_UNREADABLE, "提示词不可读");
        AgentRunBudgetService budgetService = mock(AgentRunBudgetService.class);
        doThrow(blocked).when(budgetService).checkBeforeLlmCall();
        model.setBudgetService(budgetService);

        ModelSendBlockedException thrown = assertThrows(ModelSendBlockedException.class,
                () -> model.doChat(ChatRequest.builder()
                        .messages(List.of(new UserMessage("hello")))
                        .build()));

        assertSame(blocked, thrown);
        verify(budgetService).checkBeforeLlmCall();
        verify(eventService, never()).append(any(), any(), any(), any());
        verify(observabilityService, never()).recordLlmCallWithRawHttp(
                any(), any(), any(), any(), anyLong(), anyLong(), anyLong(), any(), any(),
                any(), any(), any(), any(), any(), any(), any(), any());
        verify(writer, never()).writeModelCall(any(), any(), any(), any(), any(), any(), any());
    }

    private HttpServer startServer(int status,
                                   String contentType,
                                   String body,
                                   Map<String, String> extraHeaders) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", contentType);
            extraHeaders.forEach((key, value) -> exchange.getResponseHeaders().add(key, value));
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        return server;
    }

    private static String simpleSse(String content) {
        return "data: {\"id\":\"gen-ds-simple\",\"object\":\"chat.completion.chunk\",\"created\":1,"
                + "\"model\":\"qwen-plus\",\"choices\":[{\"index\":0,"
                + "\"delta\":{\"role\":\"assistant\",\"content\":\"" + content + "\"},\"finish_reason\":null}]}\n\n"
                + "data: {\"id\":\"gen-ds-simple\",\"object\":\"chat.completion.chunk\",\"created\":1,"
                + "\"model\":\"qwen-plus\",\"choices\":[{\"index\":0,"
                + "\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
                + "data: [DONE]\n\n";
    }

    private DashScopeChatModel newTraceModel(String baseUrl,
                                             AgentRunObservabilityService observabilityService,
                                             AgentRunEventService eventService,
                                             AgentRunTraceDetailWriter writer) {
        DashScopeChatModel model = new DashScopeChatModel(
                new ObjectMapper(),
                baseUrl,
                "dashscope-key",
                "qwen-plus",
                0.6D,
                1024,
                mock(RawHttpLogger.class),
                observabilityService,
                "dashscope",
                true,
                mock(AgentLlmLocalConfigLoader.class),
                eventService,
                mock(LangchainLlmLatencyWindow.class)
        );
        model.setTraceDetailWriter(writer);
        return model;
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
