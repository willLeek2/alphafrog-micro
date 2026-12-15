package world.willfrog.externalinfo.channel;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagSearchRequest;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagSearchResponse;
import world.willfrog.externalinfo.ingestion.qdrant.QdrantService;
import world.willfrog.externalinfo.retrieval.RagSearchServiceImpl;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class KnowledgeBaseChannelProviderTest {

    @Test
    void discoverChannelsShouldReflectRealtimeIndexProbe() {
        QdrantService qdrantService = mock(QdrantService.class);
        when(qdrantService.hasIndexedDocType("announcement")).thenReturn(true);
        when(qdrantService.hasIndexedDocType("research_report")).thenReturn(false);
        KnowledgeBaseChannelProvider provider = new KnowledgeBaseChannelProvider(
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
        KnowledgeBaseChannelProvider provider = new KnowledgeBaseChannelProvider(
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
        KnowledgeBaseChannelProvider provider = new KnowledgeBaseChannelProvider(
                mock(QdrantService.class), ragSearchService);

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
        KnowledgeBaseChannelProvider provider = new KnowledgeBaseChannelProvider(
                mock(QdrantService.class), ragSearchService);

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
        KnowledgeBaseChannelProvider provider = new KnowledgeBaseChannelProvider(
                mock(QdrantService.class), ragSearchService);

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
        KnowledgeBaseChannelProvider provider = new KnowledgeBaseChannelProvider(
                mock(QdrantService.class), ragSearchService);

        ChannelQueryResult result = provider.execute(null);
        assertFalse(result.ok());
        verifyNoInteractions(ragSearchService);
    }
}
