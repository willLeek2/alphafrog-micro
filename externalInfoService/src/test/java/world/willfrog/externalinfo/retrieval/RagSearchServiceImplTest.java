package world.willfrog.externalinfo.retrieval;

import com.google.common.util.concurrent.Futures;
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
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagSearchRequest;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RagSearchServiceImplTest {

    @Mock
    private QdrantClient qdrantClient;

    @Mock
    private EmbeddingApiClient embeddingApiClient;

    @Test
    void ragSearchShouldMapChunkIndexFromPayload() throws Exception {
        when(embeddingApiClient.embed("现金流")).thenReturn(List.of(0.1f, 0.2f));
        when(qdrantClient.searchAsync(any(SearchPoints.class))).thenReturn(Futures.immediateFuture(List.of(
                scoredPoint(Map.of(
                        "title", stringValue("年报"),
                        "text", stringValue("经营现金流内容"),
                        "oss_url", stringValue("oss://bucket/doc.md"),
                        "chunk_index", intValue(12)
                ))
        )));

        var response = service().ragSearch(RagSearchRequest.newBuilder()
                .setQueryText("现金流")
                .setTopK(3)
                .build());

        assertEquals(1, response.getItemsCount());
        assertEquals("年报", response.getItems(0).getTitle());
        assertEquals("oss://bucket/doc.md", response.getItems(0).getOssUrl());
        assertEquals(12, response.getItems(0).getChunkIndex());

        ArgumentCaptor<SearchPoints> searchCaptor = ArgumentCaptor.forClass(SearchPoints.class);
        verify(qdrantClient).searchAsync(searchCaptor.capture());
        assertEquals(3, searchCaptor.getValue().getLimit());
    }

    @Test
    void ragSearchShouldFallbackMissingOrInvalidChunkIndexToZero() throws Exception {
        when(embeddingApiClient.embed("估值")).thenReturn(List.of(0.3f));
        when(qdrantClient.searchAsync(any(SearchPoints.class))).thenReturn(Futures.immediateFuture(List.of(
                scoredPoint(Map.of("title", stringValue("missing"))),
                scoredPoint(Map.of(
                        "title", stringValue("invalid"),
                        "chunk_index", stringValue("not-a-number")
                ))
        )));

        var response = service().ragSearch(RagSearchRequest.newBuilder()
                .setQueryText("估值")
                .build());

        assertEquals(2, response.getItemsCount());
        assertEquals(0, response.getItems(0).getChunkIndex());
        assertEquals(0, response.getItems(1).getChunkIndex());
    }

    @Test
    void ragSearchShouldUseMatchAnyForDocTypesAndPreferOverSingleDocType() throws Exception {
        when(embeddingApiClient.embed("公告")).thenReturn(List.of(0.1f));
        when(qdrantClient.searchAsync(any(SearchPoints.class)))
                .thenReturn(Futures.immediateFuture(List.of()));

        service().ragSearch(RagSearchRequest.newBuilder()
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
        when(qdrantClient.searchAsync(any(SearchPoints.class)))
                .thenReturn(Futures.immediateFuture(List.of()));

        service().ragSearch(RagSearchRequest.newBuilder()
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
        when(qdrantClient.searchAsync(any(SearchPoints.class)))
                .thenReturn(Futures.immediateFuture(List.of()));

        service().ragSearch(RagSearchRequest.newBuilder()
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
        RagSearchServiceImpl service = new RagSearchServiceImpl(qdrantClient, embeddingApiClient);
        assertEquals("alphafrog_rag", service.getCollectionName());
    }

    private static ScoredPoint scoredPoint(Map<String, Value> payload) {
        return ScoredPoint.newBuilder()
                .setScore(0.86f)
                .putAllPayload(payload)
                .build();
    }

    private RagSearchServiceImpl service() {
        RagSearchServiceImpl service = new RagSearchServiceImpl(qdrantClient, embeddingApiClient);
        ReflectionTestUtils.setField(service, "collectionName", "test_collection");
        return service;
    }

    private static Value stringValue(String value) {
        return Value.newBuilder().setStringValue(value).build();
    }

    private static Value intValue(long value) {
        return Value.newBuilder().setIntegerValue(value).build();
    }
}
