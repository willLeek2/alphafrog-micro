package world.willfrog.agent.platform.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.TokenUsage;
import lombok.RequiredArgsConstructor;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import world.willfrog.agent.platform.config.AgentLlmProperties;
import world.willfrog.agent.platform.config.StageLlmConfig;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.agent.platform.finance.FinanceMethodResolverClient;
import world.willfrog.agent.platform.input.PromptMessage;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlocked;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlockedException;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlocks;
import world.willfrog.alphafrogmicro.common.racing.prompt.PromptBodyType;
import world.willfrog.alphafrogmicro.common.racing.prompt.PromptTemplateRenderer;
import world.willfrog.alphafrogmicro.common.racing.prompt.PromptText;
import world.willfrog.alphafrogmicro.common.racing.prompt.PromptVersionBody;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 通过专用模型为金融方法目录生成选择结果。
 * <p>系统正文采用原根集合版本，并加入调用方提供的精简目录。
 * 请求及响应经过字节数、候选数和单个JSON结构检查；逐项语义校验由工具层完成。</p>
 * <p>调用前保存阶段、输出结构、推理配置及追踪字段，结束时恢复线程上下文。
 * 工具层在进入本服务前核对工具调用编号。</p>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class FinanceMethodResolverModelService implements FinanceMethodResolverClient {

    public static final String STAGE = "finance_method_resolver";
    static final int DEFAULT_MAX_TOKENS = 2048;
    private static final String CATALOG_PLACEHOLDER = "{{RESOLVER_CATALOG}}";

    private final ObjectMapper objectMapper;
    private final AgentAiServiceFactory aiServiceFactory;
    private final FinanceMethodResolverModelResolver resolverModelResolver;
    private final AgentPromptService promptService;
    private final AgentRunObservabilityService observabilityService;

    // 运行轨迹长期留存写入服务：Spring 字段注入（保留原构造签名）；测试可直接用 setter 注入替身。
    @Autowired(required = false)
    @Setter
    private AgentRunTraceDetailWriter traceDetailWriter;

    // 模型调用成本记录：可空注入，测试未设置时跳过写入。
    @Autowired(required = false)
    @Setter
    private AgentRunLlmCallCostRecorder llmCallCostRecorder;

    /** Finance 补记缺少 RAW_HTTP 时的降级次数（仅用于日志与单元测试观察，不伪造原始请求响应）。 */
    private final AtomicLong rawHttpDegradedCount = new AtomicLong();

    @Override
    public ResolverResult resolve(String query, String context, String catalogFragment) {
        String safeQuery = nvl(query);
        if (safeQuery.isBlank()) {
            return new TechnicalError(ErrorKind.CALL_FAILED, "query must not be blank");
        }
        String safeContext = nvl(context);
        String safeCatalog = nvl(catalogFragment);

        // 路由与边界读同一份 effective config（local 显式节优先，否则静态；见 resolver 的 javadoc），
        // 每次调用只取一次快照，避免同一次调用内路由和边界取到不同来源。
        AgentLlmProperties.FinanceMethodResolver bounds = resolverModelResolver.effectiveResolverConfig();
        int requestMaxBytes = positiveOr(bounds == null ? null : bounds.getRequestMaxBytes(), 8192);
        int responseMaxBytes = positiveOr(bounds == null ? null : bounds.getResponseMaxBytes(), 16384);
        int maxCandidates = positiveOr(bounds == null ? null : bounds.getMaxCandidates(), 8);

        String budgetError = checkCatalogBudget(safeCatalog, bounds);
        if (budgetError != null) {
            return new TechnicalError(ErrorKind.CATALOG_BUDGET_EXCEEDED, budgetError);
        }

        // 请求序列化失败必须技术失败，不能静默丢 query/context 继续。
        String userPayload;
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("query", safeQuery);
            payload.put("context", safeContext);
            userPayload = objectMapper.writeValueAsString(payload);
        } catch (Exception e) {
            return new TechnicalError(ErrorKind.CALL_FAILED,
                    "failed to serialize resolver request payload: " + nvl(e.getMessage()));
        }

        SelectionAndModel selected = selectModel(bounds);
        if (selected == null) {
            return new TechnicalError(ErrorKind.NO_ROUTE,
                    "no finance_method_resolver stage config and no enabled default route");
        }

        // 实际模板只解析一次：同一文本既用于摘要也用于最终 prompt，避免热加载竞态导致两者不一致。
        // 模板必须 fail-closed 地恰含 1 个 {{RESOLVER_CATALOG}}：0 个会静默不注入目录，多个会重复注入。
        PromptVersionBody version = promptService.financeMethodResolverSystemPromptVersion();
        String template = version.body();
        int placeholderCount = countOccurrences(template, CATALOG_PLACEHOLDER);
        if (version.type() != PromptBodyType.TEMPLATE || placeholderCount != 1) {
            throw new ModelSendBlockedException(ModelSendBlocked.PROMPT_VARIABLE_INVALID, "RESOLVER_CATALOG");
        }
        // 裸 hex 不带 "sha256:" 前缀：落库列 resolver_prompt_version 是 VARCHAR(64)，
        // 带前缀共 71 字符必然溢出（261005 泳道实测 value too long）；同表 resolution_content_digest 同为裸 hex。
        String resolverPromptVersion = sha256Hex(template.getBytes(StandardCharsets.UTF_8));
        PromptText systemPrompt = PromptTemplateRenderer.render(version, "financeMethodResolverSystemPrompt",
                Map.of("RESOLVER_CATALOG", safeCatalog));

        // 请求字节上限钉实际送给 ChatModel 的两个 message content（render 后 systemPrompt + 序列化 user JSON）
        // 的 UTF-8 bytes 总和：catalog 有独立预算，但 local template 本身也可能异常巨大。只报 size/cap，不回显内容。
        int requestBytes = systemPrompt.text().getBytes(StandardCharsets.UTF_8).length
                + userPayload.getBytes(StandardCharsets.UTF_8).length;
        if (requestBytes > requestMaxBytes) {
            return new TechnicalError(ErrorKind.REQUEST_TOO_LARGE,
                    "resolver request message bytes " + requestBytes + " exceed configured limit " + requestMaxBytes);
        }

        String previousPhase = AgentContext.getPhase();
        String previousStage = AgentContext.getStage();
        AgentContext.StructuredOutputSpec previousSpec = AgentContext.getStructuredOutputSpec();
        String previousReasoning = AgentContext.getReasoningEffort();
        String previousProviderTraceId = AgentContext.peekProviderLlmTraceId();
        Map<String, Object> previousRequestMeta = copyMeta(AgentContext.peekLlmCallRequestMeta());
        String previousLastRecordedTraceId = AgentContext.peekLastRecordedLlmTraceId();
        String previousLastRecordedCostTraceId = AgentContext.peekLastRecordedCostTraceId();

        long startedAtMillis = System.currentTimeMillis();
        ChatResponse lastResponse = null;
        ErrorKind lastKind = ErrorKind.CALL_FAILED;
        String lastError = "";
        Throwable lastFailure = null;

        try {
            AgentContext.setPhase(STAGE);
            AgentContext.setStage(STAGE);
            AgentContext.setStructuredOutputSpec(buildOutputSchema());
            // provider-routed ChatModel 直接读 AgentContext.reasoningEffort 写 reasoning 配置；
            // 轻量 resolver 必须显式清除，不能沿用外层执行模型的推理模式。
            AgentContext.clearReasoningEffort();
            AgentContext.clearLastRecordedLlmTraceId();
            AgentContext.clearLastRecordedCostTraceId();
            // observability 记录会 consumeProviderLlmTraceId()；进入时清空外层值，
            // 避免 resolver 未写新 trace 时错记/重复归属外层 trace（finally 会逐字恢复）。
            AgentContext.setProviderLlmTraceId(null);
            AgentContext.setLlmCallRequestMeta(buildRequestMeta(selected, safeQuery));

            List<PromptMessage> messagesWithSources = List.of(PromptMessage.system(systemPrompt),
                    PromptMessage.runtimeData(new UserMessage(userPayload)));
            List<ChatMessage> messages = messagesWithSources.stream().map(PromptMessage::message).toList();
            int maxAttempts = resolveMaxAttempts(bounds);

            for (int attempt = 1; attempt <= maxAttempts; attempt++) {
                try {
                    // 每次调用模型前清空标记，避免外层/上一次调用残留；成功后立即消费，判断 provider 入口是否已写长期明细。
                    ModelCallTraceHooks.clearProviderTraceWritten();
                    lastResponse = selected.model().chat(messages);
                    boolean providerLongTermWritten = ModelCallTraceHooks.consumeProviderTraceWritten();
                    String text = lastResponse.aiMessage() == null ? "" : nvl(lastResponse.aiMessage().text());
                    String rejection = checkResponse(text, responseMaxBytes, maxCandidates);
                    if (rejection == null) {
                        long durationMs = System.currentTimeMillis() - startedAtMillis;
                        recordObservability(selected, durationMs, startedAtMillis, safeQuery,
                                null, null, lastResponse.tokenUsage(), text,
                                systemPrompt, userPayload, thinkingOf(lastResponse), providerLongTermWritten);
                        return new Ok(text, selected.route(), resolverPromptVersion);
                    }
                    lastKind = ErrorKind.BAD_JSON;
                    lastError = rejection;
                    lastFailure = null;
                    log.warn("Finance method resolver attempt {}/{} rejected response: {}", attempt, maxAttempts, rejection);
                } catch (Exception e) {
                    ModelSendBlocks.rethrowIfBlocked(e);
                    ModelCallTraceHooks.clearProviderTraceWritten();
                    lastKind = isTimeout(e) ? ErrorKind.TIMEOUT : ErrorKind.CALL_FAILED;
                    lastError = nvl(e.getMessage());
                    lastFailure = e;
                    log.warn("Finance method resolver attempt {}/{} failed: {}", attempt, maxAttempts, e.getMessage());
                }
            }

            long durationMs = System.currentTimeMillis() - startedAtMillis;
            recordObservability(selected, durationMs, startedAtMillis, safeQuery,
                    lastError.isBlank() ? "RESOLVER_ATTEMPTS_EXHAUSTED" : lastError,
                    lastFailure,
                    lastResponse == null ? null : lastResponse.tokenUsage(),
                    lastResponse == null ? null
                            : (lastResponse.aiMessage() == null ? null : lastResponse.aiMessage().text()),
                    systemPrompt, userPayload, thinkingOf(lastResponse), false);
            return new TechnicalError(lastKind, lastError);
        } catch (Exception e) {
            ModelSendBlocks.rethrowIfBlocked(e);
            long durationMs = System.currentTimeMillis() - startedAtMillis;
            log.warn("Finance method resolver failed: {}", e.getMessage());
            recordObservability(selected, durationMs, startedAtMillis, safeQuery, nvl(e.getMessage()), e, null, null,
                    systemPrompt, userPayload, null, false);
            return new TechnicalError(isTimeout(e) ? ErrorKind.TIMEOUT : ErrorKind.CALL_FAILED, nvl(e.getMessage()));
        } finally {
            ModelCallTraceHooks.clearProviderTraceWritten();
            restoreContext(previousPhase, previousStage, previousSpec, previousReasoning,
                    previousProviderTraceId, previousRequestMeta, previousLastRecordedTraceId,
                    previousLastRecordedCostTraceId);
        }
    }

    /**
     * 响应侧 fail-closed 预检：字节上限、严格单一 JSON、候选数上限。
     * 通过返回 null；否则返回拒绝原因（不静默截断、不做逐项语义校验）。
     */
    private String checkResponse(String text, int responseMaxBytes, int maxCandidates) {
        if (text.isBlank()) {
            return "resolver response is blank";
        }
        int responseBytes = text.getBytes(StandardCharsets.UTF_8).length;
        if (responseBytes > responseMaxBytes) {
            return "resolver response UTF-8 bytes " + responseBytes + " exceed configured limit " + responseMaxBytes;
        }
        JsonNode root = parseStrictJson(text);
        if (root == null || !root.isObject()) {
            return "resolver response is not a strict single JSON object";
        }
        JsonNode candidates = root.get("candidates");
        if (candidates != null && candidates.isArray() && candidates.size() > maxCandidates) {
            return "resolver candidate count " + candidates.size() + " exceeds configured limit " + maxCandidates;
        }
        return null;
    }

    /**
     * 严格单一 JSON：拒绝 fence、前后缀说明文字与 trailing garbage
     * （FAIL_ON_TRAILING_TOKENS 等价严格预检）。解析失败返回 null。
     */
    private JsonNode parseStrictJson(String text) {
        try {
            return objectMapper.reader()
                    .with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(text);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 按 frozen 顺序尝试候选路由：dedicated stage 优先，其次 server default route；
     * 前一个候选构建失败继续尝试下一个，全部不可用才返回 null（NO_ROUTE）。严禁继承 execution 大模型。
     * default route 腿读取与本次调用边界相同的 effective config。
     */
    private SelectionAndModel selectModel(AgentLlmProperties.FinanceMethodResolver effectiveConfig) {
        for (FinanceMethodResolverModelResolver.ResolvedStageModel candidate
                : resolverModelResolver.resolveCandidates(effectiveConfig)) {
            StageLlmConfig cfg = candidate.config();
            try {
                AgentLlmResolver.ResolvedLlm resolved = aiServiceFactory.resolveLlm(
                        cfg.getEndpointName(), cfg.getModelName());
                List<String> providerOrder = cfg.getProviderOrder() == null ? List.of() : cfg.getProviderOrder();
                int maxTokens = cfg.getMaxTokens() != null && cfg.getMaxTokens() > 0
                        ? cfg.getMaxTokens()
                        : DEFAULT_MAX_TOKENS;
                ChatModel model = aiServiceFactory.buildChatModelWithProviderOrderAndTemperature(
                        resolved, providerOrder, 0.0D, maxTokens);
                RouteInfo route = new RouteInfo(
                        resolveProviderType(resolved),
                        resolveEffectiveEndpoint(resolved),
                        resolved.modelName());
                return new SelectionAndModel(cfg, candidate.source(), model, route, resolved.endpointName());
            } catch (Exception e) {
                ModelSendBlocks.rethrowIfBlocked(e);
                log.warn("Init finance method resolver from {} failed: endpoint={}, model={}, err={}",
                        candidate.source(), cfg.getEndpointName(), cfg.getModelName(), e.getMessage());
            }
        }
        return null;
    }

    /**
     * RouteInfo.provider 语义钉死为 HTTP 平台类型（不猜 providerOrder[0]，不回填 stage 别名，
     * 也不是 OpenRouter retry 后的实际 winning provider）。
     */
    private String resolveProviderType(AgentLlmResolver.ResolvedLlm resolved) {
        String baseUrl = resolved.baseUrl() == null ? "" : resolved.baseUrl().toLowerCase();
        if (isDashScope(resolved) || baseUrl.contains("dashscope")) {
            return "dashscope";
        }
        if (OpenRouterProviderRoutedChatModel.isOpenRouter(resolved.baseUrl(), resolved.endpointName())) {
            return "openrouter";
        }
        return "openai-compatible";
    }

    /**
     * RouteInfo.endpoint = 解析后的真实 baseUrl；仅 DashScope 允许按 region 推导缺省端点，
     * 其他端点 blank baseUrl 一律 fail closed（抛错由候选循环捕获后继续/降级），不得回填假地址。
     */
    private String resolveEffectiveEndpoint(AgentLlmResolver.ResolvedLlm resolved) {
        if (resolved.baseUrl() != null && !resolved.baseUrl().isBlank()) {
            return resolved.baseUrl();
        }
        if (!isDashScope(resolved)) {
            throw new IllegalStateException(
                    "resolved endpoint has blank baseUrl and is not dashscope: " + resolved.endpointName());
        }
        String region = resolved.region() == null ? "" : resolved.region().trim().toLowerCase();
        return switch (region) {
            case "us" -> "https://dashscope-us.aliyuncs.com/compatible-mode/v1";
            case "cn" -> "https://dashscope.aliyuncs.com/compatible-mode/v1";
            case "singapore" -> "https://dashscope-intl.aliyuncs.com/compatible-mode/v1";
            default -> "https://dashscope-intl.aliyuncs.com/compatible-mode/v1";
        };
    }

    private boolean isDashScope(AgentLlmResolver.ResolvedLlm resolved) {
        String endpointName = resolved.endpointName() == null ? "" : resolved.endpointName().trim();
        return endpointName.equalsIgnoreCase("dashscope");
    }

    private String checkCatalogBudget(String catalog, AgentLlmProperties.FinanceMethodResolver config) {
        int maxBytes = positiveOr(config == null ? null : config.getCatalogPromptMaxBytes(), 8192);
        int maxTokens = positiveOr(config == null ? null : config.getCatalogPromptMaxTokens(), 2048);
        byte[] bytes = catalog.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > maxBytes) {
            return "catalog UTF-8 bytes " + bytes.length + " exceed configured limit " + maxBytes;
        }
        // conservative byte-per-token estimate: do not assume all languages are 4 bytes/token
        if (bytes.length > maxTokens * 2L) {
            return "catalog UTF-8 bytes " + bytes.length + " exceed conservative token estimate for limit " + maxTokens;
        }
        return null;
    }

    private int resolveMaxAttempts(AgentLlmProperties.FinanceMethodResolver config) {
        if (config != null && config.getDefaultRoute() != null && config.getDefaultRoute().getMaxAttempts() != null) {
            return Math.max(1, config.getDefaultRoute().getMaxAttempts());
        }
        return 2;
    }

    private AgentContext.StructuredOutputSpec buildOutputSchema() {
        Map<String, Object> candidateSchema = new LinkedHashMap<>();
        candidateSchema.put("type", "object");
        Map<String, Object> candidateProps = new LinkedHashMap<>();
        candidateProps.put("methodId", Map.of("type", "string"));
        candidateProps.put("version", Map.of("type", "string"));
        candidateProps.put("specDigest", Map.of("type", "string"));
        candidateProps.put("matchReason", Map.of("type", "string"));
        candidateProps.put("unresolvedTerms", Map.of("type", "array", "items", Map.of("type", "string")));
        candidateProps.put("clarificationQuestions", Map.of("type", "array", "items", Map.of("type", "string")));
        candidateSchema.put("properties", candidateProps);
        candidateSchema.put("required", List.of("methodId", "version", "specDigest", "matchReason"));
        candidateSchema.put("additionalProperties", false);

        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("status", Map.of("type", "string",
                "enum", List.of("MATCHED", "AMBIGUOUS", "NEEDS_CLARIFICATION", "NO_ADVICE")));
        properties.put("candidates", Map.of("type", "array", "items", candidateSchema));
        schema.put("properties", properties);
        schema.put("required", List.of("status", "candidates"));
        schema.put("additionalProperties", false);

        return new AgentContext.StructuredOutputSpec(
                "finance_method_resolver_output", false, schema, false, true, List.of());
    }

    private void recordObservability(SelectionAndModel selected,
                                     long durationMs,
                                     long startedAtMillis,
                                     String query,
                                     String errorMessage,
                                     Throwable error,
                                     TokenUsage tokenUsage,
                                     String responseText,
                                     PromptText systemPrompt,
                                     String userPayload,
                                     String thinkingContent,
                                     boolean providerLongTermWritten) {
        // 响应完成时间：用于长期留存的 occurred_at，不包含后续观测补记耗时。
        OffsetDateTime occurredAt = OffsetDateTime.now();
        String costTraceId = null;
        try {
            String runId = AgentContext.getRunId();
            if (runId == null || runId.isBlank()) {
                if (errorMessage == null && traceDetailWriter != null) {
                    log.warn("运行轨迹长期留存跳过 Finance 模型调用写入（runId 为空）: stage={}", STAGE);
                }
                return;
            }
            Map<String, Object> meta = buildRequestMeta(selected, query);
            meta.put("resolver_duration_ms", durationMs);
            String providerTraceId = AgentContext.getAndClearLastRecordedLlmTraceId();
            if (providerTraceId != null) {
                observabilityService.enrichLlmTrace(runId, providerTraceId, errorMessage, responseText, meta);
                costTraceId = providerTraceId;
                return;
            }
            Map<String, Object> requestSnapshot = new LinkedHashMap<>(meta);
            requestSnapshot.put("stage", STAGE);
            String traceId = observabilityService.recordLlmCall(
                    runId,
                    STAGE,
                    tokenUsage,
                    durationMs,
                    startedAtMillis,
                    startedAtMillis + durationMs,
                    selected.route().endpoint(),
                    selected.route().model(),
                    errorMessage,
                    requestSnapshot,
                    responseText);
            costTraceId = traceId;
            // 仅成功补记分支写长期明细：providerTraceId 非空走 enrich；provider 入口已写时用标记跳过，避免重复。
            if (errorMessage == null && !providerLongTermWritten) {
                writeFallbackModelCallTrace(runId, traceId, occurredAt, systemPrompt, userPayload,
                        responseText, thinkingContent);
            }
        } catch (Exception e) {
            log.warn("Finance method resolver observability failed: {}", e.getMessage());
        } finally {
            recordFallbackCostIfNeeded(selected, tokenUsage, errorMessage, error, durationMs, costTraceId);
        }
    }

    /**
     * Finance 补记分支的成功调用写入长期明细。
     *
     * <p>补记时拿不到真实 HTTP 请求与响应，{@code RAW_HTTP} 传 null（不伪造）并记录降级日志与计数；
     * traceId 使用 {@code recordLlmCall} 返回的 traceId；任何异常都不影响原返回结果。</p>
     */
    private void writeFallbackModelCallTrace(String runId,
                                             String traceId,
                                             OffsetDateTime occurredAt,
                                             PromptText systemPrompt,
                                             String userPayload,
                                             String responseText,
                                             String thinkingContent) {
        AgentRunTraceDetailWriter writer = traceDetailWriter;
        if (writer == null) {
            return;
        }
        if (traceId == null || traceId.isBlank()) {
            log.warn("运行轨迹长期留存跳过 Finance 补记写入（traceId 为空）: runId={}", runId);
            return;
        }
        try {
            long degraded = rawHttpDegradedCount.incrementAndGet();
            log.warn("Finance 方法解析补记缺少原始请求响应，RAW_HTTP 降级为缺失: runId={} traceId={} degradedCount={}",
                    runId, traceId, degraded);
            String promptContent = buildResolverPromptContent(systemPrompt, userPayload);
            String reasoning = thinkingContent != null && thinkingContent.isBlank() ? null : thinkingContent;
            writer.writeModelCall(runId, traceId, occurredAt, promptContent, reasoning,
                    responseText, null);
        } catch (Throwable t) {
            log.warn("运行轨迹长期留存 Finance 补记写入异常（已忽略）: runId={} traceId={} error={}",
                    runId, traceId, t.getClass().getSimpleName());
        }
    }

    /**
     * 构造补记分支可得的完整输入消息 JSON（system 渲染后的提示词 + user 请求负载）。
     */
    private String buildResolverPromptContent(PromptText systemPrompt, String userPayload) {
        try {
            List<Map<String, Object>> promptMessages = new ArrayList<>();
            if (systemPrompt != null) {
                Map<String, Object> systemMessage = new LinkedHashMap<>();
                systemMessage.put("role", "system");
                systemMessage.put("content", systemPrompt.text());
                promptMessages.add(systemMessage);
            }
            Map<String, Object> userMessage = new LinkedHashMap<>();
            userMessage.put("role", "user");
            userMessage.put("content", userPayload == null ? "" : userPayload);
            promptMessages.add(userMessage);
            Map<String, Object> root = new LinkedHashMap<>();
            root.put("messages", promptMessages);
            return objectMapper.writeValueAsString(root);
        } catch (Exception e) {
            log.warn("Finance 方法解析补记提示词序列化失败，本次留存的 PROMPT 缺失: {}", e.getClass().getSimpleName());
            return null;
        }
    }

    private String thinkingOf(ChatResponse response) {
        if (response == null || response.aiMessage() == null) {
            return null;
        }
        return response.aiMessage().thinking();
    }

    long rawHttpDegradedCount() {
        return rawHttpDegradedCount.get();
    }

    private Map<String, Object> buildRequestMeta(SelectionAndModel selected, String query) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("stage", STAGE);
        meta.put("resolver_model_source", selected.source().name().toLowerCase());
        meta.put("resolver_model", selected.route().model());
        meta.put("resolver_endpoint", selected.route().endpoint());
        meta.put("resolver_provider", selected.route().provider());
        meta.put("query_preview", truncate(query, 200));
        return meta;
    }

    private void restoreContext(String previousPhase, String previousStage,
                                AgentContext.StructuredOutputSpec previousSpec, String previousReasoning,
                                String previousProviderTraceId, Map<String, Object> previousRequestMeta,
                                String previousLastRecordedTraceId,
                                String previousLastRecordedCostTraceId) {
        if (previousPhase == null || previousPhase.isBlank()) {
            AgentContext.clearPhase();
        } else {
            AgentContext.setPhase(previousPhase);
        }
        if (previousStage == null || previousStage.isBlank()) {
            AgentContext.clearStage();
        } else {
            AgentContext.setStage(previousStage);
        }
        if (previousSpec == null) {
            AgentContext.clearStructuredOutputSpec();
        } else {
            AgentContext.setStructuredOutputSpec(previousSpec);
        }
        if (previousReasoning == null || previousReasoning.isBlank()) {
            AgentContext.clearReasoningEffort();
        } else {
            AgentContext.setReasoningEffort(previousReasoning);
        }
        // setters 对 null/空白执行 remove，天然恢复"外层未设置"状态
        AgentContext.setProviderLlmTraceId(previousProviderTraceId);
        AgentContext.setLlmCallRequestMeta(previousRequestMeta);
        AgentContext.setLastRecordedLlmTraceId(previousLastRecordedTraceId);
        AgentContext.setLastRecordedCostTraceId(previousLastRecordedCostTraceId);
    }

    private boolean isTimeout(Throwable error) {
        return OpenRouterProviderRoutedChatModel.isLlmCallTimeout(error, List.of());
    }

    private void recordFallbackCostIfNeeded(SelectionAndModel selected,
                                            TokenUsage tokenUsage,
                                            String errorMessage,
                                            Throwable error,
                                            long durationMs,
                                            String traceId) {
        AgentRunLlmCallCostRecorder recorder = llmCallCostRecorder;
        if (recorder == null) {
            return;
        }
        // OpenRouter / DashScope 在 HTTP 前失败时自身跳过写入；Finance 再补记会把预算拒绝写成 PROVIDER_ERROR。
        if (selected.model() instanceof OpenRouterProviderRoutedChatModel
                || selected.model() instanceof DashScopeChatModel) {
            return;
        }
        String alreadyRecorded = AgentContext.peekLastRecordedCostTraceId();
        if (alreadyRecorded != null && !alreadyRecorded.isBlank()) {
            return;
        }
        String costTraceId = traceId;
        if (costTraceId == null || costTraceId.isBlank()) {
            costTraceId = UUID.randomUUID().toString().replace("-", "");
        }
        boolean timedOut = isTimeout(error)
                || OpenRouterProviderRoutedChatModel.containsTimeoutHint(errorMessage);
        boolean modelCallFailed = error != null
                || (errorMessage != null && !errorMessage.isBlank());
        try {
            recorder.record(AgentRunLlmCallCostRecordRequest.builder()
                    .runId(AgentContext.getRunId())
                    .traceId(costTraceId)
                    .endpointName(selected.endpointName())
                    .modelName(selected.route().model())
                    .phase(STAGE)
                    .todoId(AgentContext.getTodoId())
                    .inputTokens(tokenUsage == null || tokenUsage.inputTokenCount() == null
                            ? null : tokenUsage.inputTokenCount().longValue())
                    .outputTokens(tokenUsage == null || tokenUsage.outputTokenCount() == null
                            ? null : tokenUsage.outputTokenCount().longValue())
                    .calledAt(OffsetDateTime.now())
                    .attemptCount(1)
                    .errorMessage(modelCallFailed ? errorMessage : null)
                    .durationMs(durationMs)
                    .error(error)
                    .providerFailed(modelCallFailed && !timedOut)
                    .build());
        } catch (RuntimeException e) {
            log.warn("Finance method resolver cost record failed (ignored): {}", e.getMessage());
        }
    }

    private Map<String, Object> copyMeta(Map<String, Object> meta) {
        return meta == null ? null : new LinkedHashMap<>(meta);
    }

    private int countOccurrences(String text, String token) {
        int count = 0;
        int index = 0;
        while ((index = text.indexOf(token, index)) >= 0) {
            count++;
            index += token.length();
        }
        return count;
    }

    private int positiveOr(Integer value, int fallback) {
        return value != null && value > 0 ? value : fallback;
    }

    private String sha256Hex(byte[] bytes) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return java.util.HexFormat.of().formatHex(digest.digest(bytes));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private String nvl(String value) {
        return value == null ? "" : value;
    }

    private String truncate(String value, int maxChars) {
        String text = nvl(value);
        if (text.length() <= maxChars) {
            return text;
        }
        return text.substring(0, maxChars);
    }

    private record SelectionAndModel(
            StageLlmConfig config,
            FinanceMethodResolverModelResolver.ModelSource source,
            ChatModel model,
            RouteInfo route,
            String endpointName) {
    }
}
