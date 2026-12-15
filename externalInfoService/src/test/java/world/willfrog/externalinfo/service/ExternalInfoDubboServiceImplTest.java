package world.willfrog.externalinfo.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import world.willfrog.alphafrogmicro.externalinfo.idl.GetTodayMarketNewsRequest;
import world.willfrog.alphafrogmicro.externalinfo.idl.ListExternalChannelsRequest;
import world.willfrog.alphafrogmicro.externalinfo.idl.ListExternalChannelsResponse;
import world.willfrog.alphafrogmicro.externalinfo.idl.ResolveDocumentSourceRequest;
import world.willfrog.alphafrogmicro.externalinfo.idl.ResolveDocumentSourceResponse;
import world.willfrog.externalinfo.channel.ChannelCatalogRegistry;
import world.willfrog.externalinfo.channel.ChannelFamily;
import world.willfrog.externalinfo.channel.ChannelQueryRequest;
import world.willfrog.externalinfo.channel.ChannelQueryResult;
import world.willfrog.externalinfo.channel.ChannelScopeType;
import world.willfrog.externalinfo.channel.DynamicChannelDescriptor;
import world.willfrog.externalinfo.channel.InformationChannelProvider;
import world.willfrog.externalinfo.config.DocumentSourceProperties;
import world.willfrog.externalinfo.ingestion.db.RagRecordService;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ExternalInfoDubboServiceImplTest {

    @Mock
    private MarketNewsService marketNewsService;

    @Mock
    private world.willfrog.externalinfo.retrieval.RagSearchServiceImpl ragSearchService;

    @Mock
    private world.willfrog.externalinfo.search.WebSearchOrchestrator webSearchOrchestrator;

    @Mock
    private RagRecordService ragRecordService;

    @Test
    void getTodayMarketNews_shouldDelegateAndMapResponse() {
        ExternalInfoDubboServiceImpl service = new ExternalInfoDubboServiceImpl(
                marketNewsService, ragSearchService, webSearchOrchestrator,
                null, null, null, null);

        when(marketNewsService.getTodayMarketNews(org.mockito.ArgumentMatchers.any())).thenReturn(
                new MarketNewsService.MarketNewsResult(
                        List.of(new MarketNewsService.MarketNewsItem(
                                "news-1",
                                "2026-02-26T09:00:00+08:00",
                                "沪深300高开",
                                "sina.com.cn",
                                "market",
                                "https://finance.sina.com.cn/example"
                        )),
                        "2026-02-26T09:01:00+08:00",
                        "exa"
                )
        );

        var response = service.getTodayMarketNews(GetTodayMarketNewsRequest.newBuilder()
                .setLimit(8)
                .setProvider("exa")
                .addLanguages("zh")
                .setStartPublishedDate("2026-02-26T00:00:00+08:00")
                .setEndPublishedDate("2026-02-26T23:59:59+08:00")
                .build());

        assertEquals("exa", response.getProvider());
        assertEquals("2026-02-26T09:01:00+08:00", response.getUpdatedAt());
        assertEquals(1, response.getDataCount());
        assertEquals("news-1", response.getData(0).getId());
        assertEquals("沪深300高开", response.getData(0).getTitle());

        verify(marketNewsService).getTodayMarketNews(argThat(query ->
                "exa".equals(query.provider())
                        && query.limit() == 8
                        && List.of("zh").equals(query.languages())
                        && "2026-02-26T00:00:00+08:00".equals(query.startPublishedDate())
                        && "2026-02-26T23:59:59+08:00".equals(query.endPublishedDate())
                        && query.tickers().isEmpty()
                        && query.tags().isEmpty()
        ));
    }

    @Test
    void getTodayMarketNews_shouldPassTickersAndTags() {
        ExternalInfoDubboServiceImpl service = new ExternalInfoDubboServiceImpl(
                marketNewsService, ragSearchService, webSearchOrchestrator,
                null, null, null, null);
        when(marketNewsService.getTodayMarketNews(org.mockito.ArgumentMatchers.any())).thenReturn(
                new MarketNewsService.MarketNewsResult(List.of(), "", "local_us_market_news"));

        service.getTodayMarketNews(GetTodayMarketNewsRequest.newBuilder()
                .addTickers("AAPL.US")
                .addTags("EARNINGS")
                .setLimit(5)
                .build());

        verify(marketNewsService).getTodayMarketNews(argThat(query ->
                List.of("AAPL.US").equals(query.tickers())
                        && List.of("EARNINGS").equals(query.tags())
                        && query.limit() == 5
        ));
    }

    @Test
    void listExternalChannels_shouldReturnAllAndMapFields() {
        ChannelCatalogRegistry registry = new ChannelCatalogRegistry(List.of(
                stubProvider(ChannelFamily.WEB_SEARCH, new DynamicChannelDescriptor(
                        "external_info", ChannelFamily.WEB_SEARCH, ChannelScopeType.BACKEND_CHANNEL,
                        "外部资讯搜索", "通过外部资讯服务检索公开网页资讯", true,
                        "按所选搜索后端单次计费", "allowedSearchSources", 0, List.of())),
                stubProvider(ChannelFamily.KNOWLEDGE_BASE, new DynamicChannelDescriptor(
                        "announcement", ChannelFamily.KNOWLEDGE_BASE, ChannelScopeType.DOC_TYPE,
                        "上市公司公告", "沪深港公告原文", true,
                        "按文档类型单次检索计费", "allowedRetrievalSources", 5, List.of("announcement")))
        ));
        ExternalInfoDubboServiceImpl service = newService(registry, configuredProperties());

        ListExternalChannelsResponse response = service.listExternalChannels(
                ListExternalChannelsRequest.newBuilder().build());

        assertEquals(2, response.getChannelsCount());
        var first = response.getChannels(0);
        assertEquals("external_info", first.getChannelId());
        assertEquals("WEB_SEARCH", first.getChannelFamily());
        assertEquals("backend_channel", first.getScopeType());
        assertEquals("外部资讯搜索", first.getName());
        assertEquals("通过外部资讯服务检索公开网页资讯", first.getDesc());
        assertTrue(first.getAvailable());
        assertEquals("按所选搜索后端单次计费", first.getCreditHint());
        assertEquals("allowedSearchSources", first.getRequiredPermissionKey());
        assertEquals(0, first.getCost());
        assertTrue(first.getDocTypesList().isEmpty());

        var second = response.getChannels(1);
        assertEquals("announcement", second.getChannelId());
        assertEquals("KNOWLEDGE_BASE", second.getChannelFamily());
        assertEquals("doc_type", second.getScopeType());
        assertEquals("上市公司公告", second.getName());
        assertEquals(5, second.getCost());
        assertEquals(List.of("announcement"), second.getDocTypesList());
    }

    @Test
    void listExternalChannels_shouldFilterByFamilyAndRejectUnknownFamily() {
        ChannelCatalogRegistry registry = new ChannelCatalogRegistry(List.of(
                stubProvider(ChannelFamily.WEB_SEARCH, new DynamicChannelDescriptor(
                        "external_info", ChannelFamily.WEB_SEARCH, ChannelScopeType.BACKEND_CHANNEL,
                        "外部资讯搜索", "说明", true, "", "allowedSearchSources", 0, List.of())),
                stubProvider(ChannelFamily.KNOWLEDGE_BASE, new DynamicChannelDescriptor(
                        "research_report", ChannelFamily.KNOWLEDGE_BASE, ChannelScopeType.DOC_TYPE,
                        "券商研究报告", "说明", false, "", "allowedRetrievalSources", 10,
                        List.of("research_report")))
        ));
        ExternalInfoDubboServiceImpl service = newService(registry, configuredProperties());

        ListExternalChannelsResponse web = service.listExternalChannels(
                ListExternalChannelsRequest.newBuilder().setChannelFamily("web_search").build());
        assertEquals(1, web.getChannelsCount());
        assertEquals("external_info", web.getChannels(0).getChannelId());

        ListExternalChannelsResponse kb = service.listExternalChannels(
                ListExternalChannelsRequest.newBuilder().setChannelFamily("KNOWLEDGE_BASE").build());
        assertEquals(1, kb.getChannelsCount());
        assertEquals("research_report", kb.getChannels(0).getChannelId());

        ListExternalChannelsResponse unknown = service.listExternalChannels(
                ListExternalChannelsRequest.newBuilder().setChannelFamily("not_a_family").build());
        assertEquals(0, unknown.getChannelsCount());
    }

    @Test
    void listExternalChannels_shouldNotThrowWhenProviderFails() {
        InformationChannelProvider broken = new InformationChannelProvider() {
            @Override
            public ChannelFamily family() {
                return ChannelFamily.MARKET_FEED;
            }

            @Override
            public boolean isEnabledByConfig() {
                return true;
            }

            @Override
            public List<DynamicChannelDescriptor> discoverChannels() {
                throw new IllegalStateException("探测失败");
            }

            @Override
            public ChannelQueryResult execute(ChannelQueryRequest request) {
                return ChannelQueryResult.success(null);
            }
        };
        ChannelCatalogRegistry registry = new ChannelCatalogRegistry(List.of(broken));
        ExternalInfoDubboServiceImpl service = newService(registry, configuredProperties());

        ListExternalChannelsResponse response = service.listExternalChannels(
                ListExternalChannelsRequest.newBuilder().build());
        assertEquals(0, response.getChannelsCount());

        // 单个 provider 探测失败不影响同批其他健康 provider 的渠道返回
        ChannelCatalogRegistry registryWithHealthy = new ChannelCatalogRegistry(List.of(broken,
                stubProvider(ChannelFamily.WEB_SEARCH, new DynamicChannelDescriptor(
                        "external_info", ChannelFamily.WEB_SEARCH, ChannelScopeType.BACKEND_CHANNEL,
                        "外部资讯搜索", "说明", true, "", "allowedSearchSources", 0, List.of()))));
        ExternalInfoDubboServiceImpl serviceWithHealthy = newService(registryWithHealthy, configuredProperties());
        ListExternalChannelsResponse healthyResponse = serviceWithHealthy.listExternalChannels(
                ListExternalChannelsRequest.newBuilder().build());
        assertEquals(1, healthyResponse.getChannelsCount());
        assertEquals("external_info", healthyResponse.getChannels(0).getChannelId());

        // registry 为空时同样返回空列表而不抛异常
        ExternalInfoDubboServiceImpl withoutRegistry = new ExternalInfoDubboServiceImpl(
                marketNewsService, ragSearchService, webSearchOrchestrator,
                null, null, ragRecordService, null, null, null);
        assertEquals(0, withoutRegistry.listExternalChannels(
                ListExternalChannelsRequest.newBuilder().build()).getChannelsCount());
    }

    @Test
    void listExternalChannels_shouldPropagateRegistryFailure() {
        ChannelCatalogRegistry registry = mock(ChannelCatalogRegistry.class);
        when(registry.listAllChannels()).thenThrow(new IllegalStateException("目录不可用"));
        when(registry.listChannels(ChannelFamily.WEB_SEARCH)).thenThrow(new IllegalStateException("目录不可用"));
        ExternalInfoDubboServiceImpl service = newService(registry, configuredProperties());

        IllegalStateException allError = assertThrows(IllegalStateException.class,
                () -> service.listExternalChannels(ListExternalChannelsRequest.newBuilder().build()));
        assertEquals("列表外部渠道失败", allError.getMessage());
        assertTrue(allError.getCause() instanceof IllegalStateException);

        IllegalStateException familyError = assertThrows(IllegalStateException.class,
                () -> service.listExternalChannels(
                        ListExternalChannelsRequest.newBuilder().setChannelFamily("web_search").build()));
        assertEquals("列表外部渠道失败", familyError.getMessage());
        assertTrue(familyError.getCause() instanceof IllegalStateException);
    }

    @Test
    void resolveDocumentSource_shouldPreferRecordAndFallbackToPrefix() {
        ExternalInfoDubboServiceImpl service = newService(
                new ChannelCatalogRegistry(List.of()), configuredProperties());
        String annUrl = "https://bucket.example/alphafrog-rag/ann/2024/annual.md";
        String researchUrl = "https://bucket.example/alphafrog-rag/research/2024/industry.md";

        // 数据库记录优先于前缀规则（虽然地址里含 /ann/，记录返回的是 research_report）
        when(ragRecordService.findDocTypeByOssUrl(annUrl)).thenReturn(Optional.of("research_report"));
        ResolveDocumentSourceResponse fromRecord = service.resolveDocumentSource(
                ResolveDocumentSourceRequest.newBuilder().setOssUrl(annUrl).build());
        assertEquals("research_report", fromRecord.getDocType());
        assertEquals("record", fromRecord.getResolvedBy());

        // 数据库未命中时按配置前缀推断
        when(ragRecordService.findDocTypeByOssUrl(researchUrl)).thenReturn(Optional.empty());
        ResolveDocumentSourceResponse fromPrefix = service.resolveDocumentSource(
                ResolveDocumentSourceRequest.newBuilder().setOssUrl(researchUrl).build());
        assertEquals("research_report", fromPrefix.getDocType());
        assertEquals("prefix", fromPrefix.getResolvedBy());
    }

    @Test
    void resolveDocumentSource_shouldHandleUnknownBlankAndQueryFailure() {
        ExternalInfoDubboServiceImpl service = newService(
                new ChannelCatalogRegistry(List.of()), configuredProperties());

        ResolveDocumentSourceResponse blank = service.resolveDocumentSource(
                ResolveDocumentSourceRequest.newBuilder().setOssUrl("  ").build());
        assertEquals("", blank.getDocType());
        assertEquals("", blank.getResolvedBy());
        verifyNoInteractions(ragRecordService);

        when(ragRecordService.findDocTypeByOssUrl("https://bucket.example/other/file.md"))
                .thenReturn(Optional.empty());
        ResolveDocumentSourceResponse unknown = service.resolveDocumentSource(
                ResolveDocumentSourceRequest.newBuilder()
                        .setOssUrl("https://bucket.example/other/file.md").build());
        assertEquals("", unknown.getDocType());
        assertEquals("", unknown.getResolvedBy());

        // 数据库查询抛异常时降级为前缀推断
        when(ragRecordService.findDocTypeByOssUrl("bucket/ann/x.md"))
                .thenThrow(new IllegalStateException("数据库不可用"));
        ResolveDocumentSourceResponse fallback = service.resolveDocumentSource(
                ResolveDocumentSourceRequest.newBuilder().setOssUrl("bucket/ann/x.md").build());
        assertEquals("announcement", fallback.getDocType());
        assertEquals("prefix", fallback.getResolvedBy());
    }

    @Test
    void resolveDocumentSource_shouldUseDefaultPrefixesWhenPropertiesMissing() {
        ExternalInfoDubboServiceImpl service = new ExternalInfoDubboServiceImpl(
                marketNewsService, ragSearchService, webSearchOrchestrator,
                null, null, ragRecordService, null, new ChannelCatalogRegistry(List.of()), null);
        when(ragRecordService.findDocTypeByOssUrl("bucket/ann/x.md")).thenReturn(Optional.empty());

        ResolveDocumentSourceResponse response = service.resolveDocumentSource(
                ResolveDocumentSourceRequest.newBuilder().setOssUrl("bucket/ann/x.md").build());
        assertEquals("announcement", response.getDocType());
        assertEquals("prefix", response.getResolvedBy());
        assertFalse(response.getDocType().isEmpty());
    }

    private ExternalInfoDubboServiceImpl newService(ChannelCatalogRegistry registry,
                                                    DocumentSourceProperties properties) {
        return new ExternalInfoDubboServiceImpl(
                marketNewsService, ragSearchService, webSearchOrchestrator,
                null, null, ragRecordService, null, registry, properties);
    }

    private static DocumentSourceProperties configuredProperties() {
        DocumentSourceProperties properties = new DocumentSourceProperties();
        properties.setPrefixes(List.of(
                new DocumentSourceProperties.PrefixRule("/ann/", "announcement"),
                new DocumentSourceProperties.PrefixRule("/research/", "research_report")
        ));
        return properties;
    }

    private static InformationChannelProvider stubProvider(ChannelFamily family,
                                                           DynamicChannelDescriptor descriptor) {
        return new InformationChannelProvider() {
            @Override
            public ChannelFamily family() {
                return family;
            }

            @Override
            public boolean isEnabledByConfig() {
                return true;
            }

            @Override
            public List<DynamicChannelDescriptor> discoverChannels() {
                return List.of(descriptor);
            }

            @Override
            public ChannelQueryResult execute(ChannelQueryRequest request) {
                return ChannelQueryResult.success(null);
            }
        };
    }
}
