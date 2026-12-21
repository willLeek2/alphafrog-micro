package world.willfrog.agent.tools.rag;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.Tool;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import world.willfrog.alphafrogmicro.externalinfo.idl.ExternalInfoDubboService;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagReadDocumentRpcRequest;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagReadDocumentRpcResponse;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagSearchRequest;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagSearchResponse;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagSearchResultItem;
import world.willfrog.alphafrogmicro.externalinfo.idl.ResolveDocumentSourceRequest;
import world.willfrog.alphafrogmicro.externalinfo.idl.ResolveDocumentSourceResponse;
import world.willfrog.agent.platform.artifact.RunRawRefStore;
import world.willfrog.agent.platform.config.AgentLlmProperties;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.agent.platform.failure.ToolFailureCategory;
import world.willfrog.agent.platform.service.AgentLlmLocalConfigLoader;
import world.willfrog.agent.tools.sandboxjob.SandboxJobResponses;
import world.willfrog.agent.tools.docs.DocumentToolPromptPreparation;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlockedException;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlocks;
import world.willfrog.alphafrogmicro.common.racing.prompt.PromptText;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@Component
@Slf4j
public class RagTools {

    private static final int MAX_TOP_K = 10;
    private static final int RAG_SEARCH_VISIBLE_CHARS = 3000;
    private static final int RAG_SEARCH_SINGLE_PREVIEW_CHARS = 600;
    private static final int RAG_SEARCH_MAX_SNIPPETS_PER_DOC = 2;
    private static final int LOAD_DOCUMENT_PREVIEW_CHARS = 1600;
    private static final int LOAD_DOCUMENT_FULL_CONTENT_MAX_CHARS = 6000;
    /** 每次读原文远程请求的 limit（字符数），与前端网关默认值一致。 */
    private static final long READ_DOCUMENT_PAGE_LIMIT = 200_000;
    /** 纯对象路径翻页拼接正文的总量上限（字符数），达到即截断保护，避免超长文档撑爆上下文。 */
    private static final int LOAD_DOCUMENT_TOTAL_MAX_CHARS = 2_000_000;
    private static final Map<String, String> SOURCE_NAMES = Map.of(
            "announcement", "上市公司公告",
            "research_report", "券商研究报告"
    );

    @Autowired
    @Qualifier("externalInfoDubboService")
    private ExternalInfoDubboService externalInfoDubboService;

    private final ObjectMapper objectMapper;
    private final Optional<RunRawRefStore> runRawRefStore;
    private final Optional<AgentLlmLocalConfigLoader> localConfigLoader;
    @Autowired
    private DocumentToolPromptPreparation promptPreparation;

    public RagTools(ObjectMapper objectMapper) {
        this(objectMapper, Optional.empty(), Optional.empty());
    }

    @Autowired
    public RagTools(ObjectMapper objectMapper,
                    Optional<RunRawRefStore> runRawRefStore,
                    Optional<AgentLlmLocalConfigLoader> localConfigLoader) {
        this.objectMapper = objectMapper;
        this.runRawRefStore = runRawRefStore == null ? Optional.empty() : runRawRefStore;
        this.localConfigLoader = localConfigLoader == null ? Optional.empty() : localConfigLoader;
    }

