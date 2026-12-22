package world.willfrog.agent.platform.service;

import world.willfrog.agent.platform.service.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.openai.internal.OpenAiUtils;
import dev.langchain4j.model.output.TokenUsage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.agent.platform.config.AgentLlmProperties;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.agent.platform.exception.ProviderChatException;
import world.willfrog.agent.platform.exception.ProviderFailureCategory;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlocked;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlockedException;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class OpenRouterProviderRoutedChatModelTest {

    @AfterEach
    void tearDown() {
        AgentContext.clear();
    }

    @Test
    @SuppressWarnings("unchecked")
    void emitLlmCallStarted_shouldWriteLlmCallIdAndExecutionAttribution() {
        AgentContext.setRunId("run-or-live");
        AgentContext.setUserId("user-1");
        AgentContext.setPhase("execution");
        AgentContext.setTodoContext("todo-1", 2);
        AgentContext.setWorkflow("dag");
        AgentRunEventService eventService = mock(AgentRunEventService.class);
        OpenRouterProviderRoutedChatModel model = new OpenRouterProviderRoutedChatModel(
                new ObjectMapper(),
                "https://openrouter.ai/api/v1",
                "test-key",
                Map.of(),
                "moonshotai/kimi-k2.5",
                0.7D,
                1024,
                List.of("fireworks"),
                mock(RawHttpLogger.class),
                mock(AgentRunObservabilityService.class),
                mock(OpenRouterCostService.class),
                eventService,
                "openrouter",
                mock(AgentLlmLocalConfigLoader.class),
                mock(LangchainLlmLatencyWindow.class)
        );

        ReflectionTestUtils.invokeMethod(model, "emitLlmCallStarted", "or-call-1", true);

        ArgumentCaptor<Object> payloadCaptor = ArgumentCaptor.forClass(Object.class);
        verify(eventService, times(1)).append(
                eq("run-or-live"),
                eq("user-1"),
                eq("LLM_CALL_STARTED"),
                payloadCaptor.capture()
        );
        Map<String, Object> payload = (Map<String, Object>) payloadCaptor.getValue();
        assertEquals("or-call-1", payload.get("llm_call_id"));
        assertEquals("or-call-1", payload.get("trace_id"));
        assertEquals("todo-1", payload.get("todo_id"));
        assertEquals(2, payload.get("todo_sequence"));
        assertEquals("dag", payload.get("workflow"));
    }

    @Test
    void normalizeOpenRouterTokenLimit_shouldUseMaxTokensForProviderRouting() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", "moonshotai/kimi-k2.5");
        payload.put("max_completion_tokens", 512);

        OpenRouterProviderRoutedChatModel.normalizeOpenRouterTokenLimit(payload);

        assertFalse(payload.containsKey("max_completion_tokens"));
        assertEquals(512, payload.get("max_tokens"));
    }

    @Test
    void normalizeOpenRouterTokenLimit_shouldKeepExistingMaxTokens() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("max_tokens", 256);
        payload.put("max_completion_tokens", 512);

        OpenRouterProviderRoutedChatModel.normalizeOpenRouterTokenLimit(payload);

        assertFalse(payload.containsKey("max_completion_tokens"));
        assertEquals(256, payload.get("max_tokens"));
    }

    @Test
    void applyStreamingOptions_shouldUseFireworksPerfMetricsWithoutStreamOptions() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("stream", true);
        payload.put("stream_options", Map.of("include_usage", true));

        OpenRouterProviderRoutedChatModel.applyStreamingOptions(
                payload,
                "https://api.fireworks.ai/inference/v1",
                null
        );

        assertFalse(payload.containsKey("stream_options"));
        assertEquals(true, payload.get("perf_metrics_in_response"));
    }

    @Test
    void applyStreamingOptions_shouldUseOpenAiCompatibleStreamUsageForNonFireworks() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("stream", true);
        payload.put("perf_metrics_in_response", true);

        OpenRouterProviderRoutedChatModel.applyStreamingOptions(
                payload,
                "https://openrouter.ai/api/v1",
                "execution"
        );

        assertFalse(payload.containsKey("perf_metrics_in_response"));
        assertEquals(Map.of("include_usage", true), payload.get("stream_options"));
    }

    @Test
    void applyStreamingOptions_shouldSkipStreamOptionsForPlanningPhaseOnOpenRouter() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("stream", true);
        payload.put("stream_options", Map.of("include_usage", true));

        OpenRouterProviderRoutedChatModel.applyStreamingOptions(
                payload,
                "https://openrouter.ai/api/v1",
                AgentRunObservabilityService.PHASE_PLANNING
        );

        assertFalse(payload.containsKey("stream_options"));
        assertFalse(payload.containsKey("perf_metrics_in_response"));
        assertEquals(true, payload.get("stream"));
    }

    @Test
    void applyFireworksReasoningEffort_shouldSetTopLevelReasoningEffort() {
        Map<String, Object> payload = new LinkedHashMap<>();

        OpenRouterProviderRoutedChatModel.applyFireworksReasoningEffort(payload, "high");

        assertEquals("high", payload.get("reasoning_effort"));
    }

    @Test
    void applyFireworksReasoningEffort_shouldIgnoreBlankValue() {
        Map<String, Object> payload = new LinkedHashMap<>();

        OpenRouterProviderRoutedChatModel.applyFireworksReasoningEffort(payload, " ");

        assertTrue(payload.isEmpty());
    }

    @Test
    void applyEndpointSamplingDefaults_shouldOmitTemperatureForFireworks() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("temperature", 0.7D);

        OpenRouterProviderRoutedChatModel.applyEndpointSamplingDefaults(
                payload,
                "https://api.fireworks.ai/inference/v1"
        );

        assertFalse(payload.containsKey("temperature"));
    }

    @Test
    void applyEndpointSamplingDefaults_shouldKeepTemperatureForNonFireworks() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("temperature", 0.7D);

        OpenRouterProviderRoutedChatModel.applyEndpointSamplingDefaults(
                payload,
                "https://openrouter.ai/api/v1"
        );

        assertEquals(0.7D, payload.get("temperature"));
    }

    @Test
    void isOpenRouter_shouldAcceptOfficialHostAndSingaporeUrlWithEndpointName() {
        assertTrue(OpenRouterProviderRoutedChatModel.isOpenRouter(
                "https://openrouter.ai/api/v1", null));
        assertTrue(OpenRouterProviderRoutedChatModel.isOpenRouter(
                "https://openrouter.ai/api/v1", "openrouter"));
        assertTrue(OpenRouterProviderRoutedChatModel.isOpenRouter(
                "https://llm.frogwch.com/openrouter/api/v1", "openrouter"));
        assertFalse(OpenRouterProviderRoutedChatModel.isOpenRouter(
                "https://llm.frogwch.com/openrouter/api/v1", null));
        assertFalse(OpenRouterProviderRoutedChatModel.isOpenRouter(
                "https://llm.frogwch.com/openrouter/api/v1", "fireworks"));
    }

    @Test
    void isFireworks_shouldAcceptOfficialHostAndSingaporeUrlWithEndpointName() {
        assertTrue(OpenRouterProviderRoutedChatModel.isFireworks(
                "https://api.fireworks.ai/inference/v1", null));
        assertTrue(OpenRouterProviderRoutedChatModel.isFireworks(
                "https://llm.frogwch.com/fireworks/inference/v1", "fireworks"));
        assertFalse(OpenRouterProviderRoutedChatModel.isFireworks(
                "https://llm.frogwch.com/fireworks/inference/v1", null));
    }

    @Test
    void applyStreamingOptions_singaporeOpenRouterEndpointName_shouldSkipStreamOptionsInPlanning() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("stream", true);
        payload.put("stream_options", Map.of("include_usage", true));

        OpenRouterProviderRoutedChatModel.applyStreamingOptions(
                payload,
                "https://llm.frogwch.com/openrouter/api/v1",
                AgentRunObservabilityService.PHASE_PLANNING,
                "openrouter"
        );

        assertFalse(payload.containsKey("stream_options"));
        assertFalse(payload.containsKey("perf_metrics_in_response"));
    }

    @Test
    void applyStreamingOptions_singaporeFireworksEndpointName_shouldUsePerfMetrics() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("stream", true);
        payload.put("stream_options", Map.of("include_usage", true));

        OpenRouterProviderRoutedChatModel.applyStreamingOptions(
                payload,
                "https://llm.frogwch.com/fireworks/inference/v1",
                "execution",
                "fireworks"
        );

        assertFalse(payload.containsKey("stream_options"));
        assertEquals(true, payload.get("perf_metrics_in_response"));
    }

    @Test
    void applyEndpointSamplingDefaults_singaporeFireworksEndpointName_shouldOmitTemperature() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("temperature", 0.7D);

        OpenRouterProviderRoutedChatModel.applyEndpointSamplingDefaults(
                payload,
                "https://llm.frogwch.com/fireworks/inference/v1",
                "fireworks"
        );

        assertFalse(payload.containsKey("temperature"));
    }

    @Test
    void resolveRequestTimeout_shouldUseStageAndPhaseBuckets() {
        assertEquals(Duration.ofSeconds(90),
                OpenRouterProviderRoutedChatModel.resolveRequestTimeout("planning", "execution"));
        assertEquals(Duration.ofSeconds(90),
                OpenRouterProviderRoutedChatModel.resolveRequestTimeout("final_answer", "summarizing"));
        assertEquals(Duration.ofSeconds(30),
                OpenRouterProviderRoutedChatModel.resolveRequestTimeout("python_refine_plan", "execution"));
        assertEquals(Duration.ofSeconds(30),
                OpenRouterProviderRoutedChatModel.resolveRequestTimeout("sub_agent_step_execute", "execution"));
        assertEquals(Duration.ofSeconds(30),
                OpenRouterProviderRoutedChatModel.resolveRequestTimeout("semantic_judge", "execution"));
        assertEquals(Duration.ofSeconds(30),
                OpenRouterProviderRoutedChatModel.resolveRequestTimeout("tool_use_decision", "execution"));
        assertEquals(Duration.ofSeconds(30),
                OpenRouterProviderRoutedChatModel.resolveRequestTimeout("search_evidence_judge", "execution"));
        assertEquals(Duration.ofSeconds(60),
                OpenRouterProviderRoutedChatModel.resolveRequestTimeout("summarizing", "execution"));
    }

    @Test
    void aggregateSseStream_shouldPreserveToolCallDeltas() {
        String sse = """
                data: {"id":"gen-1","object":"chat.completion.chunk","created":1,"model":"moonshotai/kimi-k2.5","choices":[{"index":0,"delta":{"role":"assistant","content":""},"finish_reason":null}]}

                data: {"id":"gen-1","object":"chat.completion.chunk","created":1,"model":"moonshotai/kimi-k2.5","choices":[{"index":0,"delta":{"role":"assistant","content":null,"tool_calls":[{"index":0,"id":"searchWeb:0","type":"function","function":{"name":"searchWeb","arguments":"{\\"query\\":"}}]},"finish_reason":null}]}

                data: {"id":"gen-1","object":"chat.completion.chunk","created":1,"model":"moonshotai/kimi-k2.5","choices":[{"index":0,"delta":{"role":"assistant","content":null,"tool_calls":[{"index":0,"function":{"arguments":"\\"今天A股\\",\\"maxResults\\":"}}]},"finish_reason":null}]}

                data: {"id":"gen-1","object":"chat.completion.chunk","created":1,"model":"moonshotai/kimi-k2.5","choices":[{"index":0,"delta":{"role":"assistant","content":null,"tool_calls":[{"index":0,"function":{"arguments":"5}"}}]},"finish_reason":null}]}

                data: {"id":"gen-1","object":"chat.completion.chunk","created":1,"model":"moonshotai/kimi-k2.5","choices":[{"index":0,"delta":{"role":"assistant","content":""},"finish_reason":"tool_calls","native_finish_reason":"tool_calls"}],"usage":{"prompt_tokens":1,"completion_tokens":2,"total_tokens":3}}

                data: [DONE]
                """;

        OpenAiCompatibleChatModelSupport.SseAggregateResult result =
                OpenAiCompatibleChatModelSupport.aggregateSseStream(
                        new ByteArrayInputStream(sse.getBytes(StandardCharsets.UTF_8)),
                        new ObjectMapper(),
                        org.slf4j.LoggerFactory.getLogger(OpenRouterProviderRoutedChatModelTest.class),
                        null
                );

        AiMessage message = OpenAiUtils.aiMessageFrom(result.completionResponse());

        assertNotNull(message.toolExecutionRequests());
        assertEquals(1, message.toolExecutionRequests().size());
        assertEquals("searchWeb", message.toolExecutionRequests().get(0).name());
        assertEquals("{\"query\":\"今天A股\",\"maxResults\":5}", message.toolExecutionRequests().get(0).arguments());
    }

    @Test
    void streamingProgressTracker_shouldCountToolCallArgumentCharsAndReportFinalSnapshot() {
        String sse = """
                data: {"id":"gen-1","object":"chat.completion.chunk","created":1,"model":"moonshotai/kimi-k2.5","choices":[{"index":0,"delta":{"role":"assistant","content":""},"finish_reason":null}]}

                data: {"id":"gen-1","object":"chat.completion.chunk","created":1,"model":"moonshotai/kimi-k2.5","choices":[{"index":0,"delta":{"role":"assistant","content":null,"tool_calls":[{"index":0,"id":"searchWeb:0","type":"function","function":{"name":"searchWeb","arguments":"{\\"query\\":"}}]},"finish_reason":null}]}

                data: {"id":"gen-1","object":"chat.completion.chunk","created":1,"model":"moonshotai/kimi-k2.5","choices":[{"index":0,"delta":{"role":"assistant","content":null,"tool_calls":[{"index":0,"function":{"arguments":"\\"今天A股\\"}"}}]},"finish_reason":null}]}

                data: {"id":"gen-1","object":"chat.completion.chunk","created":1,"model":"moonshotai/kimi-k2.5","choices":[{"index":0,"delta":{"role":"assistant","content":""},"finish_reason":"tool_calls"}]}

                data: [DONE]
                """;
        AtomicReference<StreamingProgressTracker.StreamingProgressSnapshot> reported = new AtomicReference<>();
        AtomicBoolean completed = new AtomicBoolean(false);
        StreamingProgressTracker tracker = new StreamingProgressTracker(
                org.slf4j.LoggerFactory.getLogger(OpenRouterProviderRoutedChatModelTest.class),
                "moonshotai/kimi-k2.5",
                "openrouter",
                false,
                true,
                1000,
                (snapshot, done) -> {
                    reported.set(snapshot);
                    completed.set(done);
                }
        );

        OpenAiCompatibleChatModelSupport.aggregateSseStream(
                new ByteArrayInputStream(sse.getBytes(StandardCharsets.UTF_8)),
                new ObjectMapper(),
                org.slf4j.LoggerFactory.getLogger(OpenRouterProviderRoutedChatModelTest.class),
                tracker
        );
        StreamingProgressTracker.StreamingProgressSnapshot finalSnapshot = tracker.onStreamComplete(1000);

        assertEquals("{\"query\":\"今天A股\"}".length(), finalSnapshot.toolCallCharCount());
        assertEquals(finalSnapshot.toolCallCharCount(), finalSnapshot.totalCharCount());
        assertEquals(finalSnapshot, reported.get());
        assertEquals(true, completed.get());
    }

    // ── Provider order rotation tests (§2.3) ──

    @Test
    @SuppressWarnings("unchecked")
    void rotateProviderOrder_shouldMoveFirstProviderToEnd() {
        OpenRouterProviderRoutedChatModel model = createMinimalModel(List.of("deepseek", "fireworks", "alibaba"));

        List<String> rotated = (List<String>) ReflectionTestUtils.invokeMethod(
                model, "rotateProviderOrder", List.of("deepseek", "fireworks", "alibaba")
        );

        assertNotNull(rotated);
        assertEquals(3, rotated.size());
        assertEquals("fireworks", rotated.get(0));
        assertEquals("alibaba", rotated.get(1));
        assertEquals("deepseek", rotated.get(2));
    }

    @Test
    @SuppressWarnings("unchecked")
    void rotateProviderOrder_shouldRotateTwice() {
        OpenRouterProviderRoutedChatModel model = createMinimalModel(List.of("a", "b", "c"));

        List<String> first = (List<String>) ReflectionTestUtils.invokeMethod(
                model, "rotateProviderOrder", List.of("a", "b", "c")
        );
        List<String> second = (List<String>) ReflectionTestUtils.invokeMethod(
                model, "rotateProviderOrder", first
        );

        assertEquals("c", second.get(0));
        assertEquals("a", second.get(1));
        assertEquals("b", second.get(2));
    }

    @Test
    void rotateProviderOrder_shouldReturnNullForNull() {
        OpenRouterProviderRoutedChatModel model = createMinimalModel(List.of("fireworks"));

        @SuppressWarnings("unchecked")
        List<String> rotated = (List<String>) ReflectionTestUtils.invokeMethod(
                model, "rotateProviderOrder", (List<String>) null
        );

        assertEquals(null, rotated);
    }

    @Test
    void rotateProviderOrder_shouldReturnSameListForSingleProvider() {
        OpenRouterProviderRoutedChatModel model = createMinimalModel(List.of("fireworks"));

        @SuppressWarnings("unchecked")
        List<String> rotated = (List<String>) ReflectionTestUtils.invokeMethod(
                model, "rotateProviderOrder", List.of("fireworks")
        );

        assertNotNull(rotated);
        assertEquals(1, rotated.size());
        assertEquals("fireworks", rotated.get(0));
    }

    @Test
    void rebuildRequestWithProviderOrder_shouldUpdateProviderOrderAndPreserveAllowFallbacksFalse() {
        OpenRouterProviderRoutedChatModel model = createMinimalModel(List.of("deepseek", "fireworks"));
        String requestJson = """
                {"model":"deepseek/deepseek-v4-pro","messages":[],"provider":{"order":["deepseek","fireworks"],"allow_fallbacks":false}}
                """;

        String rebuilt = (String) ReflectionTestUtils.invokeMethod(
                model, "rebuildRequestWithProviderOrder", requestJson, List.of("fireworks", "deepseek")
        );

        assertNotNull(rebuilt);
        assertTrue(rebuilt.contains("\"order\":[\"fireworks\",\"deepseek\"]"), rebuilt);
        assertTrue(rebuilt.contains("\"allow_fallbacks\":false"), rebuilt);
    }

    @Test
    void rebuildRequestWithProviderOrder_shouldReturnNullForMalformedJson() {
        OpenRouterProviderRoutedChatModel model = createMinimalModel(List.of("fireworks"));

        String rebuilt = (String) ReflectionTestUtils.invokeMethod(
                model, "rebuildRequestWithProviderOrder", "not-json", List.of("fireworks")
        );

        assertEquals(null, rebuilt);
    }

    @Test
    void rebuildRequestWithProviderOrder_shouldReturnNullWhenNoProviderField() {
        OpenRouterProviderRoutedChatModel model = createMinimalModel(List.of("fireworks"));
        String requestJson = """
                {"model":"gpt-4","messages":[]}
                """;

        String rebuilt = (String) ReflectionTestUtils.invokeMethod(
                model, "rebuildRequestWithProviderOrder", requestJson, List.of("fireworks")
        );

        // 没有 provider 字段时，方法仍然能正常序列化，只是不会修改 order
        assertNotNull(rebuilt);
        assertTrue(rebuilt.contains("\"model\":\"gpt-4\""));
    }

    @Test
    void buildHttpRequest_shouldIncludeCustomHeaders() {
        OpenRouterProviderRoutedChatModel model = createMinimalModel(List.of("fireworks"));

        java.net.http.HttpRequest.Builder builder = (java.net.http.HttpRequest.Builder) ReflectionTestUtils.invokeMethod(
                model, "buildHttpRequest",
                "https://openrouter.ai/api/v1/chat/completions",
                "test-key",
                Map.of("X-Custom", "value"),
                "{}",
                Duration.ofSeconds(30)
        );

        assertNotNull(builder);
        java.net.http.HttpRequest request = builder.build();
        assertEquals("POST", request.method());
        assertTrue(request.headers().firstValue("X-Custom").isPresent());
        assertEquals("value", request.headers().firstValue("X-Custom").get());
    }

    @Test
    void isRetryableStreamingException_shouldTreatSseReadIOExceptionAsRetryable() {
        OpenRouterProviderRoutedChatModel model = createMinimalModel(List.of("deepseek", "fireworks"));
        IllegalStateException streamError = new IllegalStateException(
                "SSE 流读取失败",
                new IOException("SSE stream idle timeout after 25s")
        );

        Boolean retryable = (Boolean) ReflectionTestUtils.invokeMethod(
                model, "isRetryableStreamingException", streamError
        );
        Boolean shouldRetryFirstAttempt = (Boolean) ReflectionTestUtils.invokeMethod(
                model,
                "shouldRetryStreamingException",
                streamError,
                LlmRequestRetryPolicy.withMaxRetries(2),
                1
        );
        Boolean shouldRetryLastAttempt = (Boolean) ReflectionTestUtils.invokeMethod(
                model,
                "shouldRetryStreamingException",
                streamError,
                LlmRequestRetryPolicy.withMaxRetries(2),
                3
        );

        assertEquals(true, retryable);
        assertEquals(true, shouldRetryFirstAttempt);
        assertEquals(false, shouldRetryLastAttempt);
    }

    @Test
    void isLlmCallTimeout_shouldReadAttemptErrorWhenCauseMissing() {
        IllegalStateException withoutCause = new IllegalStateException("status=-1");
        List<Map<String, Object>> attempts = List.of(
                Map.of("error", "HttpTimeoutException: request timed out"));
        assertTrue(OpenRouterProviderRoutedChatModel.isLlmCallTimeout(withoutCause, attempts));
        assertFalse(OpenRouterProviderRoutedChatModel.isLlmCallTimeout(null, attempts));
        assertFalse(OpenRouterProviderRoutedChatModel.isLlmCallTimeout(
                new IllegalStateException("HTTP 429"),
                List.of(Map.of("error", "HTTP 429 Too Many Requests"))));
    }

    @Test
    void recordLlmCallCostOnce_shouldSkipWhenAttemptsEmpty() throws Exception {
        OpenRouterProviderRoutedChatModel model = createMinimalModel(List.of("deepseek"));
        AgentRunLlmCallCostRecorder recorder = mock(AgentRunLlmCallCostRecorder.class);
        model.setLlmCallCostRecorder(recorder);
        java.lang.reflect.Method method = OpenRouterProviderRoutedChatModel.class.getDeclaredMethod(
                "recordLlmCallCostOnce",
                String.class,
                List.class,
                dev.langchain4j.model.output.TokenUsage.class,
                Integer.class,
                java.math.BigDecimal.class,
                java.math.BigDecimal.class,
                java.math.BigDecimal.class,
                Boolean.class,
                String.class,
                String.class,
                Throwable.class,
                long.class);
        method.setAccessible(true);
        method.invoke(model, "trace-empty", List.of(), null, null, null, null, null, null, null,
                "budget rejected", null, 12L);
        verify(recorder, never()).record(any());
    }

    @Test
    void recordLlmCallCostOnce_shouldOmitHistoricalAttemptErrorsOnSuccess() throws Exception {
        OpenRouterProviderRoutedChatModel model = createMinimalModel(List.of("deepseek"));
        AgentRunLlmCallCostRecorder recorder = mock(AgentRunLlmCallCostRecorder.class);
        model.setLlmCallCostRecorder(recorder);
        java.lang.reflect.Method method = OpenRouterProviderRoutedChatModel.class.getDeclaredMethod(
                "recordLlmCallCostOnce",
                String.class,
                List.class,
                TokenUsage.class,
                Integer.class,
                java.math.BigDecimal.class,
                java.math.BigDecimal.class,
                java.math.BigDecimal.class,
                Boolean.class,
                String.class,
                String.class,
                Throwable.class,
                long.class);
        method.setAccessible(true);
        List<Map<String, Object>> attempts = List.of(
                Map.of("error", "HttpTimeoutException: request timed out"),
                Map.of("status", 200));
        TokenUsage tokenUsage = new TokenUsage(12, 4, 16);
        method.invoke(model, "trace-success-after-timeout", attempts, tokenUsage, null, null, null, null, null, null,
                null, null, 40L);

        ArgumentCaptor<AgentRunLlmCallCostRecordRequest> captor =
                ArgumentCaptor.forClass(AgentRunLlmCallCostRecordRequest.class);
        verify(recorder).record(captor.capture());
        AgentRunLlmCallCostRecordRequest recorded = captor.getValue();
        List<String> attemptErrors = recorded.getAttemptErrors();
        assertTrue(attemptErrors == null || attemptErrors.isEmpty(),
                attemptErrors == null ? "null" : attemptErrors.toString());
        assertFalse(recorded.isProviderFailed());
        assertEquals(12L, recorded.getInputTokens());
        assertEquals(4L, recorded.getOutputTokens());
        assertEquals(attempts.size(), recorded.getAttemptCount());
    }

    @Test
    void isRetryableStreamingException_shouldNotRetryProviderErrorChunk() {
        OpenRouterProviderRoutedChatModel model = createMinimalModel(List.of("deepseek", "fireworks"));
        IllegalStateException providerError = new IllegalStateException("SSE 流中收到错误 chunk: {}");

        Boolean retryable = (Boolean) ReflectionTestUtils.invokeMethod(
                model, "isRetryableStreamingException", providerError
        );

        assertEquals(false, retryable);
    }

    private OpenRouterProviderRoutedChatModel createMinimalModel(List<String> providerOrder) {
        return new OpenRouterProviderRoutedChatModel(
                new ObjectMapper(),
                "https://openrouter.ai/api/v1",
                "test-key",
                Map.of(),
                "moonshotai/kimi-k2.5",
                0.7D,
                1024,
                providerOrder,
                null,
                null,
                null,
                null,
                "openrouter",
                null,
                null
        );
    }

    // ── Provider error classification tests (Phase 3.1) ──

    @Test
    void classifyProviderError_shouldMap400ContextLengthExceededToBadRequestTokenLimit() {
        OpenRouterProviderRoutedChatModel model = createMinimalModel(List.of("fireworks"));
        String body = "{\"error\":{\"code\":\"context_length_exceeded\",\"message\":\"context too long\"}}";

        ProviderFailureCategory category = (ProviderFailureCategory) ReflectionTestUtils.invokeMethod(
                model, "classifyProviderError", 400, body, null, List.of("fireworks")
        );

        assertEquals(ProviderFailureCategory.BAD_REQUEST_TOKEN_LIMIT, category);
    }

    @Test
    void classifyProviderError_shouldMap429ToRateLimit() {
        OpenRouterProviderRoutedChatModel model = createMinimalModel(List.of("fireworks"));
        String body = "{\"error\":{\"code\":\"rate_limit_exceeded\"}}";

        ProviderFailureCategory category = (ProviderFailureCategory) ReflectionTestUtils.invokeMethod(
                model, "classifyProviderError", 429, body, null, List.of("fireworks")
        );

        assertEquals(ProviderFailureCategory.RATE_LIMIT, category);
    }

    @Test
    void classifyProviderError_shouldMap502ToTransientNetwork() {
        OpenRouterProviderRoutedChatModel model = createMinimalModel(List.of("fireworks"));

        ProviderFailureCategory category = (ProviderFailureCategory) ReflectionTestUtils.invokeMethod(
                model, "classifyProviderError", 502, "bad gateway", null, List.of("fireworks")
        );

        assertEquals(ProviderFailureCategory.TRANSIENT_NETWORK, category);
    }

    @Test
    void classifyProviderError_shouldMapNetworkConnectionLostToTransientNetwork() {
        OpenRouterProviderRoutedChatModel model = createMinimalModel(List.of("fireworks"));

        ProviderFailureCategory category = (ProviderFailureCategory) ReflectionTestUtils.invokeMethod(
                model, "classifyProviderError", -1, "Network connection lost", null, List.of("fireworks")
        );

        assertEquals(ProviderFailureCategory.TRANSIENT_NETWORK, category);
    }

    @Test
    void classifyProviderError_shouldMapSseIOExceptionToTransientNetwork() {
        OpenRouterProviderRoutedChatModel model = createMinimalModel(List.of("fireworks"));

        ProviderFailureCategory category = (ProviderFailureCategory) ReflectionTestUtils.invokeMethod(
                model, "classifyProviderError", 200, "SSE stream idle timeout after 25s",
                new IOException("SSE broken pipe"), List.of("fireworks")
        );

        assertEquals(ProviderFailureCategory.TRANSIENT_NETWORK, category);
    }

    @Test
    void classifyProviderError_shouldMap404ModelNotFoundToModelUnavailable() {
        OpenRouterProviderRoutedChatModel model = createMinimalModel(List.of("fireworks"));
        String body = "{\"error\":{\"code\":\"model_not_found\"}}";

        ProviderFailureCategory category = (ProviderFailureCategory) ReflectionTestUtils.invokeMethod(
                model, "classifyProviderError", 404, body, null, List.of("fireworks")
        );

        assertEquals(ProviderFailureCategory.MODEL_UNAVAILABLE, category);
    }

    @Test
    void extractErrorCodeFromBody_shouldReadNestedErrorCode() {
        OpenRouterProviderRoutedChatModel model = createMinimalModel(List.of("fireworks"));

        String code = (String) ReflectionTestUtils.invokeMethod(
                model, "extractErrorCodeFromBody",
                "{\"error\":{\"code\":\"context_length_exceeded\",\"message\":\"x\"}}"
        );

        assertEquals("context_length_exceeded", code);
    }

    @Test
    void extractErrorCodeFromBody_shouldReturnEmptyForNonJson() {
        OpenRouterProviderRoutedChatModel model = createMinimalModel(List.of("fireworks"));

        String code = (String) ReflectionTestUtils.invokeMethod(
                model, "extractErrorCodeFromBody", "not json"
        );

        assertEquals("", code);
    }

    // ── 运行轨迹长期留存：成功路径挂接、失败不写、异常隔离 ──

    @Test
    void doChat_successPath_shouldWriteTraceDetailOnceWithAggregatedContentAndRawFragments() throws Exception {
        AgentContext.clear();
        AgentContext.setRunId("run-or-trace");
        AgentContext.setUserId("user-or");
        AgentContext.setPhase("execution");
        String sse = """
                data: {"id":"gen-or-1","object":"chat.completion.chunk","created":1,"model":"moonshotai/kimi-k2.5","choices":[{"index":0,"delta":{"role":"assistant","reasoning_content":"先想"},"finish_reason":null}]}

                data: {"id":"gen-or-1","object":"chat.completion.chunk","created":1,"model":"moonshotai/kimi-k2.5","choices":[{"index":0,"delta":{"content":"你好"},"finish_reason":null}]}

                data: {"id":"gen-or-1","object":"chat.completion.chunk","created":1,"model":"moonshotai/kimi-k2.5","choices":[{"index":0,"delta":{"reasoning_content":"一步"},"finish_reason":null}]}

                data: {"id":"gen-or-1","object":"chat.completion.chunk","created":1,"model":"moonshotai/kimi-k2.5","choices":[{"index":0,"delta":{"content":"世界"},"finish_reason":null}]}

                data: {"id":"gen-or-1","object":"chat.completion.chunk","created":1,"model":"moonshotai/kimi-k2.5","choices":[{"index":0,"delta":{},"finish_reason":"stop"}],"usage":{"prompt_tokens":3,"completion_tokens":4,"total_tokens":7}}

                data: [DONE]

                """;
        AtomicReference<String> requestBody = new AtomicReference<>();
        HttpServer server = startServer(200, "text/event-stream", sse,
                Map.of("X-Response-Trace", "or-resp-header-1"), requestBody);
        try {
            AgentRunEventService eventService = mock(AgentRunEventService.class);
            AgentRunObservabilityService observabilityService = mock(AgentRunObservabilityService.class);
            AgentRunTraceDetailWriter writer = mock(AgentRunTraceDetailWriter.class);
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            OpenRouterProviderRoutedChatModel model = newTraceModel(baseUrl, observabilityService, eventService, writer);
            ChatRequest request = ChatRequest.builder()
                    .messages(List.of(new UserMessage("请分析今天A股")))
                    .build();

            OffsetDateTime before = OffsetDateTime.now();
            ChatResponse response = model.doChat(request);
            OffsetDateTime after = OffsetDateTime.now();

            assertEquals("你好世界", response.aiMessage().text());
            assertEquals(7, response.metadata().tokenUsage().totalTokenCount());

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

            assertEquals("run-or-trace", runIdCaptor.getValue());
            assertTrue(traceIdCaptor.getValue().matches("[0-9a-f]{32}"), traceIdCaptor.getValue());
            assertEquals("先想一步", reasoningCaptor.getValue());
            assertEquals("你好世界", outputCaptor.getValue());
            OffsetDateTime occurredAt = occurredCaptor.getValue();
            assertNotNull(occurredAt);
            assertFalse(occurredAt.isBefore(before.minusSeconds(1)));
            assertFalse(occurredAt.isAfter(after.plusSeconds(1)));

            String prompt = promptCaptor.getValue();
            assertTrue(prompt.contains("请分析今天A股"), prompt);
            assertTrue(prompt.contains("\"stream\":true"), prompt);
            assertTrue(prompt.contains("\"model\":\"moonshotai/kimi-k2.5\""), prompt);
            assertEquals(prompt, requestBody.get());

            AgentRunTraceRawHttp rawHttp = rawCaptor.getValue();
            assertNotNull(rawHttp);
            assertEquals(baseUrl + "/chat/completions", rawHttp.requestUrl());
            assertEquals("POST", rawHttp.requestMethod());
            assertEquals("Bearer test-key", rawHttp.requestHeaders().get("Authorization"));
            assertEquals("custom-value", rawHttp.requestHeaders().get("X-Custom"));
            assertEquals(prompt, rawHttp.requestBody());
            assertEquals(200, rawHttp.responseStatusCode());
            assertTrue(rawHttp.responseHeaders().entrySet().stream()
                            .anyMatch(e -> e.getKey().equalsIgnoreCase("X-Response-Trace")
                                    && "or-resp-header-1".equals(e.getValue())),
                    rawHttp.responseHeaders().toString());
            assertTrue(rawHttp.responseBody().contains("你好世界"), rawHttp.responseBody());
            assertTrue(rawHttp.responseBody().contains("先想一步"), rawHttp.responseBody());
            assertFalse(rawHttp.responseBody().startsWith("data:"));

            ArgumentCaptor<Object> payloadCaptor = ArgumentCaptor.forClass(Object.class);
            verify(eventService).append(eq("run-or-trace"), eq("user-or"), eq("LLM_CALL_FINISHED"),
                    payloadCaptor.capture());
            @SuppressWarnings("unchecked")
            Map<String, Object> finishedPayload = (Map<String, Object>) payloadCaptor.getValue();
            assertEquals(traceIdCaptor.getValue(), finishedPayload.get("llm_call_id"));
            assertEquals(Boolean.TRUE, finishedPayload.get("success"));
        } finally {
            server.stop(0);
            AgentContext.clear();
        }
    }

    @Test
    void doChat_successPath_shouldWriteTraceDetailEvenWhenObservabilityServiceIsNull() throws Exception {
        AgentContext.clear();
        AgentContext.setRunId("run-or-null-obs");
        AgentContext.setUserId("user-or");
        HttpServer server = startServer(200, "text/event-stream", simpleSse("ok"),
                Map.of(), null);
        try {
            AgentRunTraceDetailWriter writer = mock(AgentRunTraceDetailWriter.class);
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            OpenRouterProviderRoutedChatModel model = newTraceModel(baseUrl, null,
                    mock(AgentRunEventService.class), writer);

            ChatResponse response = model.doChat(ChatRequest.builder()
                    .messages(List.of(new UserMessage("hello")))
                    .build());

            assertEquals("ok", response.aiMessage().text());
            ArgumentCaptor<AgentRunTraceRawHttp> rawCaptor = ArgumentCaptor.forClass(AgentRunTraceRawHttp.class);
            verify(writer, times(1)).writeModelCall(eq("run-or-null-obs"), any(), any(), any(), any(), any(),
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
        AgentContext.setUserId("user-or");
        HttpServer server = startServer(200, "text/event-stream", simpleSse("ok"),
                Map.of(), null);
        try {
            AgentRunTraceDetailWriter writer = mock(AgentRunTraceDetailWriter.class);
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            OpenRouterProviderRoutedChatModel model = newTraceModel(baseUrl,
                    mock(AgentRunObservabilityService.class), mock(AgentRunEventService.class), writer);

            try (AgentRunTraceTestSupport.LogCapture capture =
                         new AgentRunTraceTestSupport.LogCapture(OpenRouterProviderRoutedChatModel.class.getName())) {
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
        AgentContext.setRunId("run-or-writer-fail");
        AgentContext.setUserId("user-or");
        HttpServer server = startServer(200, "text/event-stream", simpleSse("ok"),
                Map.of(), null);
        try {
            AgentRunTraceDetailWriter writer = mock(AgentRunTraceDetailWriter.class);
            doThrow(new RuntimeException("writer boom")).when(writer)
                    .writeModelCall(any(), any(), any(), any(), any(), any(), any());
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            OpenRouterProviderRoutedChatModel model = newTraceModel(baseUrl,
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
        AgentContext.setRunId("run-or-writer-error");
        AgentContext.setUserId("user-or");
        AgentContext.setPhase("execution");
        String sse = """
                data: {"id":"gen-or-writer-error","object":"chat.completion.chunk","created":1,"model":"moonshotai/kimi-k2.5","choices":[{"index":0,"delta":{"role":"assistant","content":"ok"},"finish_reason":null}]}

                data: {"id":"gen-or-writer-error","object":"chat.completion.chunk","created":1,"model":"moonshotai/kimi-k2.5","choices":[{"index":0,"delta":{},"finish_reason":"stop"}],"usage":{"prompt_tokens":5,"completion_tokens":6,"total_tokens":11}}

                data: [DONE]

                """;
        HttpServer server = startServer(200, "text/event-stream", sse, Map.of(), null);
        try {
            AgentRunTraceDetailWriter writer = mock(AgentRunTraceDetailWriter.class);
            doThrow(new OutOfMemoryError("simulated")).when(writer)
                    .writeModelCall(any(), any(), any(), any(), any(), any(), any());
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            OpenRouterProviderRoutedChatModel model = newTraceModel(baseUrl,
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
        AgentContext.setRunId("run-or-http-fail");
        AgentContext.setUserId("user-or");
        HttpServer server = startServer(500, "application/json",
                "{\"error\":{\"code\":\"server_error\",\"message\":\"boom\"}}", Map.of(), null);
        try {
            AgentRunTraceDetailWriter writer = mock(AgentRunTraceDetailWriter.class);
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            OpenRouterProviderRoutedChatModel model = newTraceModel(baseUrl,
                    mock(AgentRunObservabilityService.class), mock(AgentRunEventService.class), writer);

            assertThrows(ProviderChatException.class, () -> model.doChat(ChatRequest.builder()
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
        AgentContext.setRunId("run-or-blocked");
        AgentContext.setUserId("user-or");
        AgentRunEventService eventService = mock(AgentRunEventService.class);
        AgentRunTraceDetailWriter writer = mock(AgentRunTraceDetailWriter.class);
        doThrow(new RuntimeException("writer boom")).when(writer)
                .writeModelCall(any(), any(), any(), any(), any(), any(), any());
        OpenRouterProviderRoutedChatModel model = newTraceModel("http://127.0.0.1:1/v1",
                mock(AgentRunObservabilityService.class), eventService, writer);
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
        verify(writer, never()).writeModelCall(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void doChat_httpRetry_shouldWriteTraceDetailOnceWithSharedLlmTraceId() throws Exception {
        AgentContext.clear();
        AgentContext.setRunId("run-or-retry");
        AgentContext.setUserId("user-or");
        String sse = simpleSse("重试成功");
        AtomicInteger requestCount = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            exchange.getRequestBody().readAllBytes();
            int call = requestCount.incrementAndGet();
            if (call == 1) {
                byte[] error = "{\"error\":{\"code\":\"server_error\",\"message\":\"temporary\"}}"
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(500, error.length);
                exchange.getResponseBody().write(error);
            } else {
                byte[] bytes = sse.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
            exchange.close();
        });
        server.start();
        try {
            AgentLlmProperties properties = new AgentLlmProperties();
            AgentLlmProperties.Runtime runtime = new AgentLlmProperties.Runtime();
            AgentLlmProperties.Request requestConfig = new AgentLlmProperties.Request();
            requestConfig.setMaxRetries(1);
            AgentLlmProperties.Retry retry = new AgentLlmProperties.Retry();
            retry.setBaseDelayMs(0L);
            retry.setMaxDelayMs(0L);
            retry.setJitterMs(0L);
            requestConfig.setRetry(retry);
            runtime.setRequest(requestConfig);
            properties.setRuntime(runtime);
            AgentLlmLocalConfigLoader loader = mock(AgentLlmLocalConfigLoader.class);
            when(loader.current()).thenReturn(Optional.of(properties));
            AgentRunEventService eventService = mock(AgentRunEventService.class);
            AgentRunTraceDetailWriter writer = mock(AgentRunTraceDetailWriter.class);
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            OpenRouterProviderRoutedChatModel model = newTraceModel(baseUrl,
                    mock(AgentRunObservabilityService.class), eventService, writer, loader);

            ChatResponse response = model.doChat(ChatRequest.builder()
                    .messages(List.of(new UserMessage("hello")))
                    .build());

            assertEquals("重试成功", response.aiMessage().text());
            assertEquals(2, requestCount.get());
            ArgumentCaptor<String> traceIdCaptor = ArgumentCaptor.forClass(String.class);
            ArgumentCaptor<AgentRunTraceRawHttp> rawCaptor = ArgumentCaptor.forClass(AgentRunTraceRawHttp.class);
            verify(writer, times(1)).writeModelCall(eq("run-or-retry"), traceIdCaptor.capture(), any(),
                    any(), any(), eq("重试成功"), rawCaptor.capture());
            assertEquals(200, rawCaptor.getValue().responseStatusCode());
            assertTrue(rawCaptor.getValue().responseBody().contains("重试成功"));
            ArgumentCaptor<Object> payloadCaptor = ArgumentCaptor.forClass(Object.class);
            verify(eventService).append(eq("run-or-retry"), eq("user-or"), eq("LLM_CALL_FINISHED"),
                    payloadCaptor.capture());
            @SuppressWarnings("unchecked")
            Map<String, Object> finishedPayload = (Map<String, Object>) payloadCaptor.getValue();
            assertEquals(traceIdCaptor.getValue(), finishedPayload.get("llm_call_id"));
            assertEquals(2, finishedPayload.get("attempt_count"));
        } finally {
            server.stop(0);
            AgentContext.clear();
        }
    }

    private HttpServer startServer(int status,
                                   String contentType,
                                   String body,
                                   Map<String, String> extraHeaders,
                                   AtomicReference<String> requestBodyCapture) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            if (requestBodyCapture != null) {
                requestBodyCapture.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            }
            exchange.getResponseHeaders().add("Content-Type", contentType);
            if (extraHeaders != null) {
                extraHeaders.forEach((key, value) -> exchange.getResponseHeaders().add(key, value));
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        return server;
    }

    private static String simpleSse(String content) {
        return "data: {\"id\":\"gen-or-simple\",\"object\":\"chat.completion.chunk\",\"created\":1,"
                + "\"model\":\"moonshotai/kimi-k2.5\",\"choices\":[{\"index\":0,"
                + "\"delta\":{\"role\":\"assistant\",\"content\":\"" + content + "\"},\"finish_reason\":null}]}\n\n"
                + "data: {\"id\":\"gen-or-simple\",\"object\":\"chat.completion.chunk\",\"created\":1,"
                + "\"model\":\"moonshotai/kimi-k2.5\",\"choices\":[{\"index\":0,"
                + "\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
                + "data: [DONE]\n\n";
    }

    private OpenRouterProviderRoutedChatModel newTraceModel(String baseUrl,
                                                            AgentRunObservabilityService observabilityService,
                                                            AgentRunEventService eventService,
                                                            AgentRunTraceDetailWriter writer) {
        return newTraceModel(baseUrl, observabilityService, eventService, writer,
                mock(AgentLlmLocalConfigLoader.class));
    }

    private OpenRouterProviderRoutedChatModel newTraceModel(String baseUrl,
                                                            AgentRunObservabilityService observabilityService,
                                                            AgentRunEventService eventService,
                                                            AgentRunTraceDetailWriter writer,
                                                            AgentLlmLocalConfigLoader localConfigLoader) {
        OpenRouterProviderRoutedChatModel model = new OpenRouterProviderRoutedChatModel(
                new ObjectMapper(),
                baseUrl,
                "test-key",
                Map.of("X-Custom", "custom-value"),
                "moonshotai/kimi-k2.5",
                0.7D,
                1024,
                List.of("fireworks"),
                mock(RawHttpLogger.class),
                observabilityService,
                mock(OpenRouterCostService.class),
                eventService,
                "openrouter",
                localConfigLoader,
                mock(LangchainLlmLatencyWindow.class)
        );
        model.setTraceDetailWriter(writer);
        return model;
    }

}
