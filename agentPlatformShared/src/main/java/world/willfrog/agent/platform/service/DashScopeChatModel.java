package world.willfrog.agent.platform.service;

import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlocks;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.model.openai.internal.chat.ChatCompletionRequest;
import dev.langchain4j.model.openai.internal.chat.ChatCompletionResponse;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.ChatResponseMetadata;
import dev.langchain4j.model.openai.internal.OpenAiUtils;
import dev.langchain4j.model.output.FinishReason;
import dev.langchain4j.model.output.TokenUsage;
import lombok.RequiredArgsConstructor;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import world.willfrog.agent.platform.config.AgentLlmProperties;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.agent.platform.exception.RunBudgetException;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.math.BigDecimal;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * DashScope OpenAI 兼容 ChatModel 实现 (ALP-28)
 *
 * <p>与 OpenRouterProviderRoutedChatModel 分离，避免 provider 路由冲突。</p>
 * <p>默认启用流式输出（stream=true），内部聚合 SSE 流为完整响应。</p>
 * <p>支持 thinking 模式开关（enable_thinking），默认开启。</p>
 */
@RequiredArgsConstructor
@Slf4j
public class DashScopeChatModel implements ChatModel {

    private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder()
            .proxy(ProxySelector.getDefault())
            .connectTimeout(Duration.ofSeconds(45))
            .build();
    private static final int DEFAULT_THINKING_BUDGET = 38912;
    private static final Duration STREAM_IDLE_TIMEOUT = Duration.ofSeconds(25);

    private final ObjectMapper objectMapper;
    private final String baseUrl;
    private final String apiKey;
    private final String modelName;
    private final Double temperature;
    private final Integer maxTokens;
    private final RawHttpLogger httpLogger;
    private final AgentRunObservabilityService observabilityService;
    private final String endpointName;
    private final boolean enableThinking;
    private final AgentLlmLocalConfigLoader localConfigLoader;
    private final AgentRunEventService eventService;
    private final LangchainLlmLatencyWindow latencyWindow;

    @Setter
    private AgentRunBudgetService budgetService;

    // 运行轨迹长期留存写入服务：由 AgentAiServiceFactory 在创建模型后注入；保持原全参构造签名不变。
    @Setter
    private AgentRunTraceDetailWriter traceDetailWriter;

    // 模型调用成本记录：可空注入，测试未设置时跳过写入。
    @Setter
    private AgentRunLlmCallCostRecorder llmCallCostRecorder;

