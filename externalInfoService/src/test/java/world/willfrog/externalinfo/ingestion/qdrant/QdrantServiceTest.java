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

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class QdrantServiceTest {

    @Test
    void hasIndexedDocTypeShouldReturnTrueWhenCountPositive() throws Exception {
        QdrantClient client = mock(QdrantClient.class);
        when(client.countAsync(anyString(), any(Filter.class), any(Boolean.class), any(Duration.class)))
                .thenReturn(Futures.immediateFuture(2L));
        QdrantService service = new QdrantService(
                "shared-qdrant", 6333, "test_collection", 1024, new ObjectMapper(), client);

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
                "shared-qdrant", 6333, "test_collection", 1024, new ObjectMapper(), client);

        assertFalse(service.hasIndexedDocType("research_report"));
    }

    @Test
    void hasIndexedDocTypeShouldReturnFalseAndNotThrowOnFailureOrTimeout() throws Exception {
        QdrantClient client = mock(QdrantClient.class);
        when(client.countAsync(anyString(), any(Filter.class), any(Boolean.class), any(Duration.class)))
                .thenReturn(Futures.<Long>immediateFailedFuture(new RuntimeException("连接超时")));
        QdrantService service = new QdrantService(
                "shared-qdrant", 6333, "test_collection", 1024, new ObjectMapper(), client);
        assertFalse(service.hasIndexedDocType("announcement"));

        QdrantClient throwingClient = mock(QdrantClient.class);
        when(throwingClient.countAsync(anyString(), any(Filter.class), any(Boolean.class), any(Duration.class)))
                .thenThrow(new IllegalStateException("集合不存在"));
        QdrantService throwingService = new QdrantService(
                "shared-qdrant", 6333, "test_collection", 1024, new ObjectMapper(), throwingClient);
        assertFalse(throwingService.hasIndexedDocType("announcement"));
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
                "shared-qdrant", 6333, "test_collection", 1024, new ObjectMapper(), client);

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
                "shared-qdrant", 6333, "test_collection", 1024, new ObjectMapper(), client);

        assertFalse(service.hasIndexedDocType("  "));
        assertFalse(service.hasIndexedDocType(null));
        verifyNoInteractions(client);
    }

    @Test
    void hasIndexedDocTypeShouldFallbackToRestWhenNoGrpcClient() throws Exception {
        AtomicReference<String> requestBody = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/collections/test_collection/points/count", exchange -> {
            requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] response = "{\"result\":{\"count\":3},\"status\":\"ok\"}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(response);
            }
        });
        server.start();
        try {
            QdrantService service = new QdrantService(
                    "127.0.0.1", server.getAddress().getPort(), "test_collection",
                    1024, new ObjectMapper());

            assertTrue(service.hasIndexedDocType("announcement"));
            assertTrue(requestBody.get().contains("doc_type"));
            assertTrue(requestBody.get().contains("announcement"));
        } finally {
            server.stop(0);
        }
    }
}
