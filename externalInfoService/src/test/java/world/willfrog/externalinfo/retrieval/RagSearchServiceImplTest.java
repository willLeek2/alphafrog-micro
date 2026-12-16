package world.willfrog.externalinfo.retrieval;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.SettableFuture;
import io.qdrant.client.QdrantClient;
import io.qdrant.client.grpc.Common.Condition;
import io.qdrant.client.grpc.Common.Filter;
import io.qdrant.client.grpc.JsonWithInt.Value;
import io.qdrant.client.grpc.Points.ScoredPoint;
import io.qdrant.client.grpc.Points.SearchPoints;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.env.MockEnvironment;
import world.willfrog.alphafrogmicro.common.config.nacos.NacosMemoryConfigs;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagSearchRequest;
import world.willfrog.externalinfo.config.RagFeatureSwitch;
import world.willfrog.externalinfo.config.RagQdrantSettings;
import world.willfrog.externalinfo.ingestion.RagErrorCodes;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RagSearchServiceImplTest {

    @Mock
    private QdrantClient qdrantClient;

    @Mock
    private EmbeddingApiClient embeddingApiClient;

    @Mock
    private QdrantClientProvider clientProvider;

    @Test
    void ragSearchShouldMapChunkIndexFromPayload() throws Exception {
        when(embeddingApiClient.embed("现金流")).thenReturn(List.of(0.1f, 0.2f));
        when(clientProvider.get()).thenReturn(qdrantClient);
        when(qdrantClient.searchAsync(any(SearchPoints.class))).thenReturn(Futures.immediateFuture(List.of(
                scoredPoint(Map.of(
                        "title", stringValue("年报"),
                        "text", stringValue("经营现金流内容"),
                        "oss_url", stringValue("oss://bucket/doc.md"),
                        "chunk_index", intValue(12)
                ))
        )));

        var response = openService("test_collection").ragSearch(RagSearchRequest.newBuilder()
                .setQueryText("现金流")
                .setTopK(3)
                .build());

        assertEquals(1, response.getItemsCount());
        assertEquals("", response.getErrorCode());
        assertEquals("年报", response.getItems(0).getTitle());
        assertEquals("oss://bucket/doc.md", response.getItems(0).getOssUrl());
        assertEquals(12, response.getItems(0).getChunkIndex());

        ArgumentCaptor<SearchPoints> searchCaptor = ArgumentCaptor.forClass(SearchPoints.class);
        verify(qdrantClient).searchAsync(searchCaptor.capture());
        assertEquals(3, searchCaptor.getValue().getLimit());
        assertEquals("test_collection", searchCaptor.getValue().getCollectionName());
    }

    @Test
    void ragSearchShouldFallbackMissingOrInvalidChunkIndexToZero() throws Exception {
        when(embeddingApiClient.embed("估值")).thenReturn(List.of(0.3f));
        when(clientProvider.get()).thenReturn(qdrantClient);
        when(qdrantClient.searchAsync(any(SearchPoints.class))).thenReturn(Futures.immediateFuture(List.of(
                scoredPoint(Map.of("title", stringValue("missing"))),
                scoredPoint(Map.of(
                        "title", stringValue("invalid"),
                        "chunk_index", stringValue("not-a-number")
                ))
        )));

        var response = openService("test_collection").ragSearch(RagSearchRequest.newBuilder()
                .setQueryText("估值")
                .build());

        assertEquals(2, response.getItemsCount());
        assertEquals(0, response.getItems(0).getChunkIndex());
        assertEquals(0, response.getItems(1).getChunkIndex());
    }

    @Test
    void ragSearchShouldUseMatchAnyForDocTypesAndPreferOverSingleDocType() throws Exception {
        when(embeddingApiClient.embed("公告")).thenReturn(List.of(0.1f));
        when(clientProvider.get()).thenReturn(qdrantClient);
        when(qdrantClient.searchAsync(any(SearchPoints.class)))
                .thenReturn(Futures.immediateFuture(List.of()));

        openService("test_collection").ragSearch(RagSearchRequest.newBuilder()
                .setQueryText("公告")
                .setDocType("ignored_doc_type")
                .addDocTypes("announcement")
                .addDocTypes("research_report")
                .build());

        ArgumentCaptor<SearchPoints> captor = ArgumentCaptor.forClass(SearchPoints.class);
        verify(qdrantClient).searchAsync(captor.capture());
        Filter filter = captor.getValue().getFilter();
        assertEquals(1, filter.getMustCount());
        Condition condition = filter.getMust(0);
        assertTrue(condition.hasField());
        assertEquals("doc_type", condition.getField().getKey());
        assertTrue(condition.getField().getMatch().hasKeywords());
        assertEquals(List.of("announcement", "research_report"),
                condition.getField().getMatch().getKeywords().getStringsList());
        assertFalse(condition.getField().getMatch().hasKeyword());
    }

    @Test
    void ragSearchShouldFallbackToSingleDocTypeWhenDocTypesEmpty() throws Exception {
        when(embeddingApiClient.embed("公告")).thenReturn(List.of(0.1f));
        when(clientProvider.get()).thenReturn(qdrantClient);
        when(qdrantClient.searchAsync(any(SearchPoints.class)))
                .thenReturn(Futures.immediateFuture(List.of()));

        openService("test_collection").ragSearch(RagSearchRequest.newBuilder()
                .setQueryText("公告")
                .setDocType("announcement")
                .build());

        ArgumentCaptor<SearchPoints> captor = ArgumentCaptor.forClass(SearchPoints.class);
        verify(qdrantClient).searchAsync(captor.capture());
        Filter filter = captor.getValue().getFilter();
        assertEquals(1, filter.getMustCount());
        Condition condition = filter.getMust(0);
        assertEquals("doc_type", condition.getField().getKey());
        assertTrue(condition.getField().getMatch().hasKeyword());
        assertEquals("announcement", condition.getField().getMatch().getKeyword());
    }

    @Test
    void ragSearchShouldCombineDocTypesWithTsCodeAndIndName() throws Exception {
        when(embeddingApiClient.embed("行业")).thenReturn(List.of(0.1f));
        when(clientProvider.get()).thenReturn(qdrantClient);
        when(qdrantClient.searchAsync(any(SearchPoints.class)))
                .thenReturn(Futures.immediateFuture(List.of()));

        openService("test_collection").ragSearch(RagSearchRequest.newBuilder()
                .setQueryText("行业")
                .addDocTypes("announcement")
                .addDocTypes("research_report")
                .setTsCode("600519.SH")
                .setIndName("白酒")
                .build());

        ArgumentCaptor<SearchPoints> captor = ArgumentCaptor.forClass(SearchPoints.class);
        verify(qdrantClient).searchAsync(captor.capture());
        Filter filter = captor.getValue().getFilter();
        assertEquals(3, filter.getMustCount());
        assertEquals("doc_type", filter.getMust(0).getField().getKey());
        assertTrue(filter.getMust(0).getField().getMatch().hasKeywords());
        assertEquals("ts_code", filter.getMust(1).getField().getKey());
        assertEquals("600519.SH", filter.getMust(1).getField().getMatch().getKeyword());
        assertEquals("ind_name", filter.getMust(2).getField().getKey());
        assertEquals("白酒", filter.getMust(2).getField().getMatch().getKeyword());
    }

    @Test
    void defaultCollectionNameShouldBeUnifiedAlphafrogRag() {
        RagSearchServiceImpl service = openService("alphafrog_rag");
        assertEquals("alphafrog_rag", service.getCollectionName());
        verifyNoInteractions(qdrantClient);
    }

    @Test
    void fullyClosedFeatureShouldReturnRagFeatureDisabledWithoutTouchingAnything() {
        // 默认环境：总开关关闭且白名单为空 → 知识库完全关闭
        RagSearchServiceImpl service = new RagSearchServiceImpl(
                new RagQdrantSettings("h1", 6334, 6333, "test_collection", 1024),
                clientProvider,
                new RagFeatureSwitch(new ObjectMapper(), new MockEnvironment(), new NacosMemoryConfigs()),
                embeddingApiClient);

        var response = service.ragSearch(RagSearchRequest.newBuilder()
                .setQueryText("茅台")
                .addDocTypes("announcement")
                .build());

        assertEquals(0, response.getTotal());
        assertEquals(RagErrorCodes.RAG_FEATURE_DISABLED, response.getErrorCode());
        assertFalse(response.getErrorMessage().isBlank());
        // 不调向量化服务，也不访问向量库
        verifyNoInteractions(embeddingApiClient, clientProvider, qdrantClient);
    }

    @Test
    void missingFeatureSwitchShouldReturnRagFeatureDisabledWithoutTouchingAnything() {
        // 开关对象为 null 时按完全关闭处理，与其他两处（渠道提供者、联网搜索编排）方向一致：
        // 拿不到开关就不放行，不调向量化服务，也不访问向量库
        RagSearchServiceImpl service = new RagSearchServiceImpl(
                new RagQdrantSettings("h1", 6334, 6333, "test_collection", 1024),
                clientProvider, null, embeddingApiClient);

        var response = service.ragSearch(RagSearchRequest.newBuilder()
                .setQueryText("茅台")
                .addDocTypes("announcement")
                .build());

        assertEquals(0, response.getTotal());
        assertEquals(RagErrorCodes.RAG_FEATURE_DISABLED, response.getErrorCode());
        assertFalse(response.getErrorMessage().isBlank());
        verifyNoInteractions(embeddingApiClient, clientProvider, qdrantClient);
    }

    @Test
    void embeddingFailureShouldReturnEmbeddingUnavailable() {
        when(embeddingApiClient.embed("茅台")).thenThrow(new IllegalStateException("向量化服务超时"));
        RagSearchServiceImpl service = openService("test_collection");

        var response = service.ragSearch(RagSearchRequest.newBuilder().setQueryText("茅台").build());

        assertEquals(0, response.getTotal());
        assertEquals(RagErrorCodes.EMBEDDING_UNAVAILABLE, response.getErrorCode());
        verifyNoInteractions(clientProvider, qdrantClient);
    }

    @Test
    void vectorStoreUnavailableFromProviderShouldReturnVectorStoreUnavailable() {
        when(embeddingApiClient.embed("茅台")).thenReturn(List.of(0.1f));
        when(clientProvider.get()).thenThrow(
                new VectorStoreUnavailableException("上次建集合失败，30 秒后重试"));
        RagSearchServiceImpl service = openService("test_collection");

        var response = service.ragSearch(RagSearchRequest.newBuilder().setQueryText("茅台").build());

        assertEquals(0, response.getTotal());
        assertEquals(RagErrorCodes.VECTOR_STORE_UNAVAILABLE, response.getErrorCode());
        verifyNoInteractions(qdrantClient);
    }

    @Test
    void searchFailureShouldReturnVectorStoreUnavailable() throws Exception {
        when(embeddingApiClient.embed("茅台")).thenReturn(List.of(0.1f));
        when(clientProvider.get()).thenReturn(qdrantClient);
        when(qdrantClient.searchAsync(any(SearchPoints.class)))
                .thenReturn(Futures.<List<ScoredPoint>>immediateFailedFuture(
                        new IllegalStateException("向量库连接断开")));
        RagSearchServiceImpl service = openService("test_collection");

        var response = service.ragSearch(RagSearchRequest.newBuilder().setQueryText("茅台").build());

        assertEquals(0, response.getTotal());
        assertEquals(RagErrorCodes.VECTOR_STORE_UNAVAILABLE, response.getErrorCode());
    }

    @Test
    void searchTimeoutShouldReturnVectorStoreUnavailable() throws Exception {
        when(embeddingApiClient.embed("茅台")).thenReturn(List.of(0.1f));
        when(clientProvider.get()).thenReturn(qdrantClient);
        when(qdrantClient.searchAsync(any(SearchPoints.class)))
                .thenAnswer(invocation -> SettableFuture.create());
        RagSearchServiceImpl service = openService("test_collection");

        // .get(5 秒) 超时按向量库不可用处理
        var response = service.ragSearch(RagSearchRequest.newBuilder().setQueryText("茅台").build());

        assertEquals(0, response.getTotal());
        assertEquals(RagErrorCodes.VECTOR_STORE_UNAVAILABLE, response.getErrorCode());
    }

    @Test
    void unexpectedFailureShouldReturnInternal() {
        when(embeddingApiClient.embed("茅台")).thenReturn(List.of(0.1f));
        // 检索之后的阶段抛出的未分类异常按 INTERNAL 处理（用集合配置查询故障模拟）
        RagQdrantSettings brokenSettings = new RagQdrantSettings("h1", 6334, 6333, "test_collection", 1024) {
            @Override
            public synchronized Settings current() {
                throw new IllegalStateException("意外错误");
            }
        };
        RagSearchServiceImpl broken = new RagSearchServiceImpl(
                brokenSettings, clientProvider, openSwitch(), embeddingApiClient);

        var response = broken.ragSearch(RagSearchRequest.newBuilder().setQueryText("茅台").build());
        assertEquals(0, response.getTotal());
        assertEquals(RagErrorCodes.INTERNAL, response.getErrorCode());
    }

    /** 总开关打开（不完全关闭）的服务，集合名按入参配置。 */
    private RagSearchServiceImpl openService(String collection) {
        return new RagSearchServiceImpl(
                new RagQdrantSettings("h1", 6334, 6333, collection, 1024),
                clientProvider, openSwitch(), embeddingApiClient);
    }

    private static RagFeatureSwitch openSwitch() {
        return new RagFeatureSwitch(new ObjectMapper(),
                new MockEnvironment().withProperty(RagFeatureSwitch.KEY_FEATURE_ENABLED, "true"),
                new NacosMemoryConfigs());
    }

    private static ScoredPoint scoredPoint(Map<String, Value> payload) {
        return ScoredPoint.newBuilder()
                .setScore(0.86f)
                .putAllPayload(payload)
                .build();
    }

    private static Value stringValue(String value) {
        return Value.newBuilder().setStringValue(value).build();
    }

    private static Value intValue(long value) {
        return Value.newBuilder().setIntegerValue(value).build();
    }
}