    @Tool
    public String ragSearch(String queryText, String docType, String tsCode, String indName, int topK) {
        try {
            if (!AgentContext.isSmartRetrievalEnabled()) {
                return SandboxJobResponses.fail(objectMapper, "ragSearch", "CAPABILITY_DISABLED",
                        "smartRetrieval is disabled for this run", Map.of());
            }
            List<String> allowedDocTypes = AgentContext.getRetrievalSources();
            if (allowedDocTypes.isEmpty()) {
                return SandboxJobResponses.fail(objectMapper, "ragSearch", "CAPABILITY_DISABLED",
                        "本轮没有允许的知识库来源", Map.of());
            }
            if (externalInfoDubboService == null) {
                return SandboxJobResponses.fail(objectMapper, "ragSearch", "TOOL_ERROR",
                        "外部资讯服务调用组件不可用", Map.of());
            }
            String requestedDocType = nvl(docType).trim();
            List<String> effectiveDocTypes;
            if (!requestedDocType.isEmpty()) {
                if (!allowedDocTypes.contains(requestedDocType)) {
                    return SandboxJobResponses.fail(objectMapper, "ragSearch", "SOURCE_NOT_ALLOWED",
                            "当前任务未允许检索该知识库来源: " + requestedDocType,
                            Map.of("docType", requestedDocType), ToolFailureCategory.UNSUPPORTED);
                }
                effectiveDocTypes = List.of(requestedDocType);
            } else {
                effectiveDocTypes = allowedDocTypes;
            }
            int k = (topK <= 0 || topK > MAX_TOP_K) ? 5 : topK;
            RagSearchRequest req = RagSearchRequest.newBuilder()
                    .setQueryText(nvl(queryText))
                    .setDocType(requestedDocType)
                    .addAllDocTypes(effectiveDocTypes)
                    .setTsCode(nvl(tsCode))
                    .setIndName(nvl(indName))
                    .setTopK(k)
                    .build();
            RagSearchResponse resp = externalInfoDubboService.ragSearch(req);
            if (!resp.getErrorCode().isEmpty()) {
                // 服务端带错误码表示本次没有真正执行检索，按工具失败返回，
                // 不能把 total=0 当成没有相关资料；错误码与说明原样透传给上层。
                return SandboxJobResponses.fail(objectMapper, "ragSearch", resp.getErrorCode(),
                        nvl(resp.getErrorMessage()), Map.of());
            }

            List<Map<String, Object>> fullRefs = new ArrayList<>();
            List<Map<String, Object>> topRefs = new ArrayList<>();
            List<Map<String, Object>> omittedRefs = new ArrayList<>();
            Map<String, Integer> snippetsPerDoc = new HashMap<>();
            int totalEstimatedChars = 0;
            int visibleChars = 0;
            int seq = 1;
            int visibleBudget = ragVisibleChars();
            int previewChars = ragPreviewChars();
            int snippetsPerDocCap = ragSnippetCapPerDoc();
            for (RagSearchResultItem item : resp.getItemsList()) {
                String refId = "rag_ref_%03d".formatted(seq++);
                String chunkText = nvl(item.getChunkText());
                int chunkIndex = item.getChunkIndex();
                String sourceKey = sourceKey(item.getOssUrl(), chunkIndex);
                totalEstimatedChars += chunkText.length();

                Map<String, Object> full = buildRef(item, refId, sourceKey, chunkIndex, chunkText, chunkText);
                fullRefs.add(full);

                String docKey = firstNonBlank(item.getOssUrl(), item.getTitle(), item.getTsCode(), refId);
                int docCount = snippetsPerDoc.getOrDefault(docKey, 0);
                String preview = truncate(chunkText, previewChars);
                boolean docCapHit = docCount >= snippetsPerDocCap;
                boolean budgetHit = visibleChars > 0 && visibleChars + preview.length() > visibleBudget;
                if (docCapHit || budgetHit) {
                    omittedRefs.add(omittedRef(item, sourceKey, chunkIndex,
                            docCapHit ? "per_doc_snippet_cap_exceeded" : "answer_context_budget_exceeded"));
                    continue;
                }
                Map<String, Object> top = buildRef(item, refId, sourceKey, chunkIndex, preview, null);
                topRefs.add(top);
                snippetsPerDoc.put(docKey, docCount + 1);
                visibleChars += preview.length();
            }

            boolean needsRawRef = totalEstimatedChars > visibleChars || !omittedRefs.isEmpty();
            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("hit_count", resp.getTotal());
            summary.put("visible_count", topRefs.size());
            summary.put("omitted_count", Math.max(0, resp.getItemsCount() - topRefs.size()));
            summary.put("total_estimated_chars", totalEstimatedChars);
            summary.put("visible_chars", visibleChars);
            summary.put("budget_hit", needsRawRef);
            summary.put("retrieval_mode", "dense_only");

            Map<String, Object> data = new LinkedHashMap<>();
            data.put("query", nvl(queryText));
            data.put("doc_type", requestedDocType);
            data.put("doc_types", effectiveDocTypes);
            data.put("summary", summary);
            data.put("top_refs", topRefs);
            data.put("omitted_refs", omittedRefs);
            if (needsRawRef) {
                data.put("needs_raw_ref", true);
                data.put("raw_refs", fullRefs);
                attachRawRef(data, "ragSearch");
            }

            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("ok", true);
            payload.put("tool", "ragSearch");
            payload.put("data", data);
            return DocumentToolPromptPreparation.envelope(objectMapper, payload, List.of()).text();
        } catch (ModelSendBlockedException blocked) {
            throw blocked;
        } catch (Exception e) {
            // 结果信封要求正文与指令来源一起编码，远程检索也在同一 try 内；
            // 阻止原因被包装时先按原因链识别，不能改写成普通工具失败。
            ModelSendBlocks.rethrowIfBlocked(e);
            return SandboxJobResponses.fail(objectMapper, "ragSearch", "TOOL_ERROR",
                    nvl(e.getMessage()), Map.of());
        }
    }

