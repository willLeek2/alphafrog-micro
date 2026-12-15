package world.willfrog.agent.tools.rag;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.Tool;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import world.willfrog.alphafrogmicro.externalinfo.idl.ExternalInfoDubboService;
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
            Map<String, Object> data = new LinkedHashMap<>();
            String body = response.body();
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
