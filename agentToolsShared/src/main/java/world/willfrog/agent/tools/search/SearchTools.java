package world.willfrog.agent.tools.search;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.agent.platform.form.RootFormLock;
import world.willfrog.agent.platform.mapper.AgentRunMapper;
import world.willfrog.agent.platform.prompt.AgentPromptTextReader;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlocked;
import world.willfrog.alphafrogmicro.common.racing.error.RacingFailure;
import world.willfrog.alphafrogmicro.externalinfo.idl.WebSearchResultOrigin;
import world.willfrog.agent.platform.experiment.AgentExperimentClient;
import world.willfrog.agent.platform.failure.ToolFailureCategory;
import world.willfrog.alphafrogmicro.externalinfo.idl.ExternalInfoDubboService;
import world.willfrog.alphafrogmicro.externalinfo.idl.GetTodayMarketNewsRequest;
import world.willfrog.alphafrogmicro.externalinfo.idl.GetTodayMarketNewsResponse;
import world.willfrog.alphafrogmicro.externalinfo.idl.MarketNewsItemMessage;
import world.willfrog.alphafrogmicro.externalinfo.idl.WebSearchRequest;
import world.willfrog.alphafrogmicro.externalinfo.idl.WebSearchResponse;
import world.willfrog.alphafrogmicro.externalinfo.idl.WebSearchHit;
import world.willfrog.alphafrogmicro.externalinfo.idl.WebSearchCitation;
import world.willfrog.alphafrogmicro.externalinfo.idl.WebSearchBackendMeta;
import world.willfrog.alphafrogmicro.externalinfo.idl.WebSearchRagPrefetch;
import world.willfrog.alphafrogmicro.externalinfo.idl.WebSearchAnswerMeta;
import world.willfrog.alphafrogmicro.common.racing.RacingCallException;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlocks;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlockedException;

import world.willfrog.racing.idl.EvaluationValue;
import world.willfrog.racing.idl.RacingError;
import world.willfrog.racing.idl.ValueSource;

import world.willfrog.racing.idl.ExperimentUsageReceipt;
import world.willfrog.racing.idl.RecordExperimentUsageRequest;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 网页搜索工具。模型调用 {@code searchWeb} 后，经 Dubbo 向外部信息服务取回结果，
 * 把 hit、citation 条数与正文组装进 payload 返回模型。
 */
@Component
@Slf4j
public class SearchTools {

    private static final String SEARCH_SOURCE_ID = "external_info";
    private static final String SEARCH_SOURCE_NAME = "外部资讯搜索";

    @Autowired
    @Qualifier("externalInfoDubboService")
    private ExternalInfoDubboService externalInfoDubboService;

    @Autowired(required = false)
    private AgentPromptTextReader promptReader;

    @Autowired(required = false)
    private AgentRunMapper agentRunMapper;

    private final ObjectMapper objectMapper;
    private final ObjectProvider<AgentExperimentClient> experiments;

    @Value("${RACING_SEARCH_MAX_RESULTS_EXPERIMENT_ID:}")
    private String maxResultsExperimentId = "";

    public SearchTools(ObjectMapper objectMapper) {
        this(objectMapper, null);
    }

    @Autowired
    public SearchTools(ObjectMapper objectMapper, ObjectProvider<AgentExperimentClient> experiments) {
        this.objectMapper = objectMapper;
        this.experiments = experiments;
    }

    @Tool
    public String searchWeb(@P(value = "搜索查询文本，必填", required = true) String query,
                            @P(value = "搜索场景：general、finance 或 news，可选", required = false) String scene,
                            @P(value = "后端或 preset 覆盖：perplexity、tavily、exa 或 preset 名，可选", required = false) String backend,
                            @P(value = "搜索强度档位，可选", required = false) String strength,
                            @P(value = "是否跳过热点缓存，可选，默认 false", required = false) boolean skipHotCache,
                            @P(value = "是否跳过 RAG 预检，可选，默认 false", required = false) boolean skipRagPrefetch,
                            @P(value = "时间范围起始 ISO 8601，可选", required = false) String timeRangeStart,
                            @P(value = "时间范围结束 ISO 8601，可选", required = false) String timeRangeEnd,
                            @P(value = "最大返回结果数，可选，默认 5", required = false) int maxResults) {
        return searchWebPrepared(prepareArguments(query, scene, backend, strength, skipHotCache,
                skipRagPrefetch, timeRangeStart, timeRangeEnd, maxResults));
    }

