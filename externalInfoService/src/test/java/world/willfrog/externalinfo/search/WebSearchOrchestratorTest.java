package world.willfrog.externalinfo.search;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.env.MockEnvironment;
import world.willfrog.alphafrogmicro.common.config.nacos.NacosMemoryConfigs;
import world.willfrog.alphafrogmicro.externalinfo.idl.WebSearchRequest;
import world.willfrog.alphafrogmicro.externalinfo.idl.WebSearchResponse;
import world.willfrog.externalinfo.config.RagFeatureSwitch;
import world.willfrog.externalinfo.config.WebSearchChannelSettings;
import world.willfrog.externalinfo.search.backend.BackendMeta;
import world.willfrog.externalinfo.search.backend.BackendSearchResult;
import world.willfrog.externalinfo.search.backend.SearchBackend;
import world.willfrog.externalinfo.search.cache.HotKeywordCacheService;
import world.willfrog.externalinfo.search.cache.HotKeywordTtlStrategy;
import world.willfrog.externalinfo.search.slot.QueryCanonicalizer;
import world.willfrog.externalinfo.search.slot.SlotExtractor;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class WebSearchOrchestratorTest {

    private BackendRouter backendRouter;
    private ResultNormalizer resultNormalizer;
    private SlotExtractor slotExtractor;
    private QueryCanonicalizer queryCanonicalizer;
    private RagPrefetcher ragPrefetcher;
    private HotKeywordCacheService hotKeywordCacheService;
    private HotKeywordTtlStrategy hotKeywordTtlStrategy;
    private WebSearchPromptTestFixture promptFixture;
    private WebSearchChannelSettings channelSettings;
    private RagFeatureSwitch ragFeatureSwitch;
    private WebSearchOrchestrator orchestrator;

    @BeforeEach
    void setUp() throws Exception {
        backendRouter = mock(BackendRouter.class);
        resultNormalizer = mock(ResultNormalizer.class);
        slotExtractor = mock(SlotExtractor.class);
        queryCanonicalizer = mock(QueryCanonicalizer.class);
        ragPrefetcher = mock(RagPrefetcher.class);
        hotKeywordCacheService = mock(HotKeywordCacheService.class);
        hotKeywordTtlStrategy = mock(HotKeywordTtlStrategy.class);
        promptFixture = new WebSearchPromptTestFixture(new ObjectMapper());
        channelSettings = new WebSearchChannelSettings(
                new ObjectMapper(), new MockEnvironment(), new NacosMemoryConfigs());
        // 预查场景默认总开关打开（不完全关闭）；完全关闭的用例单独构造开关
        ragFeatureSwitch = new RagFeatureSwitch(new ObjectMapper(),
                new MockEnvironment().withProperty(RagFeatureSwitch.KEY_FEATURE_ENABLED, "true"),
                new NacosMemoryConfigs());
        orchestrator = new WebSearchOrchestrator(
                backendRouter, resultNormalizer, slotExtractor, queryCanonicalizer,
                ragPrefetcher, hotKeywordCacheService, hotKeywordTtlStrategy, promptFixture.preparation,
                channelSettings, ragFeatureSwitch);
    }

    private RagFeatureSwitch closedSwitch(String allowlistRaw) {
        MockEnvironment environment = new MockEnvironment();
        if (allowlistRaw != null) {
            environment.setProperty(RagFeatureSwitch.KEY_ALLOWLIST, allowlistRaw);
        }
        return new RagFeatureSwitch(new ObjectMapper(), environment, new NacosMemoryConfigs());
    }

    private WebSearchOrchestrator orchestratorWith(RagFeatureSwitch featureSwitch) {
        return new WebSearchOrchestrator(
                backendRouter, resultNormalizer, slotExtractor, queryCanonicalizer,
                ragPrefetcher, hotKeywordCacheService, hotKeywordTtlStrategy, promptFixture.preparation,
                channelSettings, featureSwitch);
    }

    @Test
    void searchShouldRejectBeforeAnyExternalOrQdrantCallWhenSourceNotAllowed() {
        WebSearchRequest emptySources = promptFixture.request("茅台").toBuilder()
                .setSkipHotCache(false)
                .build();
        WebSearchResponse response1 = orchestrator.search(emptySources);
        assertFalse(response1.getOk());
        assertEquals("SOURCE_NOT_ALLOWED", response1.getErrorCode());
        assertTrue(response1.getErrorMessage().contains("external_info"));
        verifyNoInteractions(backendRouter, ragPrefetcher, hotKeywordCacheService,
                slotExtractor, queryCanonicalizer, resultNormalizer);

        WebSearchRequest otherSource = promptFixture.request("茅台").toBuilder()
                .addAllowedSources("other_source")
                .addRagPrefetchDocTypes("announcement")
                .build();
        WebSearchResponse response2 = orchestrator.search(otherSource);
        assertFalse(response2.getOk());
        assertEquals("SOURCE_NOT_ALLOWED", response2.getErrorCode());
        verifyNoInteractions(backendRouter, ragPrefetcher, hotKeywordCacheService,
                slotExtractor, queryCanonicalizer, resultNormalizer);
    }

    @Test
    void searchShouldRejectBeforeAnyExternalCallWhenProviderNotAllowedByConfig() {
        orchestrator = new WebSearchOrchestrator(
                backendRouter, resultNormalizer, slotExtractor, queryCanonicalizer,
                ragPrefetcher, hotKeywordCacheService, hotKeywordTtlStrategy, promptFixture.preparation,
                new WebSearchChannelSettings(new ObjectMapper(),
                        new MockEnvironment().withProperty(
                                WebSearchChannelSettings.KEY_ALLOWED_WEB_SEARCH_PROVIDERS, "other"),
                        new NacosMemoryConfigs()), ragFeatureSwitch);
        WebSearchRequest request = request(true, List.of("announcement"), false);

        WebSearchResponse response = orchestrator.search(request);
        assertFalse(response.getOk());
        assertEquals("SOURCE_NOT_ALLOWED", response.getErrorCode());
        assertTrue(response.getErrorMessage().contains("未允许"));
        verifyNoInteractions(backendRouter, ragPrefetcher, hotKeywordCacheService,
                slotExtractor, queryCanonicalizer, resultNormalizer);

        WebSearchOrchestrator missingSettings = new WebSearchOrchestrator(
                backendRouter, resultNormalizer, slotExtractor, queryCanonicalizer,
                ragPrefetcher, hotKeywordCacheService, hotKeywordTtlStrategy, promptFixture.preparation,
                null, ragFeatureSwitch);
        WebSearchResponse missingSettingsResponse = missingSettings.search(request);
        assertFalse(missingSettingsResponse.getOk());
        assertEquals("SOURCE_NOT_ALLOWED", missingSettingsResponse.getErrorCode());
        verifyNoInteractions(backendRouter, ragPrefetcher, hotKeywordCacheService,
                slotExtractor, queryCanonicalizer, resultNormalizer);
    }

    @Test
    void searchShouldNotShareHotCacheAcrossSkipRagPrefetchOrDocTypeChoices() {
        stubSuccessfulSearch();
        Map<String, WebSearchResponse> cache = new HashMap<>();
        when(hotKeywordCacheService.findCluster(anyString(), anyString()))
                .thenAnswer(invocation -> {
                    WebSearchResponse cached = cache.get(invocation.getArgument(0, String.class));
                    return cached == null ? null
                            : new HotKeywordCacheService.HotKeywordCacheResult(true, cached, 60);
                });
        when(hotKeywordCacheService.shouldFormHotCluster(anyString(), anyString(), any(), any()))
                .thenReturn(true);
        when(hotKeywordTtlStrategy.computeTtl(eq("canonical"), eq("finance"),
                any(HotKeywordTtlStrategy.SlotResult.class))).thenReturn(60L);
        doAnswer(invocation -> {
            cache.put(invocation.getArgument(0, String.class),
                    invocation.getArgument(5, WebSearchResponse.class));
            return null;
        }).when(hotKeywordCacheService).writeCluster(
                anyString(), anyString(), anyString(), anyString(), anyString(),
                any(WebSearchResponse.class), anyLong());

        // 1. 开启 RAG 预查且选择公告：写入公告摘要缓存
        when(ragPrefetcher.prefetch(eq("茅台"), eq("finance"), eq("standard"), eq(List.of("announcement"))))
                .thenReturn(new RagPrefetcher.RagPrefetchResult(true, 0.9f, "公告摘要", null));
        WebSearchRequest announcementRequest = request(true, List.of("announcement"), false)
                .toBuilder().setSkipHotCache(false).build();
        WebSearchResponse announcementResponse = orchestrator.search(announcementRequest);
        assertTrue(announcementResponse.getOk());
        assertTrue(announcementResponse.getRagPrefetch().getUsed());
        assertEquals("公告摘要", announcementResponse.getRagPrefetch().getRagSummary());

        // 2. 关闭 RAG 预查（skipRagPrefetch=true）：不得命中公告缓存，也不得返回公告摘要
        clearInvocations(ragPrefetcher);
        WebSearchRequest skipPrefetchRequest = request(true, List.of("announcement"), true)
                .toBuilder().setSkipHotCache(false).build();
        WebSearchResponse skipPrefetchResponse = orchestrator.search(skipPrefetchRequest);
        assertTrue(skipPrefetchResponse.getOk());
        assertFalse(skipPrefetchResponse.getRagPrefetch().getUsed());
        assertEquals("", skipPrefetchResponse.getRagPrefetch().getRagSummary());
        verifyNoInteractions(ragPrefetcher);

        // 3. 只选研报：不得命中公告缓存，自己执行研报预查并返回研报摘要
        clearInvocations(ragPrefetcher);
        when(ragPrefetcher.prefetch(eq("茅台"), eq("finance"), eq("standard"),
                eq(List.of("research_report"))))
                .thenReturn(new RagPrefetcher.RagPrefetchResult(true, 0.5f, "研报摘要", null));
        WebSearchRequest researchRequest = request(true, List.of("research_report"), false)
                .toBuilder().setSkipHotCache(false).build();
        WebSearchResponse researchResponse = orchestrator.search(researchRequest);
        assertTrue(researchResponse.getOk());
        assertTrue(researchResponse.getRagPrefetch().getUsed());
        assertEquals("研报摘要", researchResponse.getRagPrefetch().getRagSummary());
        assertNotEquals("公告摘要", researchResponse.getRagPrefetch().getRagSummary());
        verify(ragPrefetcher).prefetch(eq("茅台"), eq("finance"), eq("standard"),
                eq(List.of("research_report")));
    }

    @Test
    void searchShouldPrefetchWithDocTypesWhenAllowed() {
        stubSuccessfulSearch();
        List<String> docTypes = List.of("announcement", "research_report");
        when(ragPrefetcher.prefetch(eq("茅台"), eq("finance"), eq("standard"), eq(docTypes)))
                .thenReturn(RagPrefetcher.RagPrefetchResult.noHit());

        WebSearchResponse response = orchestrator.search(request(true, docTypes, false));

        assertTrue(response.getOk());
        verify(ragPrefetcher).prefetch(eq("茅台"), eq("finance"), eq("standard"), eq(docTypes));
        verify(backendRouter).resolve(any(WebSearchRequest.class));
    }

    @Test
    void searchShouldSkipPrefetchWhenRagPrefetchDocTypesEmpty() {
        stubSuccessfulSearch();

        WebSearchResponse response = orchestrator.search(request(true, List.of(), false));

        assertTrue(response.getOk());
        verifyNoInteractions(ragPrefetcher);
        verify(backendRouter).resolve(any(WebSearchRequest.class));
    }

    @Test
    void searchShouldSkipPrefetchWhenSkipRagPrefetchTrueEvenWithDocTypes() {
        stubSuccessfulSearch();

        WebSearchResponse response = orchestrator.search(request(true, List.of("announcement"), true));

        assertTrue(response.getOk());
        verifyNoInteractions(ragPrefetcher);
        verify(backendRouter).resolve(any(WebSearchRequest.class));
    }

    @Test
    void searchShouldSkipPrefetchWhenKnowledgeBaseFullyClosed() {
        stubSuccessfulSearch();
        orchestrator = orchestratorWith(closedSwitch(null));

        WebSearchResponse response = orchestrator.search(request(true, List.of("announcement"), false));

        assertTrue(response.getOk());
        assertFalse(response.getRagPrefetch().getUsed());
        // 完全关闭：即使请求要求预查也不访问向量库
        verifyNoInteractions(ragPrefetcher);
        verify(backendRouter).resolve(any(WebSearchRequest.class));
    }

    @Test
    void searchShouldPrefetchForAllowlistedUserWhenFeatureDisabled() {
        stubSuccessfulSearch();
        orchestrator = orchestratorWith(closedSwitch("42"));
        when(ragPrefetcher.prefetch(eq("茅台"), eq("finance"), eq("standard"), eq(List.of("announcement"))))
                .thenReturn(RagPrefetcher.RagPrefetchResult.noHit());

        WebSearchRequest allowlisted = request(true, List.of("announcement"), false).toBuilder()
                .setUserId("42")
                .build();
        WebSearchResponse allowlistedResponse = orchestrator.search(allowlisted);
        assertTrue(allowlistedResponse.getOk());
        verify(ragPrefetcher).prefetch(eq("茅台"), eq("finance"), eq("standard"), eq(List.of("announcement")));

        // 非白名单账号：跳过预查
        clearInvocations(ragPrefetcher);
        WebSearchRequest otherUser = request(true, List.of("announcement"), false).toBuilder()
                .setUserId("99")
                .build();
        WebSearchResponse otherResponse = orchestrator.search(otherUser);
        assertTrue(otherResponse.getOk());
        assertFalse(otherResponse.getRagPrefetch().getUsed());
        verifyNoInteractions(ragPrefetcher);

        // user_id 为空且总开关关闭：同样跳过
        clearInvocations(ragPrefetcher);
        WebSearchResponse anonymousResponse = orchestrator.search(request(true, List.of("announcement"), false));
        assertTrue(anonymousResponse.getOk());
        verifyNoInteractions(ragPrefetcher);
    }

    @Test
    void searchShouldPrefetchAnyUserWhenFeatureEnabled() {
        stubSuccessfulSearch();
        when(ragPrefetcher.prefetch(eq("茅台"), eq("finance"), eq("standard"), eq(List.of("announcement"))))
                .thenReturn(RagPrefetcher.RagPrefetchResult.noHit());

        WebSearchRequest withUser = request(true, List.of("announcement"), false).toBuilder()
                .setUserId("anyone")
                .build();
        WebSearchResponse response = orchestrator.search(withUser);

        assertTrue(response.getOk());
        verify(ragPrefetcher).prefetch(eq("茅台"), eq("finance"), eq("standard"), eq(List.of("announcement")));
    }

    @Test
    void searchShouldUseDifferentCacheKeysForAllowedAndBlockedUsers() {
        stubSuccessfulSearch();
        // 总开关关闭、白名单只有 42：用户 42 放行预查、用户 99 不放行，两人查同一查询
        orchestrator = orchestratorWith(closedSwitch("42"));
        when(ragPrefetcher.prefetch(eq("茅台"), eq("finance"), eq("standard"), eq(List.of("announcement"))))
                .thenReturn(RagPrefetcher.RagPrefetchResult.noHit());

        // 白名单用户搜两次：同一查询、同一用户 → 两次 cacheKey 相同，第二次才能命中第一次写入的缓存
        WebSearchRequest allowedFirst = request(true, List.of("announcement"), false).toBuilder()
                .setSkipHotCache(false).setUserId("42").build();
        WebSearchRequest allowedSecond = request(true, List.of("announcement"), false).toBuilder()
                .setSkipHotCache(false).setUserId("42").build();
        orchestrator.search(allowedFirst);
        orchestrator.search(allowedSecond);

        // 未放行用户搜同一查询：缓存键必须不同，不能复用放行用户的预查结果缓存
        WebSearchRequest blocked = request(true, List.of("announcement"), false).toBuilder()
                .setSkipHotCache(false).setUserId("99").build();
        orchestrator.search(blocked);

        ArgumentCaptor<String> keyCaptor = ArgumentCaptor.forClass(String.class);
        verify(hotKeywordCacheService, times(3)).findCluster(keyCaptor.capture(), eq("茅台"));
        assertEquals(keyCaptor.getAllValues().get(0), keyCaptor.getAllValues().get(1));
        assertNotEquals(keyCaptor.getAllValues().get(0), keyCaptor.getAllValues().get(2));
        // 差异就来自缓存键里的放行标记
        assertTrue(keyCaptor.getAllValues().get(0).contains("rag_prefetch_allowed=true"));
        assertTrue(keyCaptor.getAllValues().get(2).contains("rag_prefetch_allowed=false"));
    }

    @Test
    void searchShouldKeepSameCacheKeyAcrossUsersWhenKnowledgeBaseFullyClosed() {
        stubSuccessfulSearch();
        // 知识库完全关闭（总开关关闭且白名单为空）：所有用户的放行标记相同，
        // 缓存键不因用户不同而变化，与「没有知识库参与」的查询原有缓存行为一致
        orchestrator = orchestratorWith(closedSwitch(null));

        WebSearchRequest first = request(true, List.of("announcement"), false).toBuilder()
                .setSkipHotCache(false).setUserId("42").build();
        WebSearchRequest second = request(true, List.of("announcement"), false).toBuilder()
                .setSkipHotCache(false).setUserId("99").build();
        orchestrator.search(first);
        orchestrator.search(second);

        ArgumentCaptor<String> keyCaptor = ArgumentCaptor.forClass(String.class);
        verify(hotKeywordCacheService, times(2)).findCluster(keyCaptor.capture(), eq("茅台"));
        assertEquals(keyCaptor.getAllValues().get(0), keyCaptor.getAllValues().get(1));
        assertTrue(keyCaptor.getAllValues().get(0).contains("rag_prefetch_allowed=false"));
        verifyNoInteractions(ragPrefetcher);
    }

    private void stubSuccessfulSearch() {
        when(slotExtractor.extract(anyString()))
                .thenReturn(new SlotExtractor.SlotResult("", "", "", List.of(), ""));
        when(queryCanonicalizer.canonicalize(anyString(), any(SlotExtractor.SlotResult.class)))
                .thenReturn("canonical");
        when(slotExtractor.computeSlotSignature(any(SlotExtractor.SlotResult.class))).thenReturn("sig");
        when(slotExtractor.computeTimeBucket(any(SlotExtractor.SlotResult.class))).thenReturn("bucket");

        SearchBackend backend = mock(SearchBackend.class);
        when(backend.search(any(WebSearchExecutionContext.class))).thenReturn(new BackendSearchResult(
                List.of(), null, List.of(),
                new BackendMeta("perplexity", "standard", 1, "茅台"),
                true, "", "", 1));
        WebSearchExecutionContext context = new WebSearchExecutionContext(
                request(false, List.of(), false), "perplexity", "finance", "standard",
                5, "", List.of(), List.of(), null, null);
        when(backendRouter.resolve(any(WebSearchRequest.class)))
                .thenReturn(new BackendRouter.ResolvedBackend(backend, null, context));
        when(resultNormalizer.normalize(any(BackendSearchResult.class), any(WebSearchRequest.class)))
                .thenReturn(WebSearchResponse.newBuilder().setOk(true).build());
    }

    private WebSearchRequest request(boolean allowed, List<String> docTypes, boolean skipRagPrefetch) {
        WebSearchRequest.Builder builder = promptFixture.request("茅台").toBuilder()
                .setScene("finance")
                .setBackend("perplexity")
                .setStrength("standard")
                .setSkipHotCache(true)
                .setSkipRagPrefetch(skipRagPrefetch)
                .addAllRagPrefetchDocTypes(docTypes);
        if (allowed) {
            builder.addAllowedSources("external_info");
        }
        return builder.build();
    }
}
