package world.willfrog.externalinfo.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import world.willfrog.alphafrogmicro.externalinfo.idl.GetTodayMarketNewsRequest;
import world.willfrog.alphafrogmicro.externalinfo.idl.ListExternalChannelsRequest;
import world.willfrog.alphafrogmicro.externalinfo.idl.ListExternalChannelsResponse;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagIngestChunk;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagIngestRpcRequest;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagIngestRpcResponse;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagReadDocumentRpcRequest;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagReadDocumentRpcResponse;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagReconcileRpcRequest;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagReconcileRpcResponse;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagRecordListRpcRequest;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagRecordListRpcResponse;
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
import world.willfrog.externalinfo.config.RagQdrantSettings;
import world.willfrog.externalinfo.ingestion.RagErrorCodes;
import world.willfrog.externalinfo.ingestion.RagOperationException;
import world.willfrog.externalinfo.ingestion.db.RagRecordListRequest;
import world.willfrog.externalinfo.ingestion.db.RagRecordService;
import world.willfrog.externalinfo.ingestion.oss.OssUploadService;
import world.willfrog.externalinfo.ingestion.qdrant.QdrantService;
import world.willfrog.externalinfo.ingestion.qdrant.RagIngestRequest;
import world.willfrog.externalinfo.reconciliation.RagReconcileService;
import world.willfrog.externalinfo.retrieval.QdrantClientProvider;
import world.willfrog.externalinfo.retrieval.VectorStoreUnavailableException;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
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

    @Mock
    private QdrantService qdrantService;

    @Mock
    private OssUploadService ossUploadService;

    @Mock
    private RagReconcileService ragReconcileService;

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
                null, null, ragRecordService, null, null, null, null);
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
                null, null, ragRecordService, null, new ChannelCatalogRegistry(List.of()), null, null);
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
                null, null, ragRecordService, null, registry, properties, null);
    }

    /** 携带全部知识库依赖的服务，用于 ragIngest / ragReadDocument / ragReconcile 测试。 */
    private ExternalInfoDubboServiceImpl newRagService() {
        return new ExternalInfoDubboServiceImpl(
                marketNewsService, ragSearchService, webSearchOrchestrator,
                qdrantService, ossUploadService, ragRecordService, new ObjectMapper(),
                null, null, ragReconcileService);
    }

    // ── ragIngest：状态码与错误码如实上报 ──────────────────────

    @Test
    void ragIngest_shouldReturn400AndErrorCodeWhenDocIdBlank() {
        ExternalInfoDubboServiceImpl service = newRagService();

        RagIngestRpcResponse response = service.ragIngest(RagIngestRpcRequest.newBuilder()
                .setDocId("  ")
                .build());

        assertEquals(400, response.getHttpStatus());
        assertEquals(RagErrorCodes.INVALID_REQUEST, response.getErrorCode());
        assertFalse(response.getError().isEmpty());
        verifyNoInteractions(qdrantService);
    }

    @Test
    void ragIngest_shouldReturn400AndErrorCodeWhenMetadataJsonInvalid() {
        ExternalInfoDubboServiceImpl service = newRagService();

        RagIngestRpcResponse response = service.ragIngest(RagIngestRpcRequest.newBuilder()
                .setDocId("ann_1")
                .addChunks(RagIngestChunk.newBuilder()
                        .setText("片段")
                        .addAllEmbedding(List.of(0.1, 0.2))
                        .setMetadataJson("{不是 json")
                        .build())
                .build());

        assertEquals(400, response.getHttpStatus());
        assertEquals(RagErrorCodes.INVALID_REQUEST, response.getErrorCode());
        verifyNoInteractions(qdrantService);
    }

    @Test
    void ragIngest_shouldUpsertAndReturn200WithDocId() {
        ExternalInfoDubboServiceImpl service = newRagService();
        when(qdrantService.upsert(any(RagIngestRequest.class))).thenReturn(2);

        RagIngestRpcResponse response = service.ragIngest(RagIngestRpcRequest.newBuilder()
                .setDocId("ann_7")
                .setDocType("announcement")
                .addChunks(RagIngestChunk.newBuilder()
                        .setText("第一段")
                        .addAllEmbedding(List.of(0.1, 0.2))
                        .setMetadataJson("{\"docId\":\"ann_7\"}")
                        .build())
                .addChunks(RagIngestChunk.newBuilder()
                        .setText("第二段")
                        .addAllEmbedding(List.of(0.3, 0.4))
                        .build())
                .build());

        assertEquals(200, response.getHttpStatus());
        assertEquals("ann_7", response.getDocId());
        assertEquals(2, response.getUpserted());
        assertEquals("", response.getErrorCode());

        ArgumentCaptor<RagIngestRequest> captor = ArgumentCaptor.forClass(RagIngestRequest.class);
        verify(qdrantService).upsert(captor.capture());
        RagIngestRequest sent = captor.getValue();
        assertEquals("ann_7", sent.getDocId());
        assertEquals("announcement", sent.getDocType());
        assertEquals(2, sent.getChunks().size());
        assertEquals(List.of(0.1, 0.2), sent.getChunks().get(0).getEmbedding());
        assertEquals("第一段", sent.getChunks().get(0).getText());
        assertEquals("ann_7", sent.getChunks().get(0).getMetadata().get("docId"));
    }

    @Test
    void ragIngest_shouldMapRagOperationExceptionToHttpStatusAndErrorCode() {
        ExternalInfoDubboServiceImpl service = newRagService();
        when(qdrantService.upsert(any(RagIngestRequest.class))).thenThrow(
                new RagOperationException(RagErrorCodes.VECTOR_STORE_UNAVAILABLE, 502, "向量库写入失败"));

        RagIngestRpcResponse response = service.ragIngest(RagIngestRpcRequest.newBuilder()
                .setDocId("ann_7")
                .addChunks(RagIngestChunk.newBuilder()
                        .setText("片段")
                        .addAllEmbedding(List.of(0.1))
                        .build())
                .build());

        assertEquals(502, response.getHttpStatus());
        assertEquals(RagErrorCodes.VECTOR_STORE_UNAVAILABLE, response.getErrorCode());
        assertEquals("ann_7", response.getDocId());
        assertTrue(response.getError().contains("向量库写入失败"));
    }

    @Test
    void ragIngest_shouldReturn502WriteIncompleteWhenUpsertedLessThanChunks() {
        ExternalInfoDubboServiceImpl service = newRagService();
        when(qdrantService.upsert(any(RagIngestRequest.class))).thenReturn(1);

        RagIngestRpcResponse response = service.ragIngest(RagIngestRpcRequest.newBuilder()
                .setDocId("ann_7")
                .addChunks(RagIngestChunk.newBuilder().setText("第一段").addAllEmbedding(List.of(0.1)).build())
                .addChunks(RagIngestChunk.newBuilder().setText("第二段").addAllEmbedding(List.of(0.2)).build())
                .build());

        assertEquals(502, response.getHttpStatus());
        assertEquals(RagErrorCodes.VECTOR_STORE_WRITE_INCOMPLETE, response.getErrorCode());
        assertEquals(1, response.getUpserted());
        assertTrue(response.getError().contains("requested 2 chunks but upserted 1"));
    }

    @Test
    void ragIngest_shouldReturn500OnUnexpectedFailure() {
        ExternalInfoDubboServiceImpl service = newRagService();
        when(qdrantService.upsert(any(RagIngestRequest.class)))
                .thenThrow(new IllegalStateException("意外错误"));

        RagIngestRpcResponse response = service.ragIngest(RagIngestRpcRequest.newBuilder()
                .setDocId("ann_7")
                .addChunks(RagIngestChunk.newBuilder().setText("片段").addAllEmbedding(List.of(0.1)).build())
                .build());

        assertEquals(500, response.getHttpStatus());
        assertEquals(RagErrorCodes.INTERNAL, response.getErrorCode());
        assertTrue(response.getError().contains("意外错误"));
    }

    @Test
    void ragIngest_shouldReturn502VectorStoreUnavailableWhenProviderInCooldown() {
        // 真实 QdrantService + 冷却期内抛向量库不可用异常的客户端提供者，
        // 验证完整 Dubbo 写入入口链路：最终按 502 + VECTOR_STORE_UNAVAILABLE 返回，不再落 500 INTERNAL
        QdrantClientProvider provider = mock(QdrantClientProvider.class);
        when(provider.get()).thenThrow(
                new VectorStoreUnavailableException("上次建集合失败，30 秒后重试: h1:6334:coll:2"));
        QdrantService realQdrant = new QdrantService(
                new RagQdrantSettings("127.0.0.1", 6334, 6333, "test_collection", 2),
                provider, new ObjectMapper());
        ExternalInfoDubboServiceImpl service = new ExternalInfoDubboServiceImpl(
                marketNewsService, ragSearchService, webSearchOrchestrator,
                realQdrant, ossUploadService, ragRecordService, new ObjectMapper(),
                null, null, ragReconcileService);

        // 切片向量长度与集合维度一致（各 2），保证异常只来自建集合冷却判断
        RagIngestRpcResponse response = service.ragIngest(RagIngestRpcRequest.newBuilder()
                .setDocId("ann_7")
                .addChunks(RagIngestChunk.newBuilder()
                        .setText("片段")
                        .addAllEmbedding(List.of(0.1, 0.2))
                        .build())
                .build());

        assertEquals(502, response.getHttpStatus());
        assertEquals(RagErrorCodes.VECTOR_STORE_UNAVAILABLE, response.getErrorCode());
        assertEquals("ann_7", response.getDocId());
        assertTrue(response.getError().contains("上次建集合失败"));
    }

    // ── ragListUnprocessed：stage 透传与 records_json 键名契约 ─

    @Test
    void ragListUnprocessed_shouldPassStageAndReturnColumnKeyRecordsJson() throws Exception {
        ExternalInfoDubboServiceImpl service = newRagService();
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("id", 7L);
        record.put("ts_code", "600519.SH");
        record.put("ann_date", 1710460800000L);
        record.put("title", "年报");
        record.put("url", "https://example/a.pdf");
        record.put("oss_url", "alphafrog-rag/ann/600519.SH/20240315_年报.md");
        when(ragRecordService.findUnprocessed(any(RagRecordListRequest.class)))
                .thenReturn(List.of(record));

        RagRecordListRpcResponse response = service.ragListUnprocessed(RagRecordListRpcRequest.newBuilder()
                .setDocType("announcement")
                .setStage("uploaded")
                .setLimit(10)
                .build());

        assertEquals(200, response.getHttpStatus());
        assertEquals(1, response.getCount());
        var recordsNode = new ObjectMapper().readTree(response.getRecordsJson());
        assertEquals("600519.SH", recordsNode.get(0).get("ts_code").asText());
        assertEquals("alphafrog-rag/ann/600519.SH/20240315_年报.md", recordsNode.get(0).get("oss_url").asText());
        // 契约是原表列名（snake_case），入库脚本按这些键读取
        assertTrue(recordsNode.get(0).has("oss_url"));
        assertFalse(recordsNode.get(0).has("ossUrl"));

        ArgumentCaptor<RagRecordListRequest> captor = ArgumentCaptor.forClass(RagRecordListRequest.class);
        verify(ragRecordService).findUnprocessed(captor.capture());
        assertEquals("uploaded", captor.getValue().getStage());
        assertEquals(10, captor.getValue().getLimit());
    }

    @Test
    void ragListUnprocessed_shouldReturn400WhenStageUnsupported() {
        ExternalInfoDubboServiceImpl service = newRagService();
        when(ragRecordService.findUnprocessed(any(RagRecordListRequest.class)))
                .thenThrow(new IllegalArgumentException("stage 只支持 pending 或 uploaded"));

        RagRecordListRpcResponse response = service.ragListUnprocessed(RagRecordListRpcRequest.newBuilder()
                .setDocType("announcement")
                .setStage("done")
                .build());

        assertEquals(400, response.getHttpStatus());
        assertTrue(response.getError().contains("stage"));
    }

    // ── ragReadDocument：读原文 ────────────────────────────────

    @Test
    void ragReadDocument_shouldReturn400WhenOssKeyMissing() {
        ExternalInfoDubboServiceImpl service = newRagService();

        RagReadDocumentRpcResponse response = service.ragReadDocument(RagReadDocumentRpcRequest.newBuilder()
                .setOssKey("  ")
                .build());

        assertEquals(400, response.getHttpStatus());
        assertEquals(RagErrorCodes.INVALID_REQUEST, response.getErrorCode());
        verifyNoInteractions(ossUploadService);
    }

    @Test
    void ragReadDocument_shouldReturnWindowContent() {
        ExternalInfoDubboServiceImpl service = newRagService();
        when(ossUploadService.readObject("alphafrog-rag/ann/a.md", 10, 100))
                .thenReturn(new OssUploadService.OssReadResult("内容片段", 10, 30, 100, true));

        RagReadDocumentRpcResponse response = service.ragReadDocument(RagReadDocumentRpcRequest.newBuilder()
                .setOssKey("alphafrog-rag/ann/a.md")
                .setOffset(10)
                .setLimit(100)
                .build());

        assertEquals(200, response.getHttpStatus());
        assertEquals("内容片段", response.getContent());
        assertEquals(10, response.getOffset());
        assertEquals(30, response.getNextOffset());
        assertEquals(100, response.getTotalLength());
        assertTrue(response.getTruncated());
    }

    @Test
    void ragReadDocument_shouldMapDocumentNotFound() {
        ExternalInfoDubboServiceImpl service = newRagService();
        when(ossUploadService.readObject("alphafrog-rag/ann/gone.md", 0, 0)).thenThrow(
                new RagOperationException(RagErrorCodes.DOCUMENT_NOT_FOUND, 404, "对象不存在"));

        RagReadDocumentRpcResponse response = service.ragReadDocument(RagReadDocumentRpcRequest.newBuilder()
                .setOssKey("alphafrog-rag/ann/gone.md")
                .build());

        assertEquals(404, response.getHttpStatus());
        assertEquals(RagErrorCodes.DOCUMENT_NOT_FOUND, response.getErrorCode());
        assertTrue(response.getError().contains("对象不存在"));
    }

    @Test
    void ragReadDocument_shouldReturn500OnUnexpectedFailure() {
        ExternalInfoDubboServiceImpl service = newRagService();
        when(ossUploadService.readObject("alphafrog-rag/ann/a.md", 0, 0))
                .thenThrow(new IllegalStateException("意外错误"));

        RagReadDocumentRpcResponse response = service.ragReadDocument(RagReadDocumentRpcRequest.newBuilder()
                .setOssKey("alphafrog-rag/ann/a.md")
                .build());

        assertEquals(500, response.getHttpStatus());
        assertEquals(RagErrorCodes.INTERNAL, response.getErrorCode());
    }

    // ── ragReconcile：对账 ─────────────────────────────────────

    @Test
    void ragReconcile_shouldReturnReportOnSuccess() {
        ExternalInfoDubboServiceImpl service = newRagService();
        RagReconcileRpcResponse report = RagReconcileRpcResponse.newBuilder()
                .setHttpStatus(200)
                .setVectorTotalPoints(42)
                .putVectorPointsByDocType("announcement", 30)
                .build();
        when(ragReconcileService.reconcile()).thenReturn(report);

        RagReconcileRpcResponse response = service.ragReconcile(RagReconcileRpcRequest.newBuilder().build());

        assertEquals(200, response.getHttpStatus());
        assertEquals(42, response.getVectorTotalPoints());
        assertEquals(30, response.getVectorPointsByDocTypeOrThrow("announcement"));
    }

    @Test
    void ragReconcile_shouldReturn500WhenReconcileFails() {
        ExternalInfoDubboServiceImpl service = newRagService();
        when(ragReconcileService.reconcile()).thenThrow(new IllegalStateException("向量库不可用"));

        RagReconcileRpcResponse response = service.ragReconcile(RagReconcileRpcRequest.newBuilder().build());

        assertEquals(500, response.getHttpStatus());
        assertTrue(response.getError().contains("向量库不可用"));
    }

    @Test
    void ragReconcile_shouldReturn500WhenServiceMissing() {
        // 旧 7 参构造没有对账服务：按 500 返回而不是抛异常
        ExternalInfoDubboServiceImpl service = new ExternalInfoDubboServiceImpl(
                marketNewsService, ragSearchService, webSearchOrchestrator,
                null, null, null, null);

        RagReconcileRpcResponse response = service.ragReconcile(RagReconcileRpcRequest.newBuilder().build());

        assertEquals(500, response.getHttpStatus());
        assertTrue(response.getError().contains("reconcile service unavailable"));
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
