package world.willfrog.externalinfo.channel;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.env.MockEnvironment;
import world.willfrog.alphafrogmicro.common.config.nacos.NacosMemoryConfigs;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagSearchRequest;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagSearchResponse;
import world.willfrog.externalinfo.config.RagFeatureSwitch;
import world.willfrog.externalinfo.ingestion.RagErrorCodes;
import world.willfrog.externalinfo.ingestion.qdrant.QdrantService;
import world.willfrog.externalinfo.retrieval.RagSearchServiceImpl;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class KnowledgeBaseChannelProviderTest {

    /** 总开关打开（不完全关闭）的服务：渠道目录照常列出并探测。 */
    private static KnowledgeBaseChannelProvider provider(QdrantService qdrantService,
                                                         RagSearchServiceImpl ragSearchService) {
        return new KnowledgeBaseChannelProvider(qdrantService, ragSearchService,
                new RagFeatureSwitch(new ObjectMapper(),
                        new MockEnvironment().withProperty(RagFeatureSwitch.KEY_FEATURE_ENABLED, "true"),
                        new NacosMemoryConfigs()));
    }

    /** 知识库完全关闭（默认环境：开关关闭且白名单为空）的服务。 */
    private static KnowledgeBaseChannelProvider fullyClosedProvider(QdrantService qdrantService,
                                                                    RagSearchServiceImpl ragSearchService) {
        return new KnowledgeBaseChannelProvider(qdrantService, ragSearchService,
                new RagFeatureSwitch(new ObjectMapper(), new MockEnvironment(), new NacosMemoryConfigs()));
    }

    @Test
    void discoverChannelsShouldReflectRealtimeIndexProbe() {
        QdrantService qdrantService = mock(QdrantService.class);
        when(qdrantService.hasIndexedDocType("announcement")).thenReturn(true);
        when(qdrantService.hasIndexedDocType("research_report")).thenReturn(false);
        KnowledgeBaseChannelProvider provider = provider(
                qdrantService, mock(RagSearchServiceImpl.class));

        assertTrue(provider.isEnabledByConfig());
        assertEquals(ChannelFamily.KNOWLEDGE_BASE, provider.family());

        List<DynamicChannelDescriptor> channels = provider.discoverChannels();
        assertEquals(2, channels.size());

        DynamicChannelDescriptor announcement = channels.get(0);
        assertEquals("announcement", announcement.channelId());
        assertEquals(ChannelFamily.KNOWLEDGE_BASE, announcement.channelFamily());
        assertEquals(ChannelScopeType.DOC_TYPE, announcement.scopeType());
        assertEquals("上市公司公告", announcement.name());
        assertEquals("沪深港公告原文", announcement.desc());
        assertTrue(announcement.available());
        assertEquals("allowedRetrievalSources", announcement.requiredPermissionKey());
        assertEquals(5, announcement.cost());
        assertEquals(List.of("announcement"), announcement.docTypes());

        DynamicChannelDescriptor report = channels.get(1);
        assertEquals("research_report", report.channelId());
        assertEquals("券商研究报告", report.name());
        assertEquals("行业与公司研报", report.desc());
        assertFalse(report.available());
        assertEquals(10, report.cost());
        assertEquals(List.of("research_report"), report.docTypes());
        assertEquals("allowedRetrievalSources", report.requiredPermissionKey());
    }

    @Test
    void discoverChannelsShouldDegradeToUnavailableWhenProbeThrows() {
        QdrantService qdrantService = mock(QdrantService.class);
        when(qdrantService.hasIndexedDocType("announcement"))
                .thenThrow(new IllegalStateException("qdrant 超时"));
        when(qdrantService.hasIndexedDocType("research_report")).thenReturn(true);
        KnowledgeBaseChannelProvider provider = provider(
                qdrantService, mock(RagSearchServiceImpl.class));

        List<DynamicChannelDescriptor> channels = provider.discoverChannels();
        assertEquals(2, channels.size());
        assertFalse(channels.get(0).available());
        assertTrue(channels.get(1).available());
    }

    @Test
    void executeShouldPassDocTypesAndFiltersToRagSearch() {
        RagSearchServiceImpl ragSearchService = mock(RagSearchServiceImpl.class);
        RagSearchResponse response = RagSearchResponse.newBuilder().setTotal(0).build();
        when(ragSearchService.ragSearch(any(RagSearchRequest.class))).thenReturn(response);
        KnowledgeBaseChannelProvider provider = provider(mock(QdrantService.class), ragSearchService);

        ChannelQueryResult result = provider.execute(ChannelQueryRequest.builder()
                .channelId("announcement")
                .query("茅台年报")
                .docTypes(List.of("announcement", "research_report"))
                .tsCode("600519.SH")
                .indName("白酒")
                .topK(7)
                .build());

        assertTrue(result.ok());
        assertEquals(response, result.payload());
        ArgumentCaptor<RagSearchRequest> captor = ArgumentCaptor.forClass(RagSearchRequest.class);
        verify(ragSearchService).ragSearch(captor.capture());
        RagSearchRequest sent = captor.getValue();
        assertEquals("茅台年报", sent.getQueryText());
        assertEquals(List.of("announcement", "research_report"), sent.getDocTypesList());
        assertEquals("600519.SH", sent.getTsCode());
        assertEquals("白酒", sent.getIndName());
        assertEquals(7, sent.getTopK());
    }

    @Test
    void executeShouldFallbackToSingleDocTypeWhenDocTypesEmpty() {
        RagSearchServiceImpl ragSearchService = mock(RagSearchServiceImpl.class);
        when(ragSearchService.ragSearch(any(RagSearchRequest.class)))
                .thenReturn(RagSearchResponse.newBuilder().build());
        KnowledgeBaseChannelProvider provider = provider(mock(QdrantService.class), ragSearchService);

        provider.execute(ChannelQueryRequest.builder()
                .channelId("research_report")
                .query("行业趋势")
                .docType("research_report")
                .build());

        ArgumentCaptor<RagSearchRequest> captor = ArgumentCaptor.forClass(RagSearchRequest.class);
        verify(ragSearchService).ragSearch(captor.capture());
        assertEquals(List.of("research_report"), captor.getValue().getDocTypesList());
        assertEquals("research_report", captor.getValue().getDocType());
    }

    @Test
    void executeShouldReturnFailureWhenRagSearchThrows() {
        RagSearchServiceImpl ragSearchService = mock(RagSearchServiceImpl.class);
        when(ragSearchService.ragSearch(any(RagSearchRequest.class)))
                .thenThrow(new IllegalStateException("检索失败"));
        KnowledgeBaseChannelProvider provider = provider(mock(QdrantService.class), ragSearchService);

        ChannelQueryResult result = provider.execute(ChannelQueryRequest.builder()
                .channelId("announcement")
                .query("茅台年报")
                .build());
        assertFalse(result.ok());
        assertEquals("KNOWLEDGE_BASE_SEARCH_FAILED", result.errorCode());
        assertTrue(result.errorMessage().contains("检索失败"));
    }

    @Test
    void executeShouldRejectNullRequestWithoutCalls() {
        RagSearchServiceImpl ragSearchService = mock(RagSearchServiceImpl.class);
        KnowledgeBaseChannelProvider provider = provider(mock(QdrantService.class), ragSearchService);

        ChannelQueryResult result = provider.execute(null);
        assertFalse(result.ok());
        verifyNoInteractions(ragSearchService);
    }

    /** 总开关关闭、白名单只有 5 的服务（不完全关闭）：按请求账号逐个判断放行。 */
    private static KnowledgeBaseChannelProvider allowlistProvider(QdrantService qdrantService,
                                                                  RagSearchServiceImpl ragSearchService) {
        return new KnowledgeBaseChannelProvider(qdrantService, ragSearchService,
                new RagFeatureSwitch(new ObjectMapper(),
                        new MockEnvironment().withProperty(RagFeatureSwitch.KEY_ALLOWLIST, "5"),
                        new NacosMemoryConfigs()));
    }

    @Test
    void executeShouldRejectWhenFullyClosedWithoutTouchingSearch() {
        RagSearchServiceImpl ragSearchService = mock(RagSearchServiceImpl.class);
        KnowledgeBaseChannelProvider provider = fullyClosedProvider(
                mock(QdrantService.class), ragSearchService);

        // 完全关闭：即使请求带白名单账号也不执行检索，按功能未开放失败返回
        ChannelQueryResult result = provider.execute(ChannelQueryRequest.builder()
                .channelId("announcement")
                .query("茅台年报")
                .userId("5")
                .build());

        assertFalse(result.ok());
        assertEquals(RagErrorCodes.RAG_FEATURE_DISABLED, result.errorCode());
        assertFalse(result.errorMessage().isBlank());
        verifyNoInteractions(ragSearchService);
    }

    @Test
    void executeShouldAllowAllowlistedUserWhenFeatureDisabled() {
        RagSearchServiceImpl ragSearchService = mock(RagSearchServiceImpl.class);
        RagSearchResponse response = RagSearchResponse.newBuilder().setTotal(1).build();
        when(ragSearchService.ragSearch(any(RagSearchRequest.class))).thenReturn(response);
        KnowledgeBaseChannelProvider provider = allowlistProvider(mock(QdrantService.class), ragSearchService);

        // 总开关关闭但账号在白名单：放行执行，检索成功包成成功结果
        ChannelQueryResult result = provider.execute(ChannelQueryRequest.builder()
                .channelId("announcement")
                .query("茅台年报")
                .userId("5")
                .build());

        assertTrue(result.ok());
        assertEquals(response, result.payload());
    }

    @Test
    void executeShouldRejectUserOutsideAllowlistWhenFeatureDisabled() {
        RagSearchServiceImpl ragSearchService = mock(RagSearchServiceImpl.class);
        KnowledgeBaseChannelProvider provider = allowlistProvider(mock(QdrantService.class), ragSearchService);

        ChannelQueryResult result = provider.execute(ChannelQueryRequest.builder()
                .channelId("announcement")
                .query("茅台年报")
                .userId("99")
                .build());

        assertFalse(result.ok());
        assertEquals(RagErrorCodes.RAG_FEATURE_DISABLED, result.errorCode());
        verifyNoInteractions(ragSearchService);
    }

    @Test
    void executeShouldRejectBlankUserWhenFeatureDisabled() {
        RagSearchServiceImpl ragSearchService = mock(RagSearchServiceImpl.class);
        KnowledgeBaseChannelProvider provider = allowlistProvider(mock(QdrantService.class), ragSearchService);

        // 未带 user_id 且总开关关闭：不放行，不执行检索
        ChannelQueryResult result = provider.execute(ChannelQueryRequest.builder()
                .channelId("announcement")
                .query("茅台年报")
                .build());

        assertFalse(result.ok());
        assertEquals(RagErrorCodes.RAG_FEATURE_DISABLED, result.errorCode());
        verifyNoInteractions(ragSearchService);
    }

    @Test
    void executeShouldRejectWhenFeatureSwitchMissing() {
        RagSearchServiceImpl ragSearchService = mock(RagSearchServiceImpl.class);
        KnowledgeBaseChannelProvider provider = new KnowledgeBaseChannelProvider(
                mock(QdrantService.class), ragSearchService, null);

        // 开关对象缺失按完全关闭处理，与另外两处使用开关的方向一致
        ChannelQueryResult result = provider.execute(ChannelQueryRequest.builder()
                .channelId("announcement")
                .query("茅台年报")
                .userId("5")
                .build());

        assertFalse(result.ok());
        assertEquals(RagErrorCodes.RAG_FEATURE_DISABLED, result.errorCode());
        verifyNoInteractions(ragSearchService);
    }

    @Test
    void executeShouldPropagateRagSearchErrorCodeAsFailure() {
        RagSearchServiceImpl ragSearchService = mock(RagSearchServiceImpl.class);
        when(ragSearchService.ragSearch(any(RagSearchRequest.class)))
                .thenReturn(RagSearchResponse.newBuilder()
                        .setTotal(0)
                        .setErrorCode(RagErrorCodes.VECTOR_STORE_UNAVAILABLE)
                        .setErrorMessage("向量库检索失败: 连接断开")
                        .build());
        KnowledgeBaseChannelProvider provider = provider(mock(QdrantService.class), ragSearchService);

        ChannelQueryResult result = provider.execute(ChannelQueryRequest.builder()
                .channelId("announcement")
                .query("茅台年报")
                .build());

        // 检索带错误码表示本次没有真正执行检索：按失败返回并原样带出错误码与说明，不能包成成功
        assertFalse(result.ok());
        assertEquals(RagErrorCodes.VECTOR_STORE_UNAVAILABLE, result.errorCode());
        assertEquals("向量库检索失败: 连接断开", result.errorMessage());
        assertNull(result.payload());
    }

    @Test
    void fullyClosedShouldListNoChannelsAndSkipVectorStoreProbe() {
        QdrantService qdrantService = mock(QdrantService.class);
        KnowledgeBaseChannelProvider provider = fullyClosedProvider(qdrantService, mock(RagSearchServiceImpl.class));

        // 完全关闭：不列渠道、不探测向量库，保证零访问
        assertTrue(provider.discoverChannels().isEmpty());
        assertFalse(provider.isEnabledByConfig());
        verifyNoInteractions(qdrantService);
    }

    @Test
    void allowlistedAccountCaseStillKeepsChannelListedWhenNotFullyClosed() {
        // 白名单非空 → 不完全关闭：渠道照常列出并探测
        QdrantService qdrantService = mock(QdrantService.class);
        when(qdrantService.hasIndexedDocType("announcement")).thenReturn(true);
        KnowledgeBaseChannelProvider provider = new KnowledgeBaseChannelProvider(
                qdrantService, mock(RagSearchServiceImpl.class),
                new RagFeatureSwitch(new ObjectMapper(),
                        new MockEnvironment().withProperty(RagFeatureSwitch.KEY_ALLOWLIST, "5"),
                        new NacosMemoryConfigs()));

        // 白名单非空 → 不完全关闭：渠道按未关闭处理
        assertTrue(provider.isEnabledByConfig());
        List<DynamicChannelDescriptor> channels = provider.discoverChannels();
        assertEquals(2, channels.size());
        assertTrue(channels.get(0).available());
    }
}
