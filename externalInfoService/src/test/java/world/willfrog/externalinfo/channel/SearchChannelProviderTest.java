package world.willfrog.externalinfo.channel;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.alphafrogmicro.common.config.nacos.NacosMemoryConfigs;
import world.willfrog.alphafrogmicro.externalinfo.idl.WebSearchRequest;
import world.willfrog.alphafrogmicro.externalinfo.idl.WebSearchResponse;
import world.willfrog.externalinfo.config.SearchLlmProperties;
import world.willfrog.externalinfo.config.WebSearchChannelSettings;
import world.willfrog.externalinfo.search.SearchLlmConfigResolver;
import world.willfrog.externalinfo.search.WebSearchOrchestrator;
import world.willfrog.externalinfo.service.SearchLlmLocalConfigLoader;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class SearchChannelProviderTest {

    @Test
    void discoverChannelsShouldBeAvailableWhenAllowedAndBackendConfigured() {
        NacosMemoryConfigs memory = allowedProviders("[\"external_info\"]");
        WebSearchChannelSettings settings = new WebSearchChannelSettings(
                new ObjectMapper(), new MockEnvironment(), memory);
        SearchLlmConfigResolver resolver = resolverWithProviders(
                Map.of("perplexity", provider("https://api.perplexity.ai", "secret")));
        WebSearchOrchestrator orchestrator = mock(WebSearchOrchestrator.class);

        SearchChannelProvider provider = new SearchChannelProvider(settings, resolver, orchestrator);

        assertTrue(provider.isEnabledByConfig());
        List<DynamicChannelDescriptor> channels = provider.discoverChannels();
        assertEquals(1, channels.size());
        DynamicChannelDescriptor descriptor = channels.get(0);
        assertEquals("external_info", descriptor.channelId());
        assertEquals(ChannelFamily.WEB_SEARCH, descriptor.channelFamily());
        assertEquals(ChannelScopeType.BACKEND_CHANNEL, descriptor.scopeType());
        assertEquals("外部资讯搜索", descriptor.name());
        assertTrue(descriptor.desc().contains("外部资讯"));
        assertTrue(descriptor.available());
        assertEquals("按所选搜索后端单次计费", descriptor.creditHint());
        assertEquals("allowedSearchSources", descriptor.requiredPermissionKey());
        assertEquals(0, descriptor.cost());
        assertTrue(descriptor.docTypes().isEmpty());
    }

    @Test
    void discoverChannelsShouldBeUnavailableWhenApiKeyMissing() {
        WebSearchChannelSettings settings = new WebSearchChannelSettings(
                new ObjectMapper(), new MockEnvironment(), allowedProviders("[\"external_info\"]"));
        SearchLlmConfigResolver resolver = resolverWithProviders(
                Map.of("exa", provider("https://api.exa.ai", "  ")));
        SearchChannelProvider provider = new SearchChannelProvider(
                settings, resolver, mock(WebSearchOrchestrator.class));

        DynamicChannelDescriptor descriptor = provider.discoverChannels().get(0);
        assertFalse(descriptor.available());
        assertEquals("未配置可用的搜索后端", descriptor.creditHint());
    }

    @Test
    void discoverChannelsShouldBeUnavailableWhenNotAllowed() {
        WebSearchChannelSettings settings = new WebSearchChannelSettings(
                new ObjectMapper(), new MockEnvironment(), allowedProviders("[\"other\"]"));
        SearchLlmConfigResolver resolver = resolverWithProviders(
                Map.of("exa", provider("https://api.exa.ai", "key")));
        SearchChannelProvider provider = new SearchChannelProvider(
                settings, resolver, mock(WebSearchOrchestrator.class));

        assertFalse(provider.isEnabledByConfig());
        assertFalse(provider.discoverChannels().get(0).available());
    }

    @Test
    void discoverChannelsShouldReflectHotMemoryUpdatesWithoutRebuild() {
        NacosMemoryConfigs memory = allowedProviders("[\"other\"]");
        WebSearchChannelSettings settings = new WebSearchChannelSettings(
                new ObjectMapper(), new MockEnvironment(), memory);
        SearchLlmProperties springProps = new SearchLlmProperties();
        SearchLlmLocalConfigLoader loader = new SearchLlmLocalConfigLoader(new ObjectMapper());
        ReflectionTestUtils.setField(loader, "nacosMemoryConfigs", memory);
        memory.put("search-llm.json", searchLlmJson("https://api.exa.ai", "key"));
        loader.load();
        SearchLlmConfigResolver resolver = new SearchLlmConfigResolver(springProps, loader);
        SearchChannelProvider provider = new SearchChannelProvider(
                settings, resolver, mock(WebSearchOrchestrator.class));

        assertFalse(provider.discoverChannels().get(0).available());

        // 仅更新配置中心内存快照，不重建 provider
        memory.put(WebSearchChannelSettings.DATA_ID_AGENT_LLM, json(
                "{\"agent\":{\"channels\":{\"web-search\":{\"allowed-providers\":[\"external_info\"]}}}}"));
        assertTrue(provider.discoverChannels().get(0).available());

        // 搜索后端密钥被热更新清空后也立即反映为不可用
        memory.put("search-llm.json", searchLlmJson("https://api.exa.ai", ""));
        loader.refresh();
        assertFalse(provider.discoverChannels().get(0).available());
    }

    @Test
    void discoverChannelsShouldDegradeInsteadOfThrowing() {
        WebSearchChannelSettings settings = new WebSearchChannelSettings(
                new ObjectMapper(), new MockEnvironment(), allowedProviders("[\"external_info\"]"));
        SearchLlmConfigResolver resolver = mock(SearchLlmConfigResolver.class);
        when(resolver.resolveBackendConfig(any())).thenThrow(new IllegalStateException("配置读取失败"));
        SearchChannelProvider provider = new SearchChannelProvider(
                settings, resolver, mock(WebSearchOrchestrator.class));

        List<DynamicChannelDescriptor> channels = provider.discoverChannels();
        assertEquals(1, channels.size());
        assertFalse(channels.get(0).available());
        assertEquals("未配置可用的搜索后端", channels.get(0).creditHint());
    }

    @Test
    void executeShouldRejectWhenSourceNotAllowedOrChannelMismatch() {
        WebSearchOrchestrator orchestrator = mock(WebSearchOrchestrator.class);
        SearchChannelProvider provider = new SearchChannelProvider(
                new WebSearchChannelSettings(new ObjectMapper(), new MockEnvironment(), new NacosMemoryConfigs()),
                resolverWithProviders(Map.of()), orchestrator);

        ChannelQueryResult wrongChannel = provider.execute(ChannelQueryRequest.builder()
                .channelId("other")
                .query("茅台")
                .allowedSources(List.of("external_info"))
                .build());
        assertFalse(wrongChannel.ok());
        assertEquals("SOURCE_NOT_ALLOWED", wrongChannel.errorCode());

        ChannelQueryResult missingAllowed = provider.execute(ChannelQueryRequest.builder()
                .channelId("external_info")
                .query("茅台")
                .allowedSources(List.of())
                .build());
        assertFalse(missingAllowed.ok());
        assertEquals("SOURCE_NOT_ALLOWED", missingAllowed.errorCode());

        verifyNoInteractions(orchestrator);
    }

    @Test
    void executeShouldRejectWithChannelDisabledWhenNotAllowedOrRemovedFromAllowedList() {
        NacosMemoryConfigs memory = allowedProviders("[\"other\"]");
        WebSearchChannelSettings settings = new WebSearchChannelSettings(
                new ObjectMapper(), new MockEnvironment(), memory);
        SearchLlmConfigResolver resolver = resolverWithProviders(
                Map.of("exa", provider("https://api.exa.ai", "key")));
        WebSearchOrchestrator orchestrator = mock(WebSearchOrchestrator.class);
        SearchChannelProvider provider = new SearchChannelProvider(settings, resolver, orchestrator);

        assertFalse(provider.discoverChannels().get(0).available());
        ChannelQueryResult rejected = provider.execute(validRequest());
        assertFalse(rejected.ok());
        assertEquals("CHANNEL_DISABLED", rejected.errorCode());
        verifyNoInteractions(orchestrator);

        // 先在允许清单中，发现渠道可用
        memory.put(WebSearchChannelSettings.DATA_ID_AGENT_LLM, json(
                "{\"agent\":{\"channels\":{\"web-search\":{\"allowed-providers\":[\"external_info\"]}}}}"));
        assertTrue(provider.discoverChannels().get(0).available());

        // 热更新把 external_info 从允许清单移除后，发现渠道与执行都立即拒绝
        memory.put(WebSearchChannelSettings.DATA_ID_AGENT_LLM, json(
                "{\"agent\":{\"channels\":{\"web-search\":{\"allowed-providers\":[\"other\"]}}}}"));
        assertFalse(provider.discoverChannels().get(0).available());
        ChannelQueryResult afterRemoval = provider.execute(validRequest());
        assertFalse(afterRemoval.ok());
        assertEquals("CHANNEL_DISABLED", afterRemoval.errorCode());
        verifyNoInteractions(orchestrator);
    }

    @Test
    void executeShouldMapRequestAndReturnResponse() {
        WebSearchOrchestrator orchestrator = mock(WebSearchOrchestrator.class);
        WebSearchResponse response = WebSearchResponse.newBuilder().setOk(true).setAnswer("答案").build();
        when(orchestrator.search(any(WebSearchRequest.class))).thenReturn(response);
        SearchChannelProvider provider = new SearchChannelProvider(
                new WebSearchChannelSettings(new ObjectMapper(), new MockEnvironment(), new NacosMemoryConfigs()),
                resolverWithProviders(Map.of()), orchestrator);

        byte[] runtime = new byte[]{1, 2};
        byte[] prompt = new byte[]{3, 4};
        ChannelQueryResult result = provider.execute(ChannelQueryRequest.builder()
                .channelId("external_info")
                .query("茅台")
                .scene("finance")
                .backend("perplexity")
                .strength("standard")
                .skipHotCache(true)
                .skipRagPrefetch(true)
                .timeRangeStart("2026-01-01")
                .timeRangeEnd("2026-01-31")
                .maxResults(8)
                .runId("run-1")
                .userId("user-1")
                .runtimeCallContext(runtime)
                .promptSelection(prompt)
                .allowedSources(List.of("external_info"))
                .ragPrefetchDocTypes(List.of("announcement"))
                .build());

        assertTrue(result.ok());
        assertEquals(response, result.payload());

        ArgumentCaptor<WebSearchRequest> captor = ArgumentCaptor.forClass(WebSearchRequest.class);
        verify(orchestrator).search(captor.capture());
        WebSearchRequest sent = captor.getValue();
        assertEquals("茅台", sent.getQuery());
        assertEquals("finance", sent.getScene());
        assertEquals("perplexity", sent.getBackend());
        assertEquals("standard", sent.getStrength());
        assertTrue(sent.getSkipHotCache());
        assertTrue(sent.getSkipRagPrefetch());
        assertEquals("2026-01-01", sent.getTimeRangeStart());
        assertEquals("2026-01-31", sent.getTimeRangeEnd());
        assertEquals(8, sent.getMaxResults());
        assertEquals("run-1", sent.getRunId());
        assertEquals("user-1", sent.getUserId());
        assertEquals(2, sent.getRuntimeCallContext().size());
        assertEquals(2, sent.getPromptSelection().size());
        assertEquals(List.of("external_info"), sent.getAllowedSourcesList());
        assertEquals(List.of("announcement"), sent.getRagPrefetchDocTypesList());
    }

    @Test
    void executeShouldReturnFailureWhenOrchestratorFailsOrThrows() {
        WebSearchOrchestrator orchestrator = mock(WebSearchOrchestrator.class);
        SearchChannelProvider provider = new SearchChannelProvider(
                new WebSearchChannelSettings(new ObjectMapper(), new MockEnvironment(), new NacosMemoryConfigs()),
                resolverWithProviders(Map.of()), orchestrator);

        when(orchestrator.search(any(WebSearchRequest.class))).thenReturn(
                WebSearchResponse.newBuilder().setOk(false).setErrorCode("BACKEND_FAIL")
                        .setErrorMessage("后端失败").build());
        ChannelQueryResult failed = provider.execute(validRequest());
        assertFalse(failed.ok());
        assertEquals("BACKEND_FAIL", failed.errorCode());
        assertEquals("后端失败", failed.errorMessage());

        when(orchestrator.search(any(WebSearchRequest.class))).thenThrow(new IllegalStateException("炸了"));
        ChannelQueryResult error = provider.execute(validRequest());
        assertFalse(error.ok());
        assertEquals("WEB_SEARCH_FAILED", error.errorCode());
        assertTrue(error.errorMessage().contains("炸了"));
    }

    private static ChannelQueryRequest validRequest() {
        return ChannelQueryRequest.builder()
                .channelId("external_info")
                .query("茅台")
                .allowedSources(List.of("external_info"))
                .build();
    }

    private static NacosMemoryConfigs allowedProviders(String arrayJson) {
        NacosMemoryConfigs memory = new NacosMemoryConfigs();
        memory.put(WebSearchChannelSettings.DATA_ID_AGENT_LLM, json(
                "{\"agent\":{\"channels\":{\"web-search\":{\"allowed-providers\":" + arrayJson + "}}}}"));
        return memory;
    }

    private static SearchLlmConfigResolver resolverWithProviders(Map<String, SearchLlmProperties.Provider> providers) {
        SearchLlmProperties props = new SearchLlmProperties();
        props.setProviders(providers);
        SearchLlmLocalConfigLoader loader = mock(SearchLlmLocalConfigLoader.class);
        when(loader.current()).thenReturn(Optional.empty());
        return new SearchLlmConfigResolver(props, loader);
    }

    private static SearchLlmProperties.Provider provider(String baseUrl, String apiKey) {
        SearchLlmProperties.Provider provider = new SearchLlmProperties.Provider();
        provider.setBaseUrl(baseUrl);
        provider.setApiKey(apiKey);
        return provider;
    }

    private static byte[] json(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] searchLlmJson(String baseUrl, String apiKey) {
        String text = """
                {
                  "providers": {
                    "exa": { "baseUrl": "%s", "apiKey": "%s" }
                  },
                  "features": {
                    "marketNews": {
                      "profiles": [
                        { "name": "cn", "query": "今日A股" }
                      ]
                    }
                  }
                }
                """.formatted(baseUrl, apiKey);
        return json(text);
    }
}