    @Override
    public ChatResponse doChat(ChatRequest chatRequest) {
        List<ChatMessage> messages = chatRequest.messages();
        List<ToolSpecification> toolSpecifications = chatRequest.toolSpecifications();
        String requestJson = null;
        long requestStartedAt = System.currentTimeMillis();
        String llmTraceId = UUID.randomUUID().toString().replace("-", "");
        boolean liveEventStarted = false;

        boolean clientWantsCapture = observabilityService != null
                && observabilityService.isCaptureLlmRequestsEnabled(AgentContext.getRunId());
        boolean endpointAllowed = httpLogger != null && httpLogger.shouldCapture(endpointName);
        boolean shouldCapture = clientWantsCapture && endpointAllowed;
        RawHttpLogger.HttpRequestRecord requestRecord = null;
        RawHttpLogger.HttpResponseRecord responseRecord = null;
        String curlCommand = null;
        List<Map<String, Object>> attempts = new ArrayList<>();
        TokenUsage billedTokenUsage = null;
        Integer billedCachedTokens = null;
        String costGenerationId = null;
        Double costActual = null;
        String costErrorMessage = null;
        Throwable costFailure = null;

        try {
            if (budgetService != null) {
                budgetService.checkBeforeLlmCall();
            }
            ChatCompletionRequest.Builder builder = ChatCompletionRequest.builder()
                    .model(OpenAiCompatibleChatModelSupport.nvl(modelName))
                    .messages(OpenAiUtils.toOpenAiMessages(messages == null ? List.of() : messages, true, "reasoning_content"))
                    .temperature(temperature)
                    .maxCompletionTokens(maxTokens);

            if (toolSpecifications != null && !toolSpecifications.isEmpty()) {
                builder.tools(OpenAiUtils.toTools(toolSpecifications, false));
            }

            ChatCompletionRequest request = builder.build();
            Map<String, Object> requestJsonMap = objectMapper.convertValue(
                    request,
                    new TypeReference<Map<String, Object>>() {
                    }
            );

            // 默认启用流式输出
            boolean useStream = true;
            // DashScope 不支持 tools + stream 同时使用
            if (toolSpecifications != null && !toolSpecifications.isEmpty()) {
                useStream = false;
            }
            requestJsonMap.put("stream", useStream);
            if (useStream) {
                requestJsonMap.put("stream_options", Map.of("include_usage", true));
            }

            applyRequestFormatting(requestJsonMap, messages, useStream);

            requestJson = objectMapper.writeValueAsString(requestJsonMap);
            String requestUrl = OpenAiCompatibleChatModelSupport.buildChatCompletionsUrl(baseUrl);
            Map<String, String> requestHeaders = OpenAiCompatibleChatModelSupport.buildRequestHeaders(apiKey);

            Duration requestTimeout = OpenRouterProviderRoutedChatModel.resolveRequestTimeout(
                    AgentContext.getStage(), AgentContext.getPhase());
            HttpRequest.Builder httpRequestBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(requestUrl))
                    .timeout(requestTimeout)
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .header("Authorization", "Bearer " + OpenAiCompatibleChatModelSupport.nvl(apiKey))
                    .POST(HttpRequest.BodyPublishers.ofString(requestJson, StandardCharsets.UTF_8));

            if (shouldCapture) {
                requestRecord = httpLogger.recordRequest(requestUrl, "POST", requestHeaders, requestJson);
            }

            // Debug curl 日志（热加载 debug.logLlmCurl）— 临时关闭：整包 request body 打 INFO 会撑爆远程 tmux 日志
            // if (isDebugCurlEnabled()) {
            //     curlCommand = buildCurlCommand(requestUrl, requestHeaders, requestJson);
            //     log.info("[LLM Debug CURL] endpoint={} model={}\n{}", endpointName, modelName, curlCommand);
            // }

            emitLlmCallStarted(llmTraceId, useStream);
            liveEventStarted = true;
            LlmRequestRetryPolicy retryPolicy = resolveRetryPolicy();
            AttemptResult attemptResult = sendWithRetry(httpRequestBuilder, requestJson, shouldCapture, requestRecord, requestStartedAt,
                    retryPolicy, requestTimeout, attempts);
            HttpResponse<java.io.InputStream> httpResponse = attemptResult.response();

            int statusCode = attemptResult.statusCode();
            long durationMs = System.currentTimeMillis() - requestStartedAt;

            ChatCompletionResponse completion;
            String reasoningContent = null;
            StreamingProgressTracker.StreamingProgressSnapshot progressSnapshot = null;
            String generationId = null;
            Map<String, Object> usageMap = null;
            // 提升到分支外：供成功路径的长期留存读取原始响应体与完整模型输出正文。
            String responseJson = null;
            String aggregatedBody = null;
            String rawModelOutputContent = null;

            if (useStream && statusCode >= 200 && statusCode < 300) {
                // 流式响应：解析 SSE
                StreamingProgressTracker tracker = createStreamingProgressTracker(llmTraceId);
                OpenAiCompatibleChatModelSupport.SseAggregateResult aggregateResult =
                        OpenAiCompatibleChatModelSupport.aggregateSseStream(
                                httpResponse.body(), objectMapper, log, tracker, STREAM_IDLE_TIMEOUT
                        );
                durationMs = System.currentTimeMillis() - requestStartedAt;
                latencyWindow.record(durationMs);
                progressSnapshot = tracker.onStreamComplete(durationMs);
                completion = aggregateResult.completionResponse();
                reasoningContent = aggregateResult.reasoningContent();
                generationId = aggregateResult.lastId();
                usageMap = aggregateResult.lastUsage();
                // 流式完整正文取聚合结果（保留模型原始正文，不取去掉 <think> 标签后的展示文本）。
                rawModelOutputContent = aggregateResult.content();

                // 为了 HTTP 捕获，将聚合后的响应体序列化
                aggregatedBody = objectMapper.writeValueAsString(
                        objectMapper.convertValue(completion, new TypeReference<Map<String, Object>>() {
                        })
                );
                if (shouldCapture) {
                    Map<String, String> responseHeaders = new java.util.HashMap<>();
                    responseHeaders.put("Content-Type", "application/json");
                    responseRecord = httpLogger.recordResponse(statusCode, responseHeaders, aggregatedBody, durationMs);
                    curlCommand = httpLogger.toCurlCommand(requestRecord);
                }
            } else {
                // 非流式响应或错误：读取完整 body
                responseJson = attemptResult.errorBody();
                if (httpResponse != null) {
                    try (BufferedReader reader = new BufferedReader(
                            new InputStreamReader(httpResponse.body(), StandardCharsets.UTF_8))) {
                        responseJson = reader.lines().collect(java.util.stream.Collectors.joining("\n"));
                    }
                }

                if (shouldCapture) {
                    if (httpResponse != null) {
                        Map<String, String> responseHeaders = httpLogger.extractHeaders(httpResponse);
                        responseRecord = httpLogger.recordResponse(statusCode, responseHeaders, responseJson, durationMs);
                        curlCommand = httpLogger.toCurlCommand(requestRecord);
                    } else {
                        responseRecord = attemptResult.responseRecord();
                    }
                }

                if (statusCode < 200 || statusCode >= 300) {
                    String detail = "DashScope chat completion failed"
                            + " (http=" + statusCode
                            + ", model=" + OpenAiCompatibleChatModelSupport.nvl(modelName)
                            + ", error=" + OpenAiCompatibleChatModelSupport.shorten(responseJson)
                            + ", request=" + OpenAiCompatibleChatModelSupport.shorten(requestJson) + ")";
                    log.warn(detail);
                    throw new IllegalStateException(detail);
                }

                completion = objectMapper.readValue(responseJson, ChatCompletionResponse.class);
                generationId = extractGenerationId(completion, responseJson);
                usageMap = extractUsageMap(completion);
                // 非流式响应也可能包含 reasoning_content
                reasoningContent = extractReasoningContentFromResponse(responseJson);
                // 非流式完整正文：供成功路径的长期留存使用，保持模型原始正文（含 <think> 标签）。
                rawModelOutputContent = extractModelOutputContent(completion);
            }

            AiMessage aiMessage = OpenAiUtils.aiMessageFrom(completion, true);

            // 从 reasoningContent 或 <think> 标签提取 thinking
            String finalThinking = reasoningContent;
            if (finalThinking == null || finalThinking.isBlank()) {
                ThinkingContent thinking = extractThinkingContent(aiMessage == null ? null : aiMessage.text());
                if (thinking.hasThinking()) {
                    finalThinking = thinking.thinking();
                    if (aiMessage != null) {
                        aiMessage = AiMessage.builder()
                                .text(thinking.content())
                                .thinking(finalThinking)
                                .toolExecutionRequests(aiMessage.toolExecutionRequests())
                                .build();
                    }
                }
            }

            if (finalThinking != null && !finalThinking.isBlank()) {
                AgentContext.setThinkingContent(finalThinking);
            }
            if (progressSnapshot != null) {
                AgentContext.setStreamingProgress(progressSnapshot);
            }

            billedTokenUsage = OpenAiUtils.tokenUsageFrom(completion.usage());
            billedCachedTokens = extractCachedTokensFromUsage(usageMap != null ? usageMap : completion.usage());
            FinishReason finishReason = OpenAiCompatibleChatModelSupport.extractFinishReason(completion);
            Double actualCost = extractActualCostFromUsageOrJson(usageMap, responseJson);
            costGenerationId = generationId;
            costActual = actualCost;
            // 响应完成时间：用于长期留存的 occurred_at，不包含后续观测与实时事件上报耗时。
            OffsetDateTime occurredAt = OffsetDateTime.now();

            String observabilityTraceId = recordObservability(
                    shouldCapture,
                    llmTraceId,
                    billedTokenUsage,
                    billedCachedTokens,
                    requestRecord,
                    responseRecord,
                    curlCommand,
                    requestStartedAt,
                    durationMs,
                    null,
                    finalThinking,
                    progressSnapshot,
                    attempts);
            emitLlmCallFinished(llmTraceId, billedTokenUsage, durationMs, actualCost, generationId, null, observabilityTraceId, attempts);

            // 运行轨迹长期留存：仅在流式/非流式成功路径、现有上报之后写入完整内容；失败 catch 路径不挂写入。
            String responseBodyForTrace = useStream ? aggregatedBody : responseJson;
            recordModelCallTrace(llmTraceId, requestUrl, requestHeaders, requestJson, statusCode,
                    httpResponse, responseBodyForTrace, finalThinking, rawModelOutputContent, occurredAt);

            return ChatResponse.builder()
                    .aiMessage(aiMessage)
                    .metadata(ChatResponseMetadata.builder()
                            .tokenUsage(billedTokenUsage)
                            .finishReason(finishReason)
                            .build())
                    .build();

        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            long durationMs = System.currentTimeMillis() - requestStartedAt;
            costFailure = e;
            costErrorMessage = "INTERRUPTED";
            String observabilityTraceId = recordObservability(
                    shouldCapture,
                    llmTraceId,
                    billedTokenUsage,
                    billedCachedTokens,
                    requestRecord,
                    responseRecord,
                    curlCommand,
                    requestStartedAt,
                    durationMs,
                    "INTERRUPTED",
                    null,
                    null,
                    attempts);
            if (liveEventStarted) {
                emitLlmCallFinished(llmTraceId, null, durationMs, null, null, "INTERRUPTED", observabilityTraceId, attempts);
            }
            String detail = "DashScope chat completion interrupted"
                    + " (model=" + OpenAiCompatibleChatModelSupport.nvl(modelName) + ")";
            throw new IllegalStateException(detail, e);

        } catch (Exception e) {
            if (ModelSendBlocks.isBlocked(e) && attempts.isEmpty()) {
                ModelSendBlocks.rethrowIfBlocked(e);
            }
            long durationMs = System.currentTimeMillis() - requestStartedAt;
            String errorType = e.getClass().getSimpleName();
            costFailure = e;
            costErrorMessage = errorType + ": " + e.getMessage();
            String observabilityTraceId = recordObservability(
                    shouldCapture,
                    llmTraceId,
                    billedTokenUsage,
                    billedCachedTokens,
                    requestRecord,
                    responseRecord,
                    curlCommand,
                    requestStartedAt,
                    durationMs,
                    costErrorMessage,
                    null,
                    null,
                    attempts);
            if (liveEventStarted) {
                emitLlmCallFinished(llmTraceId, null, durationMs, null, null,
                        costErrorMessage, observabilityTraceId, attempts);
            }
            ModelSendBlocks.rethrowIfBlocked(e);
            String detail = "DashScope chat completion failed"
                    + " (model=" + OpenAiCompatibleChatModelSupport.nvl(modelName)
                    + ", error=" + OpenAiCompatibleChatModelSupport.shorten(e.getMessage())
                    + ", request=" + OpenAiCompatibleChatModelSupport.shorten(requestJson) + ")";
            log.warn(detail, e);
            throw new IllegalStateException(detail, e);
        } finally {
            recordLlmCallCostOnce(
                    llmTraceId,
                    attempts,
                    billedTokenUsage,
                    billedCachedTokens,
                    costActual,
                    costGenerationId,
                    costErrorMessage,
                    costFailure,
                    System.currentTimeMillis() - requestStartedAt);
        }
    }

    private String extractReasoningContentFromResponse(String responseJson) {
        if (responseJson == null || responseJson.isBlank()) {
            return null;
        }
        try {
            Map<String, Object> json = objectMapper.readValue(responseJson, new TypeReference<>() {
            });
            Object choices = json.get("choices");
            if (choices instanceof List<?> list && !list.isEmpty()) {
                Object first = list.get(0);
                if (first instanceof Map<?, ?> choice) {
                    Object message = choice.get("message");
                    if (message instanceof Map<?, ?> msg) {
                        Object rc = msg.get("reasoning_content");
                        if (rc instanceof String s && !s.isBlank()) {
                            return s;
                        }
                    }
                }
            }
        } catch (Exception e) {
            log.debug("从非流式响应提取 reasoning_content 失败: {}", e.getMessage());
        }
        return null;
    }

    /**
     * 把一次成功模型调用的完整内容提交给运行轨迹长期留存写入服务。
     *
     * <p>只传内容字符串与原始请求/响应片段：不在调用线程拼接 RAW_HTTP JSON、不做脱敏、不访问数据库；
     * 写入服务内部及本方法都捕获全部异常，不改变原成功返回值。traceId 使用本次逻辑调用的
     * {@code llmTraceId}，同一次逻辑调用内的 HTTP 重试共享同一 id。</p>
     */
    private void recordModelCallTrace(String llmTraceId,
                                      String requestUrl,
                                      Map<String, String> requestHeaders,
                                      String requestJson,
                                      int statusCode,
                                      HttpResponse<?> httpResponse,
                                      String responseBody,
                                      String reasoningContent,
                                      String modelOutputContent,
                                      OffsetDateTime occurredAt) {
        AgentRunTraceDetailWriter writer = traceDetailWriter;
        if (writer == null) {
            return;
        }
        try {
            String reasoning = reasoningContent;
            if (reasoning != null && reasoning.isBlank()) {
                reasoning = null;
            }
            // 真实响应头从本次 HTTP 响应对象读取；不依赖 shouldCapture 或 RawHttpLogger。
            AgentRunTraceRawHttp rawHttp = new AgentRunTraceRawHttp(
                    requestUrl,
                    "POST",
                    requestHeaders,
                    requestJson,
                    statusCode,
                    ModelCallTraceHooks.extractResponseHeaders(httpResponse),
                    responseBody);
            boolean attempted = ModelCallTraceHooks.safeWriteModelCall(
                    writer,
                    log,
                    endpointName,
                    AgentContext.getRunId(),
                    llmTraceId,
                    occurredAt,
                    requestJson,
                    reasoning,
                    modelOutputContent,
                    rawHttp);
            if (attempted) {
                ModelCallTraceHooks.markProviderTraceWritten();
            }
        } catch (Throwable t) {
            log.warn("运行轨迹长期留存组装模型调用内容异常（已忽略）: entry={} traceId={} error={}",
                    endpointName, llmTraceId, t.getClass().getSimpleName());
        }
    }

    private String extractModelOutputContent(ChatCompletionResponse completion) {
        if (completion == null || completion.choices() == null || completion.choices().isEmpty()) {
            return null;
        }
        var choice = completion.choices().get(0);
        if (choice == null || choice.message() == null) {
            return null;
        }
        return choice.message().content();
    }

    private AttemptResult sendWithRetry(HttpRequest.Builder httpRequestBuilder,
                                        String requestJson,
                                        boolean shouldCapture,
                                        RawHttpLogger.HttpRequestRecord requestRecord,
                                        long logicalStartedAt,
                                        LlmRequestRetryPolicy retryPolicy,
                                        Duration requestTimeout,
                                        List<Map<String, Object>> attempts) throws IOException, InterruptedException {
        RawHttpLogger.HttpResponseRecord lastResponseRecord = null;
        String lastErrorBody = null;
        int lastStatusCode = -1;
        LlmRequestRetryPolicy effectivePolicy = retryPolicy == null
                ? LlmRequestRetryPolicy.withMaxRetries(null)
                : retryPolicy;
        int cappedAttempts = effectivePolicy.maxAttempts();
        for (int attempt = 1; attempt <= cappedAttempts; attempt++) {
            effectivePolicy.checkAttemptBudget(attempt);
            if (budgetService != null) {
                budgetService.checkHttpAttempt(attempt);
            }
            long attemptStarted = System.currentTimeMillis();
            try {
                HttpRequest httpRequest = httpRequestBuilder.build();
                HttpResponse<java.io.InputStream> httpResponse = HTTP_CLIENT.send(
                        httpRequest,
                        HttpResponse.BodyHandlers.ofInputStream()
                );
                int status = httpResponse.statusCode();
                long attemptDuration = System.currentTimeMillis() - attemptStarted;
                Map<String, Object> attemptMeta = new LinkedHashMap<>();
                attemptMeta.put("attempt", attempt);
                attemptMeta.put("httpStatus", status);
                attemptMeta.put("durationMs", attemptDuration);
                attemptMeta.put("timeoutSeconds", requestTimeout.toSeconds());
                attempts.add(attemptMeta);

                if (status >= 200 && status < 300) {
                    return new AttemptResult(httpResponse, null, status, null, attempts);
                }

                String body;
                try (BufferedReader reader = new BufferedReader(
                        new InputStreamReader(httpResponse.body(), StandardCharsets.UTF_8))) {
                    body = reader.lines().collect(java.util.stream.Collectors.joining("\n"));
                }
                lastErrorBody = body;
                lastStatusCode = status;
                if (shouldCapture && httpLogger != null) {
                    Map<String, String> responseHeaders = httpLogger.extractHeaders(httpResponse);
                    lastResponseRecord = httpLogger.recordResponse(
                            status, responseHeaders, body, System.currentTimeMillis() - logicalStartedAt);
                }
                attemptMeta.put("retryable", effectivePolicy.isRetryableStatus(status));
                attemptMeta.put("error", OpenAiCompatibleChatModelSupport.shorten(body));
                if (!effectivePolicy.shouldRetryStatus(status, attempt)) {
                    return new AttemptResult(httpResponse, lastResponseRecord, status, body, attempts);
                }
            } catch (IOException e) {
                ModelSendBlocks.rethrowIfBlocked(e);
                long attemptDuration = System.currentTimeMillis() - attemptStarted;
                Map<String, Object> attemptMeta = new LinkedHashMap<>();
                attemptMeta.put("attempt", attempt);
                attemptMeta.put("durationMs", attemptDuration);
                attemptMeta.put("timeoutSeconds", requestTimeout.toSeconds());
                attemptMeta.put("retryable", effectivePolicy.isRetryableException(e));
                attemptMeta.put("error", e.getClass().getSimpleName() + ": " + e.getMessage());
                attempts.add(attemptMeta);
                if (!effectivePolicy.shouldRetryException(e, attempt)) {
                    return new AttemptResult(null, lastResponseRecord, -1,
                            e.getClass().getSimpleName() + ": " + e.getMessage(), attempts);
                }
            }
            effectivePolicy.sleepBeforeRetry(attempt);
        }
        return new AttemptResult(null, lastResponseRecord, lastStatusCode, lastErrorBody, attempts);
    }

    private record AttemptResult(
            HttpResponse<java.io.InputStream> response,
            RawHttpLogger.HttpResponseRecord responseRecord,
            int statusCode,
            String errorBody,
            List<Map<String, Object>> attempts
    ) {
    }

    private LlmRequestRetryPolicy resolveRetryPolicy() {
        AgentLlmProperties.Request requestConfig = resolveRequestConfig();
        return LlmRequestRetryPolicy.withConfig(
                resolveRequestMaxRetries(requestConfig),
                requestConfig == null ? null : requestConfig.getRetry()
        );
    }

    private Integer resolveRequestMaxRetries(AgentLlmProperties.Request requestConfig) {
        Integer configured = requestConfig == null ? null : requestConfig.getMaxRetries();
        if (configured != null && configured >= 0) {
            return configured;
        }
        if (budgetService != null) {
            return Math.max(0, budgetService.maxHttpAttemptsPerLogicalCall() - 1);
        }
        return LlmRequestRetryPolicy.DEFAULT_MAX_RETRIES;
    }

    private AgentLlmProperties.Request resolveRequestConfig() {
        if (localConfigLoader == null) {
            return null;
        }
        return localConfigLoader.current()
                .map(AgentLlmProperties::getRuntime)
                .map(AgentLlmProperties.Runtime::getRequest)
                .orElse(null);
    }

    private String recordObservability(
            boolean shouldCapture,
            String llmCallId,
            TokenUsage tokenUsage,
            Integer cachedTokens,
            RawHttpLogger.HttpRequestRecord request,
            RawHttpLogger.HttpResponseRecord response,
            String curlCommand,
            long startedAtMillis,
            long durationMs,
            String errorMessage,
            String thinkingContent,
            StreamingProgressTracker.StreamingProgressSnapshot streamingProgress,
            List<Map<String, Object>> attempts) {
        try {
            if (observabilityService == null) {
                return null;
            }
            if (shouldCapture) {
                return reportLlmCall(
                        llmCallId,
                        request,
                        response,
                        curlCommand,
                        startedAtMillis,
                        durationMs,
                        errorMessage,
                        thinkingContent,
                        streamingProgress,
                        attempts);
            }
            boolean hasTokens = tokenUsage != null;
            boolean hasError = errorMessage != null && !errorMessage.isBlank();
            if (!hasTokens && !hasError) {
                return null;
            }
            return recordBillingWithoutRawHttp(
                    llmCallId,
                    tokenUsage,
                    cachedTokens,
                    startedAtMillis,
                    durationMs,
                    errorMessage,
                    thinkingContent,
                    streamingProgress,
                    attempts);
        } catch (Exception e) {
            log.warn("DashScope observability record failed (ignored): {}", e.getMessage());
            return null;
        }
    }

    private String recordBillingWithoutRawHttp(
            String llmCallId,
            TokenUsage tokenUsage,
            Integer cachedTokens,
            long startedAtMillis,
            long durationMs,
            String errorMessage,
            String thinkingContent,
            StreamingProgressTracker.StreamingProgressSnapshot streamingProgress,
            List<Map<String, Object>> attempts) {
        String runId = AgentContext.getRunId();
        String phase = AgentContext.getPhase();
        if (runId == null || runId.isBlank()) {
            return null;
        }
        long completedAtMillis = startedAtMillis + durationMs;
        return observabilityService.recordLlmCallWithRawHttp(
                runId,
                phase != null ? phase : "unknown",
                tokenUsage,
                cachedTokens,
                durationMs,
                startedAtMillis,
                completedAtMillis,
                endpointName,
                modelName,
                errorMessage,
                thinkingContent,
                streamingProgress,
                null,
                null,
                null,
                attempts,
                llmCallId
        );
    }

    private Integer extractCachedTokensFromUsage(Object usage) {
        if (usage == null) {
            return null;
        }
        try {
            Map<String, Object> usageMap = objectMapper.convertValue(usage, new TypeReference<>() {
            });
            Object details = usageMap.get("prompt_tokens_details");
            if (details instanceof Map<?, ?> detailsMap) {
                Object cached = detailsMap.get("cached_tokens");
                if (cached instanceof Number number) {
                    return number.intValue();
                }
            }
        } catch (Exception e) {
            log.debug("Failed to extract cached tokens from usage: {}", e.getMessage());
        }
        return null;
    }

    private String reportLlmCall(
            String llmCallId,
            RawHttpLogger.HttpRequestRecord request,
            RawHttpLogger.HttpResponseRecord response,
            String curlCommand,
            long startedAtMillis,
            long durationMs,
            String errorMessage,
            String thinkingContent,
            StreamingProgressTracker.StreamingProgressSnapshot streamingProgress,
            List<Map<String, Object>> attempts) {

        if (observabilityService == null) {
            return null;
        }

        String runId = AgentContext.getRunId();
        String phase = AgentContext.getPhase();

        if (runId == null || runId.isBlank()) {
            return null;
        }

        TokenUsage tokenUsage = OpenAiCompatibleChatModelSupport.extractTokenUsageFromResponse(objectMapper, response, log);
        Integer cachedTokens = OpenAiCompatibleChatModelSupport.extractCachedTokensFromResponse(objectMapper, response, log);
        long completedAtMillis = startedAtMillis + durationMs;

        return observabilityService.recordLlmCallWithRawHttp(
                runId,
                phase != null ? phase : "unknown",
                tokenUsage,
                cachedTokens,
                durationMs,
                startedAtMillis,
                completedAtMillis,
                endpointName,
                modelName,
                errorMessage,
                thinkingContent,
                streamingProgress,
                request,
                response,
                curlCommand,
                attempts,
                llmCallId
        );
    }

    private String reportLlmCall(
            String llmCallId,
            RawHttpLogger.HttpRequestRecord request,
            RawHttpLogger.HttpResponseRecord response,
            String curlCommand,
            long startedAtMillis,
            long durationMs,
            String errorMessage,
            String thinkingContent,
            StreamingProgressTracker.StreamingProgressSnapshot streamingProgress) {
        if (observabilityService == null) {
            return null;
        }
        String runId = AgentContext.getRunId();
        String phase = AgentContext.getPhase();
        if (runId == null || runId.isBlank()) {
            return null;
        }
        TokenUsage tokenUsage = OpenAiCompatibleChatModelSupport.extractTokenUsageFromResponse(objectMapper, response, log);
        Integer cachedTokens = OpenAiCompatibleChatModelSupport.extractCachedTokensFromResponse(objectMapper, response, log);
        long completedAtMillis = startedAtMillis + durationMs;
        return observabilityService.recordLlmCallWithRawHttp(
                runId,
                phase != null ? phase : "unknown",
                tokenUsage,
                cachedTokens,
                durationMs,
                startedAtMillis,
                completedAtMillis,
                endpointName,
                modelName,
                errorMessage,
                thinkingContent,
                streamingProgress,
                request,
                response,
                curlCommand,
                llmCallId
        );
    }

    /**
     * 应用请求格式化：structured output 时设置 response_format，同时禁用 thinking。
     * package-private，供回归测试直接访问。
     */
    void applyRequestFormatting(Map<String, Object> requestJsonMap, List<ChatMessage> messages, boolean useStream) {
        AgentContext.StructuredOutputSpec structuredOutputSpec = AgentContext.getStructuredOutputSpec();
        if (structuredOutputSpec != null) {
            // DashScope 使用 json_object，不支持 OpenRouter 的 json_schema 格式
            requestJsonMap.put("response_format", Map.of("type", "json_object"));
        }
        // DashScope 深度思考模型多数仅支持流式输出，stream=false 时不应开启 thinking
        // 结构化输出与 thinking 模式冲突（Json mode 不支持 enable_thinking=true）
        boolean structuredOutputEnabled = structuredOutputSpec != null || isStructuredOutputEnabledInConfig();
        if (useStream && !structuredOutputEnabled) {
            applyThinkingConfig(requestJsonMap, messages);
        }
    }

    private boolean isStructuredOutputEnabledInConfig() {
        if (localConfigLoader == null) {
            return false;
        }
        Optional<AgentLlmProperties> current = localConfigLoader.current();
        if (current == null || current.isEmpty()) {
            return false;
        }
        Boolean enabled = current
                .map(AgentLlmProperties::getRuntime)
                .map(AgentLlmProperties.Runtime::getPlanning)
                .map(AgentLlmProperties.Planning::getStructuredOutput)
                .map(AgentLlmProperties.StructuredOutput::getEnabled)
                .orElse(null);
        return enabled == null || enabled;
    }

    private void applyThinkingConfig(Map<String, Object> requestJsonMap, List<ChatMessage> messages) {
        if (!enableThinking) {
            return;
        }
        if (!supportsThinking(modelName)) {
            return;
        }
        requestJsonMap.put("enable_thinking", true);
        int thinkingBudget = DEFAULT_THINKING_BUDGET;
        Object mct = requestJsonMap.get("max_completion_tokens");
        if (mct instanceof Number n) {
            int maxCompletionTokens = n.intValue();
            if (maxCompletionTokens > 0 && maxCompletionTokens <= thinkingBudget) {
                thinkingBudget = Math.max(1, maxCompletionTokens - 1);
            }
        }
        requestJsonMap.put("thinking_budget", thinkingBudget);
    }

    private boolean supportsThinking(String modelName) {
        if (modelName == null) {
            return false;
        }
        String normalized = modelName.trim().toLowerCase();
        return normalized.startsWith("qwen3.5") || normalized.startsWith("qwen3.6");
    }

    private ThinkingContent extractThinkingContent(String content) {
        if (content == null || content.isBlank()) {
            return new ThinkingContent(content, "");
        }
        StringBuilder cleaned = new StringBuilder();
        StringBuilder thinking = new StringBuilder();
        int index = 0;
        while (true) {
            int start = content.indexOf("<think>", index);
            if (start < 0) {
                break;
            }
            int end = content.indexOf("</think>", start);
            if (end < 0) {
                break;
            }
            cleaned.append(content, index, start);
            String chunk = content.substring(start + "<think>".length(), end).trim();
            if (!chunk.isEmpty()) {
                if (thinking.length() > 0) {
                    thinking.append("\n");
                }
                thinking.append(chunk);
            }
            index = end + "</think>".length();
        }
        cleaned.append(content.substring(index));
        String cleanedText = cleaned.toString().trim();
        return new ThinkingContent(cleanedText, thinking.toString().trim());
    }

    private record ThinkingContent(String content, String thinking) {
        private boolean hasThinking() {
            return thinking != null && !thinking.isBlank();
        }
    }

    /**
     * 检查是否开启 curl debug 日志（热加载）。
     */
    private boolean isDebugCurlEnabled() {
        // 与上方 [LLM Debug CURL] 一并临时关闭，避免 Nacos debug.logLlmCurl=true 时仍打全量请求
        return false;
        // if (localConfigLoader == null) {
        //     return false;
        // }
        // return localConfigLoader.current()
        //         .map(cfg -> cfg.getDebug())
        //         .map(debug -> debug.getLogLlmCurl())
        //         .orElse(false);
    }

    private StreamingProgressTracker createStreamingProgressTracker(String llmTraceId) {
        String runId = AgentContext.getRunId();
        String userId = AgentContext.getUserId();
        String phase = AgentContext.getPhase();
        boolean observabilityEnabled = isStreamingProgressReportEnabled()
                && observabilityService != null
                && runId != null
                && !runId.isBlank();
        boolean liveEventEnabled = eventService != null
                && runId != null
                && !runId.isBlank()
                && userId != null
                && !userId.isBlank();
        boolean reportEnabled = observabilityEnabled || liveEventEnabled;
        return new StreamingProgressTracker(
                log,
                modelName,
                endpointName,
                isSseProgressLogEnabled(),
                reportEnabled,
                streamingProgressUpdateIntervalMs(),
                (snapshot, completed) -> {
                    if (observabilityEnabled) {
                        observabilityService.recordStreamingProgress(
                                runId,
                                phase != null ? phase : "unknown",
                                endpointName,
                                modelName,
                                snapshot,
                                completed
                        );
                    }
                    emitLlmCallDelta(llmTraceId, snapshot);
                }
        );
    }

    private boolean isStreamingProgressReportEnabled() {
        return localConfigLoader == null
                || localConfigLoader.current()
                .map(AgentLlmProperties::getObservability)
                .map(AgentLlmProperties.Observability::getStreamingProgress)
                .map(AgentLlmProperties.StreamingProgress::getEnabled)
                .map(Boolean.TRUE::equals)
                .orElse(true);
    }

    private long streamingProgressUpdateIntervalMs() {
        return localConfigLoader == null ? 3000L
                : localConfigLoader.current()
                .map(AgentLlmProperties::getObservability)
                .map(AgentLlmProperties.Observability::getStreamingProgress)
                .map(AgentLlmProperties.StreamingProgress::getUpdateIntervalMs)
                .filter(v -> v != null && v > 0)
                .map(Integer::longValue)
                .orElse(3000L);
    }

    private boolean isSseProgressLogEnabled() {
        return localConfigLoader != null
                && localConfigLoader.current()
                .map(AgentLlmProperties::getDebug)
                .map(AgentLlmProperties.Debug::getLogSseProgress)
                .map(Boolean.TRUE::equals)
                .orElse(false);
    }

    /**
     * 构建 curl 命令字符串。
     */
    private String buildCurlCommand(String url, Map<String, String> headers, String body) {
        StringBuilder curl = new StringBuilder();
        curl.append("curl -X POST \\\n");
        curl.append("  \"").append(url).append("\" \\\n");
        if (headers != null) {
            headers.forEach((key, value) -> {
                String headerName = key.toLowerCase();
                if (headerName.contains("authorization")) {
                    curl.append("  -H \"").append(key).append(": Bearer $API_KEY\" \\\n");
                } else {
                    curl.append("  -H \"").append(key).append(": ").append(value).append("\" \\\n");
                }
            });
        }
        if (body != null && !body.isEmpty()) {
            String escapedBody = body.replace("'", "'\"'\"'");
            curl.append("  -d '").append(escapedBody).append("'");
        }
        return curl.toString();
    }

    private void emitLlmCallStarted(String llmTraceId, boolean stream) {
        if (eventService == null) {
            return;
        }
        String runId = AgentContext.getRunId();
        String userId = AgentContext.getUserId();
        if (runId == null || userId == null) {
            log.debug("Skip DashScope LLM_CALL_STARTED: missing runId or userId in AgentContext");
            return;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        AgentSsePayloadSupport.putLlmCallIds(payload, llmTraceId);
        payload.put("model", OpenAiCompatibleChatModelSupport.nvl(modelName));
        payload.put("endpoint", OpenAiCompatibleChatModelSupport.nvl(endpointName));
        payload.put("phase", OpenAiCompatibleChatModelSupport.nvl(AgentContext.getPhase()));
        AgentSsePayloadSupport.putExecutionAttribution(payload);
        payload.put("stream", stream);
        payload.put("started_at_ms", System.currentTimeMillis());
        try {
            eventService.append(runId, userId, "LLM_CALL_STARTED", payload);
        } catch (Exception e) {
            log.warn("DashScope LLM_CALL_STARTED event emit failed (ignored): {}", e.getMessage());
        }
    }

    private void emitLlmCallDelta(String llmTraceId, StreamingProgressTracker.StreamingProgressSnapshot snapshot) {
        if (eventService == null || snapshot == null) {
            return;
        }
        String runId = AgentContext.getRunId();
        String userId = AgentContext.getUserId();
        if (runId == null || userId == null) {
            return;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        AgentSsePayloadSupport.putLlmCallIds(payload, llmTraceId);
        AgentSsePayloadSupport.putExecutionAttribution(payload);
        payload.put("content_chars", snapshot.contentCharCount());
        payload.put("reasoning_chars", snapshot.reasoningCharCount());
        payload.put("tool_call_chars", snapshot.toolCallCharCount());
        payload.put("chunk_count", snapshot.chunkCount());
        payload.put("chars_per_second", Math.round(snapshot.charsPerSecond() * 10.0) / 10.0);
        payload.put("estimated_output_tokens", snapshot.totalCharCount() / 4);
        try {
            eventService.append(runId, userId, "LLM_CALL_DELTA", payload);
        } catch (Exception e) {
            log.warn("DashScope LLM_CALL_DELTA event emit failed (ignored): {}", e.getMessage());
        }
    }

    private void emitLlmCallFinished(String llmTraceId,
                                     TokenUsage tokenUsage,
                                     long durationMs,
                                     Double actualCost,
                                     String generationId,
                                     String errorPreview,
                                     String observabilityTraceId,
                                     List<Map<String, Object>> attempts) {
        if (eventService == null) {
            return;
        }
        String runId = AgentContext.getRunId();
        String userId = AgentContext.getUserId();
        if (runId == null || userId == null) {
            log.debug("Skip DashScope LLM_CALL_FINISHED: missing runId or userId in AgentContext");
            return;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        AgentSsePayloadSupport.putLlmCallIds(payload, llmTraceId);
        payload.put("model", OpenAiCompatibleChatModelSupport.nvl(modelName));
        payload.put("endpoint", OpenAiCompatibleChatModelSupport.nvl(endpointName));
        payload.put("phase", OpenAiCompatibleChatModelSupport.nvl(AgentContext.getPhase()));
        AgentSsePayloadSupport.putExecutionAttribution(payload);
        payload.put("duration_ms", Math.max(0L, durationMs));
        payload.put("success", errorPreview == null);
        putAttemptPayload(payload, attempts);
        if (errorPreview != null) {
            payload.put("error_preview", errorPreview.length() > 500 ? errorPreview.substring(0, 500) : errorPreview);
        }
        if (tokenUsage != null) {
            payload.put("input_tokens", tokenUsage.inputTokenCount());
            payload.put("output_tokens", tokenUsage.outputTokenCount());
            payload.put("total_tokens", tokenUsage.totalTokenCount());
        }
        if (actualCost != null) {
            payload.put("actual_cost", actualCost);
        }
        if (generationId != null && !generationId.isBlank()) {
            payload.put("generation_id", generationId);
        }
        if (observabilityTraceId != null && !observabilityTraceId.isBlank()) {
            payload.put("observability_trace_id", observabilityTraceId);
        }
        try {
            eventService.append(runId, userId, "LLM_CALL_FINISHED", payload);
        } catch (Exception e) {
            log.warn("DashScope LLM_CALL_FINISHED event emit failed (ignored): {}", e.getMessage());
        }
    }

    private void emitLlmCallFinished(String llmTraceId,
                                     TokenUsage tokenUsage,
                                     long durationMs,
                                     Double actualCost,
                                     String generationId,
                                     String errorPreview,
                                     String observabilityTraceId) {
        emitLlmCallFinished(llmTraceId, tokenUsage, durationMs, actualCost, generationId,
                errorPreview, observabilityTraceId, List.of());
    }

    private void putAttemptPayload(Map<String, Object> payload, List<Map<String, Object>> attempts) {
        if (attempts == null || attempts.isEmpty()) {
            payload.put("attempt_count", 0);
            return;
        }
        payload.put("attempt_count", attempts.size());
        payload.put("attempts", attempts);
    }

    private Double extractActualCostFromUsage(Map<String, Object> usage) {
        if (usage == null) {
            return null;
        }
        Object cost = usage.get("cost");
        if (cost instanceof Number n) {
            return n.doubleValue();
        }
        return null;
    }

    private Double extractActualCostFromUsageOrJson(Map<String, Object> usage, String responseJson) {
        Double fromUsage = extractActualCostFromUsage(usage);
        if (fromUsage != null) {
            return fromUsage;
        }
        if (responseJson == null || responseJson.isBlank()) {
            return null;
        }
        try {
            Map<String, Object> json = objectMapper.readValue(responseJson, new TypeReference<>() {
            });
            Object usageNode = json.get("usage");
            if (usageNode instanceof Map<?, ?> map) {
                Object cost = map.get("cost");
                if (cost instanceof Number n) {
                    return n.doubleValue();
                }
            }
        } catch (Exception e) {
            log.debug("从非流式响应提取 cost 失败: {}", e.getMessage());
        }
        return null;
    }

    private String extractGenerationId(ChatCompletionResponse completion, String responseJson) {
        if (completion != null) {
            String id = completion.id();
            if (id != null && !id.isBlank()) {
                return id;
            }
        }
        return extractIdFromResponseJson(responseJson);
    }

    private String extractIdFromResponseJson(String responseJson) {
        if (responseJson == null || responseJson.isBlank()) {
            return null;
        }
        try {
            Map<String, Object> json = objectMapper.readValue(responseJson, new TypeReference<>() {
            });
            Object id = json.get("id");
            if (id instanceof String text && !text.isBlank()) {
                return text;
            }
        } catch (Exception e) {
            log.debug("从非流式响应提取 id 失败: {}", e.getMessage());
        }
        return null;
    }

    private Map<String, Object> extractUsageMap(ChatCompletionResponse completion) {
        if (completion == null || completion.usage() == null) {
            return null;
        }
        try {
            return objectMapper.convertValue(completion.usage(), new TypeReference<>() {
            });
        } catch (Exception e) {
            log.debug("从非流式响应提取 usage 失败: {}", e.getMessage());
            return null;
        }
    }

    private void recordLlmCallCostOnce(String llmTraceId,
                                       List<Map<String, Object>> attempts,
                                       TokenUsage tokenUsage,
                                       Integer cachedTokens,
                                       Double actualCost,
                                       String requestId,
                                       String errorMessage,
                                       Throwable failure,
                                       long durationMs) {
        AgentRunLlmCallCostRecorder recorder = llmCallCostRecorder;
        if (recorder == null) {
            return;
        }
        if (attempts == null || attempts.isEmpty()) {
            return;
        }
        try {
            boolean timedOut = OpenRouterProviderRoutedChatModel.isLlmCallTimeout(failure, attempts);
            boolean providerFailed = failure != null
                    && !(failure instanceof RunBudgetException)
                    && !ModelSendBlocks.isBlocked(failure)
                    && !timedOut;
            boolean callSucceeded = failure == null && (errorMessage == null || errorMessage.isBlank());
            List<String> recordedAttemptErrors = callSucceeded
                    ? List.of()
                    : OpenRouterProviderRoutedChatModel.attemptErrorTexts(attempts);
            recorder.record(AgentRunLlmCallCostRecordRequest.builder()
                    .runId(AgentContext.getRunId())
                    .traceId(llmTraceId)
                    .requestId(requestId == null || requestId.isBlank() ? null : requestId)
                    .endpointName(endpointName)
                    .modelName(modelName)
                    .phase(AgentContext.getPhase())
                    .todoId(AgentContext.getTodoId())
                    .inputTokens(tokenUsage == null || tokenUsage.inputTokenCount() == null
                            ? null : tokenUsage.inputTokenCount().longValue())
                    .outputTokens(tokenUsage == null || tokenUsage.outputTokenCount() == null
                            ? null : tokenUsage.outputTokenCount().longValue())
                    .cachedTokens(cachedTokens == null ? null : cachedTokens.longValue())
                    .providerActualCost(actualCost == null ? null : new BigDecimal(actualCost.toString()))
                    .calledAt(OffsetDateTime.now())
                    .attemptCount(attempts.size())
                    .errorMessage(errorMessage)
                    .durationMs(durationMs)
                    .error(failure)
                    .attemptErrors(recordedAttemptErrors)
                    .providerFailed(providerFailed)
                    .build());
        } catch (RuntimeException e) {
            log.warn("LLM call cost record failed (ignored): {}", e.getMessage());
        }
    }
}