    @Tool
    public String getUsMarketNews(
            @P(value = "美股 ticker，支持 | 或逗号分隔，如 AAPL.US|MSFT.US；tickers 与 tags 至少填一项", required = false) String tickers,
            @P(value = "新闻标签，支持 | 或逗号分隔，如 EARNINGS|TECH；tickers 与 tags 至少填一项", required = false) String tags,
            @P(value = "起始日期 YYYYMMDD 或 ISO-8601，按 UTC 自然日零点起算，可选", required = false) String startDate,
            @P(value = "结束日期 YYYYMMDD 或 ISO-8601，按 UTC 自然日含当天最后一纳秒，可选", required = false) String endDate,
            @P(value = "最大返回条数，可选", required = false) Integer limit) {
        List<String> tickerList = parseNewsTokens(tickers);
        List<String> tagList = parseNewsTokens(tags);
        if (tickerList.isEmpty() && tagList.isEmpty()) {
            return newsFail("INVALID_ARGUMENT", "tickers or tags is required", Map.of(
                    "tickers", nvl(tickers), "tags", nvl(tags)));
        }
        int resolvedLimit = limit == null || limit <= 0 ? 20 : Math.min(limit, 100);
        String startIso;
        String endIso;
        try {
            startIso = toNewsPublishedDate(startDate, true);
            endIso = toNewsPublishedDate(endDate, false);
        } catch (DateTimeParseException e) {
            return newsFail("INVALID_ARGUMENT", "startDate/endDate 必须是 YYYYMMDD 或 ISO-8601，日期按 UTC 自然日解释", Map.of(
                    "start_date", nvl(startDate), "end_date", nvl(endDate), "message", nvl(e.getMessage())));
        }
        try {
            GetTodayMarketNewsRequest.Builder builder = GetTodayMarketNewsRequest.newBuilder()
                    .addAllTickers(tickerList)
                    .addAllTags(tagList)
                    .setLimit(resolvedLimit);
            if (startIso != null) {
                builder.setStartPublishedDate(startIso);
            }
            if (endIso != null) {
                builder.setEndPublishedDate(endIso);
            }
            GetTodayMarketNewsResponse resp = externalInfoDubboService.getTodayMarketNews(builder.build());
            List<Map<String, Object>> items = new ArrayList<>();
            for (MarketNewsItemMessage item : resp.getDataList()) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("id", item.getId());
                row.put("timestamp", item.getTimestamp());
                row.put("title", item.getTitle());
                row.put("source", item.getSource());
                row.put("category", item.getCategory());
                row.put("url", item.getUrl());
                items.add(row);
            }
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("tickers", tickerList);
            data.put("tags", tagList);
            data.put("start_date", nvl(startDate));
            data.put("end_date", nvl(endDate));
            data.put("limit", resolvedLimit);
            data.put("provider", resp.getProvider());
            data.put("updated_at", resp.getUpdatedAt());
            data.put("count", items.size());
            data.put("items", items);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("ok", true);
            payload.put("tool", "getUsMarketNews");
            payload.put("data", data);
            payload.put("error", null);
            return writeJson(payload);
        } catch (Exception e) {
            return newsFail("TOOL_ERROR", "Error fetching US market news", Map.of("message", nvl(e.getMessage())));
        }
    }

    private String newsFail(String code, String message, Map<String, Object> details) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("ok", false);
        payload.put("tool", "getUsMarketNews");
        payload.put("data", Map.of());
        Map<String, Object> err = new LinkedHashMap<>();
        err.put("code", code);
        err.put("message", message);
        err.put("details", details == null ? Map.of() : details);
        ToolFailureCategory.putCategoryIfResolved(err, code, null);
        payload.put("error", err);
        return writeJson(payload);
    }

    private List<String> parseNewsTokens(String raw) {
        String value = nvl(raw).trim();
        if (value.isEmpty()) {
            return List.of();
        }
        if (value.startsWith("[") && value.endsWith("]")) {
            try {
                List<?> parsed = objectMapper.readValue(value, List.class);
                List<String> tokens = new ArrayList<>();
                for (Object item : parsed) {
                    if (item != null && !item.toString().isBlank()) {
                        tokens.add(item.toString().trim());
                    }
                }
                return tokens;
            } catch (Exception ignored) {
                // 非 JSON 数组时按分隔符解析
            }
        }
        List<String> tokens = new ArrayList<>();
        for (String part : value.split("[,|]")) {
            if (!part.isBlank()) {
                tokens.add(part.trim());
            }
        }
        return tokens;
    }

    private String toNewsPublishedDate(String raw, boolean startOfDay) {
        String value = nvl(raw).trim();
        if (value.isEmpty()) {
            return null;
        }
        if (value.contains("T")) {
            try {
                return OffsetDateTime.parse(value).toInstant().toString();
            } catch (DateTimeParseException ignored) {
                // 再按 UTC Instant 解析
            }
            try {
                return java.time.Instant.parse(value).toString();
            } catch (DateTimeParseException ignored) {
                // 无时区本地时间按 UTC 解释
            }
            return LocalDateTime.parse(value, DateTimeFormatter.ISO_LOCAL_DATE_TIME)
                    .atOffset(ZoneOffset.UTC)
                    .toInstant()
                    .toString();
        }
        if (value.matches("\\d{4}-\\d{2}-\\d{2}")) {
            return utcDayBound(LocalDate.parse(value, DateTimeFormatter.ISO_LOCAL_DATE), startOfDay);
        }
        String digits = value.replaceAll("[^0-9]", "");
        if (digits.length() != 8) {
            throw new DateTimeParseException("unsupported news date", value, 0);
        }
        LocalDate date = LocalDate.parse(digits, DateTimeFormatter.BASIC_ISO_DATE);
        return utcDayBound(date, startOfDay);
    }

    private static String utcDayBound(LocalDate date, boolean startOfDay) {
        if (startOfDay) {
            return date.atStartOfDay(ZoneOffset.UTC).toInstant().toString();
        }
        return date.plusDays(1).atStartOfDay(ZoneOffset.UTC).minusNanos(1).toInstant().toString();
    }

    /**
     * 当前运行是否处于技能按需读取形态（按根运行锁定的形态判断；读取失败时按旧形态处理，不阻断搜索）。
     */
    boolean skillFormActive() {
        String runId = AgentContext.getRunId();
        if (agentRunMapper == null || runId == null || runId.isBlank()) {
            return false;
        }
        try {
            com.fasterxml.jackson.databind.JsonNode rootExt =
                    RootFormLock.resolveRootExt(agentRunMapper, objectMapper, runId);
            @SuppressWarnings("unchecked")
            Map<String, Object> extMap = objectMapper.convertValue(rootExt, Map.class);
            return RootFormLock.isSkillModeStrict(extMap);
        } catch (IllegalArgumentException failure) {
            log.warn("searchWeb 读取根运行形态失败，按旧形态处理: runId={}, error={}", runId, failure.getMessage());
            return false;
        }
    }

    /** 缓存读取前固定实际参数，后续执行沿用该快照。 */
    public PreparedSearchArguments prepareArguments(String query, String scene, String backend, String strength,
            boolean skipHotCache, boolean skipRagPrefetch, String timeRangeStart, String timeRangeEnd, int maxResults) {
        AgentContext.WebSearchConfig runConfig = AgentContext.getWebSearchConfig();
        int limit = resolveMaxResults(runConfig.maxResults(), maxResults);
        boolean effectiveSkipHotCache = runConfig.skipHotCache() != null ? runConfig.skipHotCache() : skipHotCache;
        boolean skillForm = skillFormActive();
        boolean effectiveSkipRagPrefetch = skillForm
                ? true
                : (runConfig.skipRagPrefetch() != null ? runConfig.skipRagPrefetch() : skipRagPrefetch);
        List<String> allowedWebSearchSources = AgentContext.getWebSearchSources();
        List<String> retrievalSources = AgentContext.getRetrievalSources();
        // 只有本轮开启智能检索且允许知识库来源非空、且未要求跳过预查时才请求外部资讯服务做预查；
        // 其余情况明确跳过预查，由服务侧仅按请求字段判断是否预查。
        boolean ragPrefetchEnabled = AgentContext.isSmartRetrievalEnabled()
                && !retrievalSources.isEmpty()
                && !effectiveSkipRagPrefetch;
        boolean effectiveSkipRagPrefetchFlag = !ragPrefetchEnabled;
        Map<String, Object> details = new LinkedHashMap<>();
        if (skillForm) {
            details.put("skip_rag_prefetch_reason", "skill_form_default");
        }
        String experimentId = maxResultsExperimentId == null ? "" : maxResultsExperimentId.strip();
        if (!experimentId.isEmpty()) {
            AgentExperimentClient client = experiments == null ? null : experiments.getIfAvailable();
            if (client == null) throw RacingCallException.failure("SCOPE_UNAVAILABLE", "搜索实验调用组件不可用");
            String ordinarySource = writeJson(Map.of("business_position", "searchWeb.maxResults",
                    "source", runConfig.maxResults() != null && runConfig.maxResults() > 0
                            ? "run_config" : maxResults > 0 ? "tool_argument" : "built_in_default",
                    "source_revision", "run:" + nvl(AgentContext.getRunId()), "ordinary_value", limit));
            EvaluationValue evaluated = client.evaluate(AgentContext.getRunId(), experimentId,
                    Integer.toString(limit), ordinarySource);
            ValueSource source = evaluated.getSource();
            try {
                limit = new BigDecimal(evaluated.getValueJson().strip()).intValueExact();
                if (limit <= 0) throw new ArithmeticException();
            } catch (NumberFormatException | ArithmeticException failure) {
                RacingError.Builder error = RacingError.newBuilder().setCode("INVALID_ARGUMENT")
                        .setMessage("搜索实验返回的最大结果条数必须是正整数")
                        .putObjectLocator("experiment_id", experimentId)
                        .putDetails("source_kind", source.getKind().name())
                        .putDetails("configuration_scope_instance_id", source.getConfigurationScopeInstanceId());
                if (!evaluated.getAssignmentId().isEmpty()) error.putObjectLocator("assignment_id", evaluated.getAssignmentId());
                if (source.hasConfigurationVersion()) error.putDetails("configuration_version", Long.toString(source.getConfigurationVersion()));
                throw new RacingCallException(error.build());
            }
            effectiveSkipHotCache = true;
            details.put("experiment_id", experimentId);
            details.put("environment", evaluated.getActualTarget().getEnvironment());
            details.put("configuration_scope_instance_id", source.getConfigurationScopeInstanceId());
            details.put("source_kind", source.getKind().name());
            details.put("value_json", evaluated.getValueJson());
            details.put("run_id", nvl(AgentContext.getRunId()));
            if (!evaluated.getAssignmentId().isEmpty()) details.put("assignment_id", evaluated.getAssignmentId());
            if (source.hasConfigurationVersion()) details.put("configuration_version", source.getConfigurationVersion());
            if (source.hasCandidateId()) details.put("candidate_id", source.getCandidateId());
            if (!source.getBusinessDefaultSourceJson().isEmpty()) {
                details.put("ordinary_default_source_json", source.getBusinessDefaultSourceJson());
            }
        }
        WebSearchRequest.Builder requestBuilder = WebSearchRequest.newBuilder()
                .setQuery(nvl(query))
                .setScene(nvl(scene))
                .setBackend(firstText(runConfig.backend(), backend))
                .setStrength(firstText(runConfig.strength(), strength))
                .setSkipHotCache(effectiveSkipHotCache)
                .setSkipRagPrefetch(effectiveSkipRagPrefetchFlag)
                .setTimeRangeStart(nvl(timeRangeStart))
                .setTimeRangeEnd(nvl(timeRangeEnd))
                .setMaxResults(limit)
                .setRunId(nvl(AgentContext.getRunId()))
                .setUserId(nvl(AgentContext.getUserId()));
        requestBuilder.addAllAllowedSources(allowedWebSearchSources);
        if (ragPrefetchEnabled) {
            requestBuilder.addAllRagPrefetchDocTypes(retrievalSources);
        }
        WebSearchRequest req = requestBuilder.build();
        Map<String, Object> actual = new LinkedHashMap<>();
        actual.put("query", req.getQuery());
        actual.put("scene", req.getScene());
        actual.put("backend", req.getBackend());
        actual.put("strength", req.getStrength());
        actual.put("skipHotCache", req.getSkipHotCache());
        actual.put("skipRagPrefetch", req.getSkipRagPrefetch());
        actual.put("timeRangeStart", req.getTimeRangeStart());
        actual.put("timeRangeEnd", req.getTimeRangeEnd());
        actual.put("maxResults", req.getMaxResults());
        actual.put("allowedSources", req.getAllowedSourcesList());
        actual.put("ragPrefetchDocTypes", req.getRagPrefetchDocTypesList());
        String discriminator;
        try {
            discriminator = details.isEmpty() ? "" : objectMapper.writeValueAsString(details);
        } catch (Exception failure) {
            throw RacingCallException.failure("INVALID_ARGUMENT", "搜索实验来源无法生成缓存标识");
        }
        return new PreparedSearchArguments(req, actual, discriminator, details);
    }

    public String searchWebPrepared(PreparedSearchArguments prepared) {
        WebSearchRequest req = prepared.request();
        if (req.getAllowedSourcesList().isEmpty()) {
            // 没有允许的搜索来源时直接拒绝，不调用外部资讯服务，也不切换到未选来源。
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("ok", false);
            payload.put("tool", "searchWeb");
            payload.put("data", preparedDetails(prepared));
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("code", "CAPABILITY_DISABLED");
            err.put("message", "本轮没有允许的搜索来源");
            err.put("details", Map.of());
            err.put("category", ToolFailureCategory.UNSUPPORTED.name());
            payload.put("error", err);
            return writeJson(payload);
        }
        {
            if (promptReader == null) throw new ModelSendBlockedException(ModelSendBlocked.PROMPT_SOURCE_MISSING,
                    "网页搜索缺少原根正文读取组件");
            var root = promptReader.current();
            if (!req.getRunId().equals(root.context().getCurrentRunId())) {
                throw new ModelSendBlockedException(ModelSendBlocked.PROMPT_UNREADABLE,
                        "网页搜索参数与当前原根运行不一致");
            }
            req = req.toBuilder().setRuntimeCallContext(root.context().toByteString())
                    .setPromptSelection(root.selection().racingSelection().toByteString()).build();
        }
        ExperimentUsageReport usage = freezeUsage(prepared);
        Map<String, Object> usageStatus = new LinkedHashMap<>();
        boolean searchInvoked = false;
        try {
            searchInvoked = true;
            WebSearchResponse resp = externalInfoDubboService.webSearch(req);
            usageStatus = reportUsage(usage, usageResult(resp));
            if (resp.hasModelSendBlock()) {
                var block = resp.getModelSendBlock();
                if (!ModelSendBlocks.isBlockedCode(block.getCode())) {
                    throw new ModelSendBlockedException(ModelSendBlocked.PROMPT_SOURCE_MISSING,
                            "外部搜索返回的发送阻止原因无效");
                }
                throw new ModelSendBlockedException(block.getCode(), block.getReason(),
                        new RacingFailure(block.getRacingCode(), block.getRacingReasonCode(), block.getObjectLocatorMap()));
            }
            if (!resp.getOk() && ModelSendBlocks.isBlockedCode(resp.getErrorCode())) {
                throw new ModelSendBlockedException(resp.getErrorCode(), "外部搜索的模型发送前检查未通过");
            }
            if (resp.getResultOrigin() != WebSearchResultOrigin.WEB_SEARCH_RESULT_RUNTIME_DATA) {
                throw new ModelSendBlockedException(ModelSendBlocked.PROMPT_SOURCE_MISSING,
                        "外部搜索结果缺少明确来源，不能用于模型续轮");
            }

            // 如果 Dubbo 层返回 ok=false，则按错误处理
            if (!resp.getOk()) {
                // 上游错误码里保留着 HTTP 状态事实（各后端统一把状态写成 HTTP_<code>）：
                // 429 是限流，5xx 是上游故障；取值来自既有状态字段，不解析自由文本。上游码原样透传。
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("ok", false);
                payload.put("tool", "searchWeb");
                Map<String, Object> err = new LinkedHashMap<>();
                err.put("code", nvl(resp.getErrorCode()));
                err.put("message", nvl(resp.getErrorMessage()));
                ToolFailureCategory.putCategoryIfResolved(err, resp.getErrorCode(),
                        upstreamFailureCategory(resp.getErrorCode()));
                payload.put("error", err);
                payload.put("data", preparedDetails(prepared));
                payload.putAll(usageStatus);
                return objectMapper.writeValueAsString(payload);
            }

            // 组装 hits
            List<Map<String, Object>> hits = new ArrayList<>();
            List<String> requestedEntities = AgentContext.getExtractedEntities();
            for (WebSearchHit hit : resp.getHitsList().subList(0, Math.min(req.getMaxResults(), resp.getHitsCount()))) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("title", hit.getTitle());
                row.put("url", hit.getUrl());
                row.put("snippet", hit.getSnippet());
                row.put("source", hit.getSource());
                row.put("published_date", hit.getPublishedDate());
                row.put("score", hit.getScore());
                row.put("source_id", SEARCH_SOURCE_ID);
                row.put("source_name", SEARCH_SOURCE_NAME);
                hits.add(row);
            }

            // 组装 citations
            List<Map<String, Object>> citations = new ArrayList<>();
            // 原生回答可能引用任意原序号，保留全部引用才能继续定位其证据。
            for (WebSearchCitation citation : resp.getCitationsList()) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("index", citation.getIndex());
                row.put("url", citation.getUrl());
                row.put("title", citation.getTitle());
                row.put("source_id", SEARCH_SOURCE_ID);
                row.put("source_name", SEARCH_SOURCE_NAME);
                citations.add(row);
            }

            // 组装 backend_meta
            Map<String, Object> backendMeta = new LinkedHashMap<>();
            WebSearchBackendMeta bm = resp.getBackendMeta();
            if (bm != null) {
                backendMeta.put("backend", bm.getBackend());
                backendMeta.put("model_or_strength", bm.getModelOrStrength());
                backendMeta.put("cost_estimate_ms", bm.getCostEstimateMs());
                backendMeta.put("raw_query_sent", bm.getRawQuerySent());
            }

            // 组装 rag_prefetch
            Map<String, Object> ragPrefetch = new LinkedHashMap<>();
            WebSearchRagPrefetch rp = resp.getRagPrefetch();
            if (rp != null) {
                ragPrefetch.put("used", rp.getUsed());
                ragPrefetch.put("relevance_score", rp.getRelevanceScore());
                ragPrefetch.put("rag_summary", rp.getRagSummary());
            }

            Map<String, Object> answerMeta = new LinkedHashMap<>();
            WebSearchAnswerMeta am = resp.getAnswerMeta();
            if (am != null) {
                answerMeta.put("answer_type", am.getAnswerType());
                answerMeta.put("model_used", am.getModelUsed());
            }

            Map<String, Object> data = preparedDetails(prepared);
            data.put("hits", hits);
            data.put("answer", resp.getAnswer());
            data.put("citations", citations);
            data.put("answer_meta", answerMeta);
            data.put("backend_meta", backendMeta);
            data.put("rag_prefetch", ragPrefetch);
            data.put("canonical_query", resp.getCanonicalQuery());
            data.put("slot_signature", resp.getSlotSignature());
            data.put("result_hash", resp.getResultHash());
            data.put("requested_entities", requestedEntities);

            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("ok", true);
            payload.put("tool", "searchWeb");
            payload.put("data", data);
            payload.putAll(usageStatus);
            return objectMapper.writeValueAsString(payload);
        } catch (ModelSendBlockedException blocked) {
            throw blocked;
        } catch (Exception e) {
            // 远程搜索调用与结果序列化在同一 try 内；直接抛出的阻止异常见上一个 catch，
            // 这里保留识别是为了兼容远程调用层把阻止原因包在外层异常里的情况。
            ModelSendBlocks.rethrowIfBlocked(e);
            if (searchInvoked && usage != null && !usageStatus.containsKey("usage_attempt_id")) {
                usageStatus = reportUsage(usage, usageResult(e));
            }
            // RPC或序列化异常保留原失败；已发起的搜索按该结果返回。
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("ok", false);
            payload.put("tool", "searchWeb");
            payload.put("data", preparedDetails(prepared));
            payload.put("error", Map.of(
                    "code", "TOOL_ERROR",
                    "message", nvl(e.getMessage()),
                    "category", ToolFailureCategory.UPSTREAM_OR_SYSTEM.name()
            ));
            payload.putAll(usageStatus);
            return writeJson(payload);
        }
    }

    private Map<String, Object> preparedDetails(PreparedSearchArguments prepared) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("query", prepared.request().getQuery());
        data.put("scene", prepared.request().getScene());
        data.put("actual_arguments", prepared.parameters());
        if (!prepared.experimentDetails().isEmpty()) data.put("experiment", prepared.experimentDetails());
        return data;
    }

    /** 请求与来源均在执行之前固定；缓存命中也使用同一份实际参数。 */
    public record PreparedSearchArguments(WebSearchRequest request, Map<String, Object> parameters,
            String cacheDiscriminator, Map<String, Object> experimentDetails) {
        public PreparedSearchArguments {
            parameters = Map.copyOf(parameters);
            experimentDetails = Map.copyOf(experimentDetails);
        }
    }

    /** 上游失败码携带的 HTTP 状态事实（HTTP_429 一族）→类别；其余按码默认归类（未知默认上游/系统故障）。 */
    private static ToolFailureCategory upstreamFailureCategory(String errorCode) {
        if (errorCode != null && errorCode.startsWith("HTTP_")) {
            try {
                int status = Integer.parseInt(errorCode.substring("HTTP_".length()).trim());
                if (status == 429) {
                    return ToolFailureCategory.RATE_LIMITED_OR_CAPACITY;
                }
                if (status >= 500 && status < 600) {
                    return ToolFailureCategory.UPSTREAM_OR_SYSTEM;
                }
            } catch (NumberFormatException ignored) {
                // 后缀不是数字：按未知码走默认归类
            }
        }
        return ToolFailureCategory.of(errorCode);
    }

    private String nvl(String s) {
        return s == null ? "" : s;
    }

    private String firstText(String primary, String fallback) {
        if (primary != null && !primary.trim().isEmpty()) {
            return primary.trim();
        }
        return nvl(fallback);
    }

    private int resolveMaxResults(Integer runConfigMaxResults, int toolMaxResults) {
        if (runConfigMaxResults != null && runConfigMaxResults > 0) {
            return runConfigMaxResults;
        }
        return toolMaxResults <= 0 ? 5 : toolMaxResults;
    }

    /** 搜索前固定上报对象，重传时复用同一对象。 */
    private record ExperimentUsageReport(String attemptId, String experimentId, String assignmentId,
            String adoptedValueJson, String toolCallId, String occurredAt) {
    }

    private ExperimentUsageReport freezeUsage(PreparedSearchArguments prepared) {
        Object experimentId = prepared.experimentDetails().get("experiment_id");
        Object adopted = prepared.experimentDetails().get("value_json");
        if (!(experimentId instanceof String id) || id.isBlank()
                || !(adopted instanceof String value) || value.isBlank()) {
            return null;
        }
        Object assignment = prepared.experimentDetails().get("assignment_id");
        Object sourceKind = prepared.experimentDetails().get("source_kind");
        if ("ORDINARY_DEFAULT".equals(sourceKind)
                && (!(assignment instanceof String assigned) || assigned.isBlank())) {
            return null;
        }
        String toolCallId = AgentContext.getToolCallId();
        return new ExperimentUsageReport(UUID.randomUUID().toString(), id,
                assignment instanceof String text ? text : "", value,
                toolCallId == null ? "" : toolCallId.strip(),
                OffsetDateTime.now(ZoneOffset.UTC).toString());
    }

    private String usageResult(WebSearchResponse response) {
        boolean blocked = response.hasModelSendBlock();
        String code = blocked ? response.getModelSendBlock().getCode() : response.getErrorCode();
        return usageResult(response.getOk() && !blocked, code, response.getHitsCount());
    }

    private String usageResult(Exception failure) {
        String code = "TOOL_ERROR";
        if (failure instanceof ModelSendBlockedException blocked) {
            code = blocked.code();
        } else if (failure instanceof RacingCallException racing) {
            code = racing.error().getCode();
        }
        return usageResult(false, code, 0);
    }

    private String usageResult(boolean ok, String errorCode, int hitCount) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", ok);
        body.put("error_code", nvl(errorCode));
        body.put("hit_count", hitCount);
        return writeJson(body);
    }

    private Map<String, Object> reportUsage(ExperimentUsageReport usage, String resultJson) {
        Map<String, Object> status = new LinkedHashMap<>();
        if (usage == null) {
            return status;
        }
        status.put("usage_attempt_id", usage.attemptId());
        if (usage.toolCallId().isBlank()) {
            status.put("experiment_usage_status", "UNCONFIRMED");
            return status;
        }
        AgentExperimentClient client = experiments == null ? null : experiments.getIfAvailable();
        if (client == null) {
            status.put("experiment_usage_status", "UNCONFIRMED");
            return status;
        }
        RecordExperimentUsageRequest request = RecordExperimentUsageRequest.newBuilder()
                .setExperimentId(usage.experimentId())
                .setUsageAttemptId(usage.attemptId())
                .setAssignmentId(usage.assignmentId())
                .setAdoptedValueJson(usage.adoptedValueJson())
                .setResultJson(resultJson)
                .setOccurredAt(usage.occurredAt())
                .build();
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                ExperimentUsageReceipt receipt = client.recordUsage(nvl(AgentContext.getRunId()),
                        usage.toolCallId(), request);
                status.put("experiment_usage_status", "RECORDED");
                status.put("usage_id", receipt.getUsageId());
                if (!receipt.getFeedbackId().isEmpty()) {
                    status.put("feedback_id", receipt.getFeedbackId());
                }
                return status;
            } catch (RacingCallException failure) {
                String code = failure.error().getCode();
                if (!"PERSISTENCE_UNCONFIRMED".equals(code) && !"UNAVAILABLE".equals(code)
                        && !"DEADLINE_EXCEEDED".equals(code)) {
                    status.put("experiment_usage_status", code);
                    return status;
                }
            } catch (RuntimeException ignored) {
                // 传输没有给出业务结论时，只重传同一个上报对象。
            }
        }
        status.put("experiment_usage_status", "UNCONFIRMED");
        return status;
    }

    private String writeJson(Object payload) {
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (Exception ignored) {
            return "{\"ok\":false,\"tool\":\"searchWeb\",\"error\":{\"code\":\"JSON_SERIALIZE_ERROR\",\"message\":\"failed to serialize tool result\"}}";
        }
    }
}
