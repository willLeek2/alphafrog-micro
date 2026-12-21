package world.willfrog.externalinfo.search;

import lombok.RequiredArgsConstructor;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlocks;
import world.willfrog.alphafrogmicro.externalinfo.idl.WebSearchResultOrigin;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import world.willfrog.alphafrogmicro.externalinfo.idl.WebSearchRequest;
import world.willfrog.alphafrogmicro.externalinfo.idl.WebSearchRagPrefetch;
import world.willfrog.alphafrogmicro.externalinfo.idl.WebSearchResponse;
import world.willfrog.externalinfo.config.RagFeatureSwitch;
import world.willfrog.externalinfo.config.WebSearchChannelSettings;
import world.willfrog.externalinfo.search.backend.BackendSearchResult;
import world.willfrog.externalinfo.search.backend.SearchBackend;
import world.willfrog.externalinfo.search.cache.HotKeywordCacheService;
import world.willfrog.externalinfo.search.cache.HotKeywordTtlStrategy;
import world.willfrog.externalinfo.search.slot.QueryCanonicalizer;
import world.willfrog.externalinfo.search.slot.SlotExtractor;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Web 搜索统一编排器。
 * P1 阶段接入 SlotExtractor、QueryCanonicalizer、RagPrefetcher。
 * P2 阶段接入 HotKeywordCacheService、HotKeywordTtlStrategy。
 * 编排流程：
 *   1. Query 规范化（槽位提取 + 意图模板）
 *   2. 热点缓存检查（P2）
 *   3. RAG 预检（P1）
 *   4. Backend 选择与参数映射
 *   5. 调用具体 Backend
 *   6. 结果标准化映射
 *   7. 回填 P0 预埋字段
 *   8. 热点缓存写入（P2）
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class WebSearchOrchestrator {

    private final BackendRouter backendRouter;
    private final ResultNormalizer resultNormalizer;
    private final SlotExtractor slotExtractor;
    private final QueryCanonicalizer queryCanonicalizer;
    private final RagPrefetcher ragPrefetcher;
    private final HotKeywordCacheService hotKeywordCacheService;
    private final HotKeywordTtlStrategy hotKeywordTtlStrategy;
    private final SearchPromptPreparation promptPreparation;
    private final WebSearchChannelSettings channelSettings;
    private final RagFeatureSwitch ragFeatureSwitch;

    /** 外部资讯搜索渠道标识，只有调用方明确允许时才继续执行 */
    public static final String SOURCE_EXTERNAL_INFO = "external_info";

    public WebSearchResponse search(WebSearchRequest request) {
        // 来源校验必须放在最前面：未允许 external_info 时不得触达搜索后端、缓存或向量数据库。
        if (!allowsExternalInfo(request)) {
            log.warn("WebSearch 请求未允许调用外部资讯搜索渠道: query={}",
                    request == null ? "" : request.getQuery());
            return WebSearchResponse.newBuilder()
                    .setOk(false)
                    .setErrorCode("SOURCE_NOT_ALLOWED")
                    .setErrorMessage("未允许调用外部资讯搜索渠道：allowed_sources 不能为空且必须包含 external_info")
                    .build();
        }
        if (!isProviderAllowedByConfig()) {
            log.warn("当前配置未允许外部资讯搜索渠道: query={}", request.getQuery());
            return WebSearchResponse.newBuilder()
                    .setOk(false)
                    .setErrorCode("SOURCE_NOT_ALLOWED")
                    .setErrorMessage("当前配置未允许外部资讯搜索渠道：agent.channels.web-search.allowed-providers 中缺少 external_info")
                    .build();
        }
        try {
            SearchPromptPreparation.Binding promptBinding = promptPreparation.bind(request);
            // 1. Query 规范化：提取槽位并生成意图模板
            SlotExtractor.SlotResult slots = slotExtractor.extract(request.getQuery());
            String canonicalQuery = queryCanonicalizer.canonicalize(request.getQuery(), slots);

            // 2. 热点缓存检查（P2）。缓存键带上「该用户是否放行 RAG 预查」：
            // 预查结果（rag_prefetch 摘要、strength 降级）会进响应，放行与未放行的用户
            // 不能复用同一份缓存，所以先按用户算放行标记再查缓存；知识库完全关闭时
            // 所有用户的标记都是 false，键与原有行为保持一致
            boolean prefetchAllowed = prefetchAllowedForUser(request);
            String slotSignature = slotExtractor.computeSlotSignature(slots);
            String cacheKey = buildCacheKey(canonicalQuery, slotSignature, slotExtractor.computeTimeBucket(slots),
                    request.getSkipRagPrefetch(), request.getRagPrefetchDocTypesList(),
                    request.getAllowedSourcesList(), prefetchAllowed);
            if (!request.getSkipHotCache()) {
                HotKeywordCacheService.HotKeywordCacheResult cached =
                        hotKeywordCacheService.findCluster(cacheKey, request.getQuery());
                if (cached != null && cached.hit() && cached.response() != null
                        && cached.response().getResultOrigin() == WebSearchResultOrigin.WEB_SEARCH_RESULT_RUNTIME_DATA
                        && !cached.response().hasModelSendBlock()) {
                    log.info("热点缓存命中: query={}, cacheKey={}", request.getQuery(), cacheKey);
                    return cached.response();
                }
            }

            WebSearchRequest effectiveRequest = request;
            RagPrefetcher.RagPrefetchResult ragPrefetchResult = RagPrefetcher.RagPrefetchResult.noHit();

            // 3. RAG 预检：服务端开关兜底。知识库完全关闭、调用方要求跳过、未给文档类型、
            // 或该请求对应的账号不被放行时，一律不访问向量数据库（放行标记已在缓存键阶段算好）
            if (!ragFullyClosed()
                    && !request.getSkipRagPrefetch()
                    && !request.getRagPrefetchDocTypesList().isEmpty()
                    && prefetchAllowed) {
                ragPrefetchResult = ragPrefetcher.prefetch(
                        request.getQuery(), request.getScene(), request.getStrength(),
                        request.getRagPrefetchDocTypesList());
                if (ragPrefetchResult.adjustedStrength() != null) {
                    effectiveRequest = request.toBuilder()
                            .setStrength(ragPrefetchResult.adjustedStrength())
                            .build();
                    log.debug("RAG 预检触发 strength 降级: {} -> {}",
                            request.getStrength(), ragPrefetchResult.adjustedStrength());
                }
            }

            // 4. Backend 选择与参数映射
            BackendRouter.ResolvedBackend resolved = backendRouter.resolve(effectiveRequest);
            SearchBackend backend = resolved.backend();
            WebSearchExecutionContext context = resolved.context().withPromptBinding(promptBinding);

            // 5. 调用具体 Backend
            BackendSearchResult rawResult = backend.search(context);

            // 6. 结果标准化映射
            WebSearchResponse response = resultNormalizer.normalize(rawResult, effectiveRequest);

            // 7. 回填 P0 预埋字段
            response = response.toBuilder()
                    .setResultOrigin(WebSearchResultOrigin.WEB_SEARCH_RESULT_RUNTIME_DATA)
                    .setCanonicalQuery(canonicalQuery)
                    .setSlotSignature(slotSignature)
                    .setRagPrefetch(WebSearchRagPrefetch.newBuilder()
                            .setUsed(ragPrefetchResult.used())
                            .setRelevanceScore(ragPrefetchResult.relevanceScore())
                            .setRagSummary(nvl(ragPrefetchResult.ragSummary()))
                            .build())
                    .build();

            // 实验请求跳过热点缓存时，同时跳过聚类统计和写入。
            if (!request.getSkipHotCache()) {
                // 写入热点缓存。
                try {
                    hotKeywordCacheService.updateClusterStats(
                            cacheKey, request.getRunId(), request.getUserId());

                    boolean shouldForm = hotKeywordCacheService.shouldFormHotCluster(
                            cacheKey, request.getQuery(), request.getRunId(), request.getUserId());
                    if (shouldForm && response.getOk()) {
                        long ttlSeconds = hotKeywordTtlStrategy.computeTtl(
                                canonicalQuery, request.getScene(),
                                new HotKeywordTtlStrategy.SlotResult(Map.of(
                                        "assetCode", nvl(slots.assetCode()),
                                        "assetName", nvl(slots.assetName()),
                                        "timeRange", nvl(slots.timeRange()),
                                        "marketScope", nvl(slots.marketScope())
                                )));
                        hotKeywordCacheService.writeCluster(
                                cacheKey,
                                canonicalQuery,
                                canonicalQuery,
                                request.getQuery(),
                                request.getScene(),
                                response,
                                ttlSeconds
                        );
                        log.info("写入热点缓存: query={}, cacheKey={}, ttl={}s",
                                canonicalQuery, cacheKey, ttlSeconds);
                    }
                } catch (Exception cacheEx) {
                    log.warn("热点缓存写入失败，不影响主流程", cacheEx);
                }
            }

            return response;
        } catch (Exception e) {
            ModelSendBlocks.rethrowIfBlocked(e);
            log.error("WebSearch 编排失败", e);
            return WebSearchResponse.newBuilder()
                    .setOk(false)
                    .setErrorCode("ORCHESTRATION_ERROR")
                    .setErrorMessage(nvl(e.getMessage()))
                    .setResultOrigin(WebSearchResultOrigin.WEB_SEARCH_RESULT_RUNTIME_DATA)
                    .build();
        }
    }

    private boolean allowsExternalInfo(WebSearchRequest request) {
        if (request == null) {
            return false;
        }
        for (String source : request.getAllowedSourcesList()) {
            if (source != null && SOURCE_EXTERNAL_INFO.equals(source.trim())) {
                return true;
            }
        }
        return false;
    }

    private boolean isProviderAllowedByConfig() {
        if (channelSettings == null) {
            log.warn("未注入网页搜索渠道配置，按不允许外部资讯搜索处理");
            return false;
        }
        try {
            return channelSettings.isProviderAllowed(SOURCE_EXTERNAL_INFO);
        } catch (Exception e) {
            log.warn("读取网页搜索渠道允许清单失败，按不允许处理: error={}", e.getMessage());
            return false;
        }
    }

    /** 知识库是否完全关闭（总开关关闭且白名单为空）；开关不可用时按完全关闭处理，不预查。 */
    private boolean ragFullyClosed() {
        return ragFeatureSwitch == null || ragFeatureSwitch.isFullyClosed();
    }

    /**
     * 判断该请求是否允许预查：请求带 user_id 时按「总开关为真或该用户在白名单」判断；
     * user_id 为空时只有总开关为真才预查。
     */
    private boolean prefetchAllowedForUser(WebSearchRequest request) {
        if (ragFeatureSwitch == null) {
            return false;
        }
        String userId = request.getUserId();
        if (userId == null || userId.isBlank()) {
            return ragFeatureSwitch.isFeatureEnabled();
        }
        return ragFeatureSwitch.isOpenFor(userId.trim());
    }

    private String nvl(String value) {
        return value == null ? "" : value;
    }

    /** 拼热点缓存键；rag_prefetch_allowed 是「该用户是否放行 RAG 预查」，放行与未放行用户不共用缓存。 */
    private String buildCacheKey(String intentTemplate, String slotSignature, String timeBucket,
                                 boolean skipRagPrefetch, List<String> ragPrefetchDocTypes,
                                 List<String> allowedSources, boolean ragPrefetchAllowed) {
        return "intent=" + nvl(intentTemplate)
                + "|slots=" + nvl(slotSignature)
                + "|time_bucket=" + nvl(timeBucket)
                + "|skip_rag_prefetch=" + skipRagPrefetch
                + "|rag_doc_types=" + canonicalList(ragPrefetchDocTypes)
                + "|allowed_sources=" + canonicalList(allowedSources)
                + "|rag_prefetch_allowed=" + ragPrefetchAllowed;
    }

    private String canonicalList(List<String> values) {
        if (values == null || values.isEmpty()) {
            return "";
        }
        return values.stream()
                .filter(value -> value != null)
                .map(String::trim)
                .filter(value -> !value.isEmpty())
                .distinct()
                .sorted()
                .collect(Collectors.joining(","));
    }
}