    @Tool
    public String loadDocument(String ossUrl) {
        try {
            if (!AgentContext.isSmartRetrievalEnabled()) {
                return SandboxJobResponses.fail(objectMapper, "loadDocument", "CAPABILITY_DISABLED",
                        "smartRetrieval is disabled for this run", Map.of());
            }
            List<String> allowedDocTypes = AgentContext.getRetrievalSources();
            if (allowedDocTypes.isEmpty()) {
                return SandboxJobResponses.fail(objectMapper, "loadDocument", "CAPABILITY_DISABLED",
                        "本轮没有允许的知识库来源", Map.of());
            }
            if (ossUrl == null || ossUrl.isBlank()) {
                return SandboxJobResponses.fail(objectMapper, "loadDocument", "INVALID_ARGUMENT",
                        "ossUrl is empty", Map.of());
            }
            if (ossUrl.startsWith("raw_ref_") || ossUrl.startsWith("raw-ref:")) {
                if (promptPreparation == null) {
                    throw DocumentToolPromptPreparation.missing("文档重定向建议缺少原根正文读取组件");
                }
                PromptText message = promptPreparation.policy("ragRawRefRedirectInstruction", Map.of());
                return DocumentToolPromptPreparation.failure(objectMapper, "loadDocument", "INVALID_ARGUMENT",
                        message, Map.of()).text();
            }
            if (externalInfoDubboService == null) {
                return SandboxJobResponses.fail(objectMapper, "loadDocument", "TOOL_ERROR",
                        "外部资讯服务调用组件不可用", Map.of());
            }
            // 读取原文前先确认文档归属的知识库来源，只允许读取本轮选中的来源。
            ResolveDocumentSourceResponse resolved = externalInfoDubboService.resolveDocumentSource(
                    ResolveDocumentSourceRequest.newBuilder().setOssUrl(ossUrl).build());
            String ownerDocType = resolved == null ? "" : nvl(resolved.getDocType()).trim();
            if (ownerDocType.isEmpty()) {
                return SandboxJobResponses.fail(objectMapper, "loadDocument", "SOURCE_NOT_ALLOWED",
                        "无法确认文档所属知识库来源", Map.of("oss_url", ossUrl), ToolFailureCategory.UNSUPPORTED);
            }
            if (!allowedDocTypes.contains(ownerDocType)) {
                return SandboxJobResponses.fail(objectMapper, "loadDocument", "SOURCE_NOT_ALLOWED",
                        "当前任务未允许读取该知识库来源: " + ownerDocType,
                        Map.of("doc_type", ownerDocType), ToolFailureCategory.UNSUPPORTED);
            }
            if (ossUrl.startsWith("http://") || ossUrl.startsWith("https://")) {
                // HTTP 网址：直接 GET 一次拉全文（原有行为保持不变）。
                var httpClient = java.net.http.HttpClient.newHttpClient();
                var request = java.net.http.HttpRequest.newBuilder()
                        .uri(java.net.URI.create(ossUrl))
                        .timeout(java.time.Duration.ofSeconds(30))
                        .GET()
                        .build();
                var response = httpClient.send(request, java.net.http.HttpResponse.BodyHandlers.ofString());

                if (response.statusCode() != 200) {
                    // 同一码按状态码区分事实：429 系是上游限流，其余非 200（5xx 等）按上游或系统故障；
                    // 原 code 仍写 HTTP_ERROR，message 说明状态。
                    return SandboxJobResponses.fail(objectMapper, "loadDocument", "HTTP_ERROR",
                            "Status " + response.statusCode(), Map.of(),
                            response.statusCode() == 429
                                    ? ToolFailureCategory.RATE_LIMITED_OR_CAPACITY
                                    : ToolFailureCategory.UPSTREAM_OR_SYSTEM);
                }
                return documentResult(ownerDocType, ossUrl, response.body(), Map.of());
            }
            // 纯对象路径：走读原文远程接口按页拉取全文，避免单次超大响应。
            long offset = 0;
            StringBuilder contentBuilder = new StringBuilder();
            long totalLength = 0;
            boolean contentTruncated = false;
            try {
                while (true) {
                    RagReadDocumentRpcResponse page = externalInfoDubboService.ragReadDocument(
                            RagReadDocumentRpcRequest.newBuilder()
                                    .setOssKey(ossUrl)
                                    .setOffset(offset)
                                    .setLimit(READ_DOCUMENT_PAGE_LIMIT)
                                    .build());
                    if (page.getHttpStatus() != 200) {
                        return readDocumentFailure(page);
                    }
                    contentBuilder.append(page.getContent());
                    totalLength = page.getTotalLength();
                    if (page.getNextOffset() < 0) {
                        break;
                    }
                    if (page.getNextOffset() <= offset) {
                        // 服务端给的下一页位置没有前进：继续翻页只会原地打转，工具线程会无限循环。
                        // 按上游或系统故障如实返回，不把读到的一半正文当成完整原文交给模型。
                        return SandboxJobResponses.fail(objectMapper, "loadDocument", "UPSTREAM_OR_SYSTEM",
                                "read document paging did not advance: nextOffset=" + page.getNextOffset()
                                        + " offset=" + offset,
                                Map.of(), ToolFailureCategory.UPSTREAM_OR_SYSTEM);
                    }
                    if (contentBuilder.length() >= LOAD_DOCUMENT_TOTAL_MAX_CHARS) {
                        // 拼接正文达到总量上限时截断保护，恰好截在上限并停止翻页。
                        contentBuilder.setLength(LOAD_DOCUMENT_TOTAL_MAX_CHARS);
                        contentTruncated = true;
                        break;
                    }
                    offset = page.getNextOffset();
                }
            } catch (Exception e) {
                // 读原文远程调用本身失败（Dubbo 超时、序列化异常等）与 INTERNAL 同属上游或系统故障，
                // 在这里按 UPSTREAM_OR_SYSTEM 返回，不能落入外层 catch 被写成 TOOL_ERROR；
                // 翻页段内不会产生阻止发送类异常，仍先按原因链识别以保住该语义。
                ModelSendBlocks.rethrowIfBlocked(e);
                return SandboxJobResponses.fail(objectMapper, "loadDocument", "UPSTREAM_OR_SYSTEM",
                        nvl(e.getMessage()), Map.of(), ToolFailureCategory.UPSTREAM_OR_SYSTEM);
            }
            return documentResult(ownerDocType, ossUrl, contentBuilder.toString(),
                    Map.of("content_truncated", contentTruncated, "total_length", totalLength));
        } catch (ModelSendBlockedException blocked) {
            throw blocked;
        } catch (Exception e) {
            // 重定向建议在 try 内读取提示词正文；读取失败或原因被包装时必须停止发送，
            // 不能改写成普通工具失败。
            ModelSendBlocks.rethrowIfBlocked(e);
            // 文档读取走网络取回正文，异常基本都是网络/IO 一类的上游或系统故障，显式归类。
            return SandboxJobResponses.fail(objectMapper, "loadDocument", "TOOL_ERROR",
                    nvl(e.getMessage()), Map.of(), ToolFailureCategory.UPSTREAM_OR_SYSTEM);
        }
    }

