package world.willfrog.externalinfo.ingestion.qdrant;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.SettableFuture;
import com.sun.net.httpserver.HttpServer;
import io.qdrant.client.QdrantClient;
import io.qdrant.client.grpc.Common.Condition;
import io.qdrant.client.grpc.Common.Filter;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import world.willfrog.externalinfo.config.RagQdrantSettings;
import world.willfrog.externalinfo.ingestion.RagErrorCodes;
import world.willfrog.externalinfo.ingestion.RagOperationException;
import world.willfrog.externalinfo.retrieval.QdrantClientProvider;
import world.willfrog.externalinfo.retrieval.VectorStoreUnavailableException;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class QdrantServiceTest {

    private static RagQdrantSettings settings(String host, int httpPort, String collection, int dim) {
        return new RagQdrantSettings(host, 6334, httpPort, collection, dim);
    }

    private static RagIngestRequest ingestRequest(String docId, String docType, int chunkCount, int embeddingSize) {
        RagIngestRequest request = new RagIngestRequest();
        request.setDocId(docId);
        request.setDocType(docType);
        java.util.List<RagIngestRequest.ChunkItem> chunks = new java.util.ArrayList<>();
        for (int i = 0; i < chunkCount; i++) {
            RagIngestRequest.ChunkItem chunk = new RagIngestRequest.ChunkItem();
            chunk.setText("切片" + i);
            if (embeddingSize > 0) {
                java.util.List<Double> embedding = new java.util.ArrayList<>();
                for (int j = 0; j < embeddingSize; j++) {
                    embedding.add(0.1 * j);
                }
                chunk.setEmbedding(embedding);
            }
            chunk.setMetadata(Map.of("ts_code", "600519.SH"));
            chunks.add(chunk);
        }
        request.setChunks(chunks);
        return request;
    }

    // ── upsert ────────────────────────────────────────────────

    @Test
    void upsertShouldReturnPointCountAndTouchProviderOnce() throws Exception {
        AtomicReference<String> requestBody = new AtomicReference<>();
        HttpServer server = httpServerReturning("/collections/test_collection/points", 200, "{\"result\":{}}",
                requestBody);
        try {
            QdrantClientProvider provider = mock(QdrantClientProvider.class);
            QdrantService service = new QdrantService(
                    settings("127.0.0.1", server.getAddress().getPort(), "test_collection", 4),
                    provider, new ObjectMapper());

            int upserted = service.upsert(ingestRequest("ann_1", "announcement", 2, 4));

            assertEquals(2, upserted);
            verify(provider, times(1)).get();
            // payload 带 doc_id（对账按文档统计点数）与元数据、chunk_index
            String body = requestBody.get();
            assertTrue(body.contains("\"doc_id\":\"ann_1\""));
            assertTrue(body.contains("\"doc_type\":\"announcement\""));
            assertTrue(body.contains("\"chunk_index\":1"));
            assertTrue(body.contains("\"ts_code\":\"600519.SH\""));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void upsertShouldRejectEmptyChunksAsInvalidRequest() {
        QdrantClientProvider provider = mock(QdrantClientProvider.class);
        QdrantService service = new QdrantService(
                settings("127.0.0.1", 6333, "test_collection", 4), provider, new ObjectMapper());

        RagOperationException error = assertThrows(RagOperationException.class,
                () -> service.upsert(ingestRequest("ann_1", "announcement", 0, 0)));
        assertEquals(RagErrorCodes.INVALID_REQUEST, error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
        verifyNoInteractions(provider);
    }

    @Test
    void upsertShouldRejectMissingEmbeddingBeforeAnySend() {
        QdrantClientProvider provider = mock(QdrantClientProvider.class);
        QdrantService service = new QdrantService(
                settings("127.0.0.1", 6333, "test_collection", 4), provider, new ObjectMapper());

        RagOperationException error = assertThrows(RagOperationException.class,
                () -> service.upsert(ingestRequest("ann_1", "announcement", 2, 0)));
        // 空向量归维度不匹配，而不是写入不完整
        assertEquals(RagErrorCodes.EMBEDDING_DIM_MISMATCH, error.getErrorCode());
        assertEquals(502, error.getHttpStatus());
        assertTrue(error.getMessage().contains("没有向量"));
        // 整次写入不发送：不触发建集合判断，也不发 HTTP
        verifyNoInteractions(provider);
    }

    @Test
    void upsertShouldRejectDimensionMismatch() {
        QdrantClientProvider provider = mock(QdrantClientProvider.class);
        QdrantService service = new QdrantService(
                settings("127.0.0.1", 6333, "test_collection", 4), provider, new ObjectMapper());

        RagOperationException error = assertThrows(RagOperationException.class,
                () -> service.upsert(ingestRequest("ann_1", "announcement", 1, 3)));
        assertEquals(RagErrorCodes.EMBEDDING_DIM_MISMATCH, error.getErrorCode());
        assertEquals(502, error.getHttpStatus());
        verifyNoInteractions(provider);
    }

    @Test
    void upsertShouldMapProviderCooldownFailureToVectorStoreUnavailable502() {
        QdrantClientProvider provider = mock(QdrantClientProvider.class);
        VectorStoreUnavailableException cooldown =
                new VectorStoreUnavailableException("上次建集合失败，30 秒后重试: h1:6334:coll:1024");
        when(provider.get()).thenThrow(cooldown);
        QdrantService service = new QdrantService(
                settings("127.0.0.1", 6333, "test_collection", 4), provider, new ObjectMapper());

        // 建集合失败或冷却期内不再原样外抛 VectorStoreUnavailableException，
        // 而是转成 VECTOR_STORE_UNAVAILABLE(502)，两条写入入口才不会漏进兜底分支回 500；
        // 原始异常保留在原因链里便于排查
        RagOperationException error = assertThrows(RagOperationException.class,
                () -> service.upsert(ingestRequest("ann_1", "announcement", 1, 4)));
        assertEquals(RagErrorCodes.VECTOR_STORE_UNAVAILABLE, error.getErrorCode());
        assertEquals(502, error.getHttpStatus());
        assertSame(cooldown, error.getCause());
    }

    @Test
    void upsertShouldMapNon2xxResponseToVectorStoreUnavailable() throws Exception {
        HttpServer server = httpServerReturning("/collections/test_collection/points", 503,
                "{\"result\":\"unavailable\"}", new AtomicReference<>());
        try {
            QdrantClientProvider provider = mock(QdrantClientProvider.class);
            QdrantService service = new QdrantService(
                    settings("127.0.0.1", server.getAddress().getPort(), "test_collection", 4),
                    provider, new ObjectMapper());

            RagOperationException error = assertThrows(RagOperationException.class,
                    () -> service.upsert(ingestRequest("ann_1", "announcement", 1, 4)));
            assertEquals(RagErrorCodes.VECTOR_STORE_UNAVAILABLE, error.getErrorCode());
            assertEquals(502, error.getHttpStatus());
            assertTrue(error.getMessage().contains("503"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void upsertShouldMapConnectionFailureToVectorStoreUnavailable() {
        // 连接一个不存在的端口：握手失败，按向量库不可用处理
        QdrantClientProvider provider = mock(QdrantClientProvider.class);
        when(provider.get()).thenReturn(mock(QdrantClient.class));
        QdrantService service = new QdrantService(
                settings("127.0.0.1", 1, "test_collection", 4), provider, new ObjectMapper());

        RagOperationException error = assertThrows(RagOperationException.class,
                () -> service.upsert(ingestRequest("ann_1", "announcement", 1, 4)));
        assertEquals(RagErrorCodes.VECTOR_STORE_UNAVAILABLE, error.getErrorCode());
        assertEquals(502, error.getHttpStatus());
    }

    // ── hasIndexedDocType ─────────────────────────────────────

    @Test
    void hasIndexedDocTypeShouldReturnTrueWhenCountPositive() throws Exception {
        QdrantClient client = mock(QdrantClient.class);
        when(client.countAsync(anyString(), any(Filter.class), any(Boolean.class), any(Duration.class)))
                .thenReturn(Futures.immediateFuture(2L));
        QdrantService service = new QdrantService(
                settings("shared-qdrant", 6333, "test_collection", 1024), new ObjectMapper(), client);

        assertTrue(service.hasIndexedDocType("announcement"));

        ArgumentCaptor<Filter> filterCaptor = ArgumentCaptor.forClass(Filter.class);
        verify(client).countAsync(eq("test_collection"), filterCaptor.capture(), eq(true), any(Duration.class));
        Filter filter = filterCaptor.getValue();
        assertEquals(1, filter.getMustCount());
        Condition condition = filter.getMust(0);
        assertEquals("doc_type", condition.getField().getKey());
        assertTrue(condition.getField().getMatch().hasKeyword());
        assertEquals("announcement", condition.getField().getMatch().getKeyword());
    }

    @Test
    void hasIndexedDocTypeShouldReturnFalseWhenCountZero() throws Exception {
        QdrantClient client = mock(QdrantClient.class);
        when(client.countAsync(anyString(), any(Filter.class), any(Boolean.class), any(Duration.class)))
                .thenReturn(Futures.immediateFuture(0L));
        QdrantService service = new QdrantService(
                settings("shared-qdrant", 6333, "test_collection", 1024), new ObjectMapper(), client);

        assertFalse(service.hasIndexedDocType("research_report"));
    }

    @Test
    void hasIndexedDocTypeShouldReturnFalseAndNotThrowOnFailureOrTimeout() throws Exception {
        QdrantClient client = mock(QdrantClient.class);
        when(client.countAsync(anyString(), any(Filter.class), any(Boolean.class), any(Duration.class)))
                .thenReturn(Futures.<Long>immediateFailedFuture(new RuntimeException("连接超时")));
        QdrantService service = new QdrantService(
                settings("shared-qdrant", 6333, "test_collection", 1024), new ObjectMapper(), client);
        assertFalse(service.hasIndexedDocType("announcement"));

        QdrantClient throwingClient = mock(QdrantClient.class);
        when(throwingClient.countAsync(anyString(), any(Filter.class), any(Boolean.class), any(Duration.class)))
                .thenThrow(new IllegalStateException("集合不存在"));
        QdrantService throwingService = new QdrantService(
                settings("shared-qdrant", 6333, "test_collection", 1024), new ObjectMapper(), throwingClient);
        assertFalse(throwingService.hasIndexedDocType("announcement"));
    }

    @Test
    void hasIndexedDocTypeShouldReturnFalseWhenProviderInCooldown() {
        QdrantClientProvider provider = mock(QdrantClientProvider.class);
        when(provider.get()).thenThrow(
                new VectorStoreUnavailableException("上次建集合失败，30 秒后重试"));
        QdrantService service = new QdrantService(
                settings("shared-qdrant", 6333, "test_collection", 1024), provider, new ObjectMapper());

        assertFalse(service.hasIndexedDocType("announcement"));
    }

    @Test
    void hasIndexedDocTypeShouldRestoreInterruptFlagWhenInterrupted() throws Exception {
        QdrantClient client = mock(QdrantClient.class);
        SettableFuture<Long> pending = SettableFuture.create();
        CountDownLatch entered = new CountDownLatch(1);
        when(client.countAsync(anyString(), any(Filter.class), any(Boolean.class), any(Duration.class)))
                .thenAnswer(invocation -> {
                    entered.countDown();
                    return pending;
                });
        QdrantService service = new QdrantService(
                settings("shared-qdrant", 6333, "test_collection", 1024), new ObjectMapper(), client);

        AtomicBoolean result = new AtomicBoolean(true);
        AtomicBoolean interruptFlag = new AtomicBoolean(false);
        Thread worker = new Thread(() -> {
            result.set(service.hasIndexedDocType("announcement"));
            interruptFlag.set(Thread.currentThread().isInterrupted());
        });
        worker.start();
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            worker.interrupt();
            worker.join(5000);
        } finally {
            worker.interrupt();
        }
        assertFalse(worker.isAlive());
        assertFalse(result.get());
        assertTrue(interruptFlag.get());
    }

    @Test
    void hasIndexedDocTypeShouldReturnFalseForBlankDocTypeWithoutCallingQdrant() {
        QdrantClient client = mock(QdrantClient.class);
        QdrantService service = new QdrantService(
                settings("shared-qdrant", 6333, "test_collection", 1024), new ObjectMapper(), client);

        assertFalse(service.hasIndexedDocType("  "));
        assertFalse(service.hasIndexedDocType(null));
        verifyNoInteractions(client);
    }

    @Test
    void hasIndexedDocTypeShouldFallbackToRestWhenNoGrpcClient() throws Exception {
        AtomicReference<String> requestBody = new AtomicReference<>();
        HttpServer server = httpServerReturning("/collections/test_collection/points/count", 200,
                "{\"result\":{\"count\":3},\"status\":\"ok\"}", requestBody);
        try {
            QdrantService service = new QdrantService(
                    settings("127.0.0.1", server.getAddress().getPort(), "test_collection", 1024),
                    new ObjectMapper(), null);

            assertTrue(service.hasIndexedDocType("announcement"));
            assertTrue(requestBody.get().contains("doc_type"));
            assertTrue(requestBody.get().contains("announcement"));
        } finally {
            server.stop(0);
        }
    }

    private static HttpServer httpServerReturning(String path, int status, String body,
                                                  AtomicReference<String> capturedBody) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress(0), 0);
        byte[] payload = body.getBytes(StandardCharsets.UTF_8);
        server.createContext(path, exchange -> {
            capturedBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, payload.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(payload);
            }
        });
        server.start();
        return server;
    }
}