    /**
     * 读原文远程接口返回非 200 时按服务端错误码映射工具失败。
     *
     * <p>服务端错误码固定大写、成功时为空串：能明确归到「对象不存在 / 请求参数不合法」的
     * 按 TOOL_ERROR 返回；其余（INTERNAL、未知码、空码）按上游或系统故障返回并显式带类别。
     * 服务端错误码原样放进 details.error_code，便于上层与排查定位。</p>
     */
    private String readDocumentFailure(RagReadDocumentRpcResponse page) {
        String errorCode = nvl(page.getErrorCode());
        if ("DOCUMENT_NOT_FOUND".equals(errorCode) || "INVALID_REQUEST".equals(errorCode)) {
            return SandboxJobResponses.fail(objectMapper, "loadDocument", "TOOL_ERROR",
                    page.getError(), Map.of("error_code", errorCode));
        }
        return SandboxJobResponses.fail(objectMapper, "loadDocument", "UPSTREAM_OR_SYSTEM",
                page.getError(), Map.of("error_code", errorCode),
                ToolFailureCategory.UPSTREAM_OR_SYSTEM);
    }

    /**
     * 组装 loadDocument 读回正文后的成功响应。
     *
     * <p>data 的字段与顺序与既有 HTTP 直读分支完全一致；{@code extraData} 供纯对象路径
     * 追加 {@code content_truncated}（翻页拼接是否因总量上限截断，false 表示读全了）与
     * {@code total_length}（服务端返回的全文长度）。读回的正文照旧经过短文直出阈值判断，
     * 超过阈值时注册 rawRef 暂存原文、供模型分段重读。</p>
     */
    private String documentResult(String ownerDocType, String ossUrl, String body,
                                  Map<String, Object> extraData) {
        Map<String, Object> data = new LinkedHashMap<>();
        boolean truncated = body.length() > ragShortDocFullThreshold();
        data.put("oss_url", ossUrl);
        data.put("source_id", ownerDocType);
        data.put("source_name", sourceDisplayName(ownerDocType));
        data.put("section_path", null);
        data.put("content_length", body.length());
        data.put("preview_start", 0);
        data.put("preview", truncate(body, truncated ? loadDocumentPreviewChars() : body.length()));
        data.put("preview_length", ((String) data.get("preview")).length());
        data.put("truncated", truncated);
        // 额外字段（如读原文的 content_truncated / total_length）要先并进来，
        // 再登记 rawRef：rawRef 保存的是此刻 data 的快照，否则模型重读原文时看不到截断标记
        data.putAll(extraData);
        if (truncated) {
            data.put("needs_raw_ref", true);
            data.put("content", body);
            attachRawRef(data, "loadDocument");
        } else {
            data.put("content", body);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", true);
        result.put("tool", "loadDocument");
        result.put("data", data);
        return DocumentToolPromptPreparation.envelope(objectMapper, result, List.of()).text();
    }

    private String nvl(String s) { return s == null ? "" : s; }

    private String sourceDisplayName(String docType) {
        String key = nvl(docType).trim();
        if (key.isEmpty()) {
            return "知识库";
        }
        return SOURCE_NAMES.getOrDefault(key, key);
    }

    private void attachRawRef(Map<String, Object> data, String displayName) {
        String runId = AgentContext.getRunId();
        String userId = AgentContext.getUserId();
        if (runId == null || runId.isBlank()) {
            log.warn("Skip rawRef registration for {} because runId/store is unavailable: runId={}, storePresent={}",
                    displayName, runId, runRawRefStore.isPresent());
            data.put("raw_ref_unavailable_reason", "MISSING_RUN_ID");
            return;
        }
        if (runRawRefStore.isEmpty()) {
            log.warn("Skip rawRef registration for {} because runId/store is unavailable: runId={}, storePresent={}",
                    displayName, runId, false);
            data.put("raw_ref_unavailable_reason", "RAW_REF_STORE_UNAVAILABLE");
            return;
        }
        try {
            String rawContent = objectMapper.writeValueAsString(data);
            String rawRef = runRawRefStore.get().register(runId, nvl(userId), displayName,
                    rawContent, rawRefTtlSeconds());
            data.remove("needs_raw_ref");
            data.remove("raw_refs");
            data.remove("content");
            data.put("rawRef", rawRef);
            data.put("read_hints", readHints(rawRef));
        } catch (Exception e) {
            log.warn("Failed to register rawRef for {}", displayName, e);
            data.put("rawRef_error", "RAW_REF_REGISTER_FAILED");
        }
    }

    private List<Map<String, Object>> readHints(String rawRef) {
        int keywordMax = rereadKeywordMaxLimit();
        int rangeMin = rereadRangeMinLimitWithoutKeyword();
        int rangeMax = rereadRangeMaxLimit();
        int suggestedRangeLimit = Math.max(rangeMin, Math.min(rangeMax, 3000));

        Map<String, Object> keyword = new LinkedHashMap<>();
        keyword.put("mode", "keyword");
        keyword.put("tool", "rereadToolResult");
        keyword.put("rawRef", rawRef);
        keyword.put("required_args", List.of("keyword"));
        keyword.put("optional_args", List.of("offset", "limit"));
        keyword.put("constraints", Map.of(
                "keyword_required", true,
                "max_limit", keywordMax,
                "offset_semantics", "search start index in original content; pass nextOffset from previous call to continue",
                "returns", "hit windows with @offset headers; use offsets for keyword-less range reads"
        ));

        Map<String, Object> range = new LinkedHashMap<>();
        range.put("mode", "range");
        range.put("tool", "rereadToolResult");
        range.put("rawRef", rawRef);
        range.put("required_args", List.of("offset", "limit"));
        range.put("suggested_args", Map.of(
                "offset", 0,
                "limit", suggestedRangeLimit
        ));
        range.put("constraints", Map.of(
                "keyword_omitted", true,
                "min_limit_without_keyword", rangeMin,
                "max_limit", rangeMax
        ));
        return List.of(keyword, range);
    }

    private Map<String, Object> buildRef(RagSearchResultItem item,
                                         String refId,
                                         String sourceKey,
                                         int chunkIndex,
                                         String preview,
                                         String chunkText) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("ref_id", refId);
        row.put("source_key", sourceKey);
        row.put("score", item.getScore());
        row.put("doc_type", item.getDocType());
        row.put("source_id", nvl(item.getDocType()));
        row.put("source_name", sourceDisplayName(item.getDocType()));
        row.put("ts_code", item.getTsCode());
        row.put("ind_name", item.getIndName());
        row.put("title", item.getTitle());
        row.put("date", item.getDate());
        row.put("chunk_index", chunkIndex);
        row.put("chunk_span", Map.of("start", chunkIndex, "end", chunkIndex));
        row.put("chunk_indices", List.of(chunkIndex));
        row.put("section_path", null);
        row.put("page_range", null);
        row.put("preview", preview);
        row.put("oss_url", item.getOssUrl());
        if (chunkText != null) {
            row.put("chunk_text", chunkText);
        }
        return row;
    }

    private Map<String, Object> omittedRef(RagSearchResultItem item, String sourceKey, int chunkIndex, String reason) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("source_key", sourceKey);
        row.put("title", item.getTitle());
        row.put("source_id", nvl(item.getDocType()));
        row.put("source_name", sourceDisplayName(item.getDocType()));
        row.put("chunk_index", chunkIndex);
        row.put("reason", reason);
        return row;
    }

    private String sourceKey(String ossUrl, int chunkIndex) {
        String base = nvl(ossUrl);
        if (base.isBlank()) {
            return "chunk=" + chunkIndex;
        }
        return base + "#chunk=" + chunkIndex;
    }

    private String truncate(String text, int maxChars) {
        String safe = nvl(text);
        if (maxChars <= 0 || safe.length() <= maxChars) {
            return safe;
        }
        return safe.substring(0, maxChars);
    }

    private String firstNonBlank(String... values) {
        if (values == null) {
            return "";
        }
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return "";
    }

    private AgentLlmProperties.Tools toolsConfig() {
        return localConfigLoader.flatMap(AgentLlmLocalConfigLoader::current)
                .map(AgentLlmProperties::getTools)
                .orElseGet(AgentLlmProperties.Tools::new);
    }

    private int ragVisibleChars() {
        Integer value = toolsConfig().getRag().getVisibleChars();
        return value != null && value > 0 ? value : RAG_SEARCH_VISIBLE_CHARS;
    }

    private int ragPreviewChars() {
        Integer value = toolsConfig().getRag().getPreviewChars();
        return value != null && value > 0 ? value : RAG_SEARCH_SINGLE_PREVIEW_CHARS;
    }

    private int ragSnippetCapPerDoc() {
        Integer value = toolsConfig().getRag().getSnippetCapPerDoc();
        return value != null && value > 0 ? value : RAG_SEARCH_MAX_SNIPPETS_PER_DOC;
    }

    private int ragShortDocFullThreshold() {
        Integer value = toolsConfig().getRag().getShortDocFullThreshold();
        return value != null && value > 0 ? value : LOAD_DOCUMENT_FULL_CONTENT_MAX_CHARS;
    }

    private int loadDocumentPreviewChars() {
        return Math.max(1, Math.min(LOAD_DOCUMENT_PREVIEW_CHARS, ragVisibleChars()));
    }

    private long rawRefTtlSeconds() {
        AgentLlmProperties.ToolRawRef rawRef = toolsConfig().getRawRef();
        if (rawRef.getTtlSeconds() != null && rawRef.getTtlSeconds() > 0) {
            return rawRef.getTtlSeconds();
        }
        if (rawRef.getTtlHours() != null && rawRef.getTtlHours() > 0) {
            return rawRef.getTtlHours() * 3600L;
        }
        return 21600L;
    }

    private int rereadKeywordMaxLimit() {
        AgentLlmProperties.ToolReread reread = toolsConfig().getReread();
        if (reread.getKeywordCharLimit() != null && reread.getKeywordCharLimit() > 0) {
            return reread.getKeywordCharLimit();
        }
        if (reread.getMaxLimit() != null && reread.getMaxLimit() > 0) {
            return reread.getMaxLimit();
        }
        return 4000;
    }

    private int rereadRangeMaxLimit() {
        AgentLlmProperties.ToolReread reread = toolsConfig().getReread();
        if (reread.getRangeMaxLimit() != null && reread.getRangeMaxLimit() > 0) {
            return reread.getRangeMaxLimit();
        }
        if (reread.getMaxLimit() != null && reread.getMaxLimit() > 0) {
            return reread.getMaxLimit();
        }
        return 6000;
    }

    private int rereadRangeMinLimitWithoutKeyword() {
        Integer value = toolsConfig().getReread().getRangeMinLimitWithoutKeyword();
        return value != null && value > 0 ? value : 3000;
    }
}
