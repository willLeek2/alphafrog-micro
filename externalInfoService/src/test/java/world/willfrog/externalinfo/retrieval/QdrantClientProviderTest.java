package world.willfrog.externalinfo.retrieval;

import com.google.common.util.concurrent.Futures;
import io.qdrant.client.QdrantClient;
import io.qdrant.client.grpc.Collections.CollectionInfo;
import io.qdrant.client.grpc.Collections.CollectionOperationResponse;
import io.qdrant.client.grpc.Collections.Distance;
import io.qdrant.client.grpc.Collections.PayloadSchemaInfo;
import io.qdrant.client.grpc.Collections.PayloadSchemaType;
import io.qdrant.client.grpc.Collections.VectorParams;
import io.qdrant.client.grpc.Points.UpdateResult;
import io.qdrant.client.grpc.Points.WriteOrderingType;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.externalinfo.config.RagQdrantSettings;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class QdrantClientProviderTest {

    /** 记录每次客户端构建的测试桩：客户端本身不发起任何网络连接。 */
    private static class StubbedProvider extends QdrantClientProvider {
        final List<QdrantClient> builtClients = new ArrayList<>();

        StubbedProvider(RagQdrantSettings settings) {
            super(settings);
        }

        @Override
        protected QdrantClient createClient(String host, int port) {
            QdrantClient mock = mock(QdrantClient.class);
            stubMissingCollectionSoEnsureCreatesIt(mock);
            builtClients.add(mock);
            return mock;
        }
    }

    @Test
    void shouldBuildClientLazilyAndReuseForSameSettings() {
        RagQdrantSettings settings = new RagQdrantSettings("h1", 6334, 6333, "coll", 1024);
        StubbedProvider provider = new StubbedProvider(settings);

        QdrantClient first = provider.get();
        assertThat(provider.builtClients).hasSize(1);
        assertThat(provider.builtClients.get(0)).isSameAs(first);

        // 同一设置再次取用：不重建客户端、不重复确保集合
        QdrantClient second = provider.get();
        assertThat(second).isSameAs(first);
        assertThat(provider.builtClients).hasSize(1);
        QdrantClient mock = provider.builtClients.get(0);
        verify(mock, times(1)).collectionExistsAsync("coll");
        verify(mock, times(1)).createPayloadIndexAsync(eq("coll"), eq("doc_id"),
                eq(PayloadSchemaType.Keyword), isNull(), eq(Boolean.TRUE),
                eq(WriteOrderingType.Weak), any(Duration.class));
    }

    @Test
    void shouldRebuildClientWhenAddressChanges() {
        RagQdrantSettings settings = new RagQdrantSettings("h1", 6334, 6333, "coll", 1024);
        StubbedProvider provider = new StubbedProvider(settings);
        QdrantClient first = provider.get();

        settings.override("h2", 6334, 6333, "coll", 1024);
        QdrantClient second = provider.get();

        assertThat(provider.builtClients).hasSize(2);
        assertThat(second).isNotSameAs(first);
        // 旧客户端在重建时被关闭
        verify(first, times(1)).close();
    }

    @Test
    void shouldCreateCollectionOnlyWhenServerSaysNotExists() {
        RagQdrantSettings settings = new RagQdrantSettings("h1", 6334, 6333, "coll", 768);
        StubbedProvider provider = new StubbedProvider(settings);
        provider.get();

        QdrantClient mock = provider.builtClients.get(0);
        verify(mock, times(1)).collectionExistsAsync("coll");
        // 集合不存在时不再去查集合信息，直接建集合
        verify(mock, times(0)).getCollectionInfoAsync(anyString());
        ArgumentCaptor<VectorParams> paramsCaptor = ArgumentCaptor.forClass(VectorParams.class);
        verify(mock).createCollectionAsync(eq("coll"), paramsCaptor.capture());
        assertThat(paramsCaptor.getValue().getSize()).isEqualTo(768);
        assertThat(paramsCaptor.getValue().getDistance()).isEqualTo(Distance.Cosine);
        // 新集合没有已有索引：四个字段全部补建
        for (String field : List.of("doc_type", "ts_code", "ind_name", "doc_id")) {
            verify(mock).createPayloadIndexAsync(eq("coll"), eq(field),
                    eq(PayloadSchemaType.Keyword), isNull(), eq(Boolean.TRUE),
                    eq(WriteOrderingType.Weak), any(Duration.class));
        }
    }

    @Test
    void shouldNotCreateCollectionWhenExistenceQueryFails() {
        RagQdrantSettings settings = new RagQdrantSettings("h1", 6334, 6333, "coll", 1024);
        StubbedProvider provider = new StubbedProvider(settings) {
            @Override
            protected QdrantClient createClient(String host, int port) {
                QdrantClient mock = mock(QdrantClient.class);
                // 「集合是否存在」查询本身失败（网络抖动、超时）：原因不明
                when(mock.collectionExistsAsync(anyString()))
                        .thenReturn(Futures.<Boolean>immediateFailedFuture(
                                new IllegalStateException("连接抖动")));
                builtClients.add(mock);
                return mock;
            }
        };

        VectorStoreUnavailableException failure = assertThrows(
                VectorStoreUnavailableException.class, provider::get);

        QdrantClient mock = provider.builtClients.get(0);
        assertTrue(failure.getMessage().contains("查询向量库集合是否存在失败"));
        // 绝不能把查询失败当成「集合不存在」去建集合：集合很可能已经存在，重复建会失败
        verify(mock, times(0)).createCollectionAsync(anyString(), any(VectorParams.class));
        verify(mock, times(0)).createPayloadIndexAsync(anyString(), anyString(),
                any(PayloadSchemaType.class), any(), any(), any(), any(Duration.class));
        verify(mock, times(0)).getCollectionInfoAsync(anyString());
    }

    @Test
    void shouldCreateOnlyMissingIndexes() {
        RagQdrantSettings settings = new RagQdrantSettings("h1", 6334, 6333, "coll", 1024);
        StubbedProvider provider = new StubbedProvider(settings) {
            @Override
            protected QdrantClient createClient(String host, int port) {
                QdrantClient mock = mock(QdrantClient.class);
                // 集合已存在，doc_type / ts_code / ind_name 已是 keyword 索引，缺 doc_id
                when(mock.collectionExistsAsync(anyString())).thenReturn(Futures.immediateFuture(true));
                CollectionInfo info = CollectionInfo.newBuilder()
                        .putPayloadSchema("doc_type", PayloadSchemaInfo.newBuilder()
                                .setDataType(PayloadSchemaType.Keyword).build())
                        .putPayloadSchema("ts_code", PayloadSchemaInfo.newBuilder()
                                .setDataType(PayloadSchemaType.Keyword).build())
                        .putPayloadSchema("ind_name", PayloadSchemaInfo.newBuilder()
                                .setDataType(PayloadSchemaType.Keyword).build())
                        .build();
                when(mock.getCollectionInfoAsync(anyString()))
                        .thenReturn(Futures.immediateFuture(info));
                when(mock.createPayloadIndexAsync(anyString(), anyString(), any(PayloadSchemaType.class),
                        any(), any(), any(), any(Duration.class)))
                        .thenReturn(Futures.immediateFuture(UpdateResult.getDefaultInstance()));
                builtClients.add(mock);
                return mock;
            }
        };

        provider.get();

        QdrantClient mock = provider.builtClients.get(0);
        verify(mock).createPayloadIndexAsync(eq("coll"), eq("doc_id"),
                eq(PayloadSchemaType.Keyword), isNull(), eq(Boolean.TRUE),
                eq(WriteOrderingType.Weak), any(Duration.class));
        verify(mock, times(1)).createPayloadIndexAsync(anyString(), anyString(),
                any(PayloadSchemaType.class), any(), any(), any(), any(Duration.class));
        verify(mock, times(0)).createCollectionAsync(anyString(), any(VectorParams.class));
    }

    @Test
    void shouldEnterCooldownAfterEnsureFailureAndRetryAfterCooldown() {
        RagQdrantSettings settings = new RagQdrantSettings("h1", 6334, 6333, "coll", 1024);
        StubbedProvider provider = new StubbedProvider(settings) {
            @Override
            protected QdrantClient createClient(String host, int port) {
                QdrantClient mock = mock(QdrantClient.class);
                when(mock.collectionExistsAsync(anyString()))
                        .thenReturn(Futures.<Boolean>immediateFailedFuture(
                                new IllegalStateException("连接不上向量库")));
                builtClients.add(mock);
                return mock;
            }
        };

        // 第一次取用：确保集合失败，抛向量库不可用
        VectorStoreUnavailableException firstFailure = assertThrows(
                VectorStoreUnavailableException.class, provider::get);
        assertTrue(firstFailure.getMessage().contains("确保向量库集合存在失败"));

        QdrantClient mock = provider.builtClients.get(0);
        verify(mock, times(1)).collectionExistsAsync(anyString());

        // 冷却期内再取：直接抛冷却提示，不再调用远程
        VectorStoreUnavailableException cooldown = assertThrows(
                VectorStoreUnavailableException.class, provider::get);
        assertTrue(cooldown.getMessage().contains("上次建集合失败，30 秒后重试"));
        verify(mock, times(1)).collectionExistsAsync(anyString());

        // 冷却期过后：重试确保（模拟时间流逝：把失败时刻拨回冷却窗口之前）
        ReflectionTestUtils.setField(provider, "ensureFailedAtEpochMs",
                System.currentTimeMillis() - QdrantClientProvider.ENSURE_FAILURE_COOLDOWN_MS - 1000);
        assertThrows(VectorStoreUnavailableException.class, provider::get);
        verify(mock, times(2)).collectionExistsAsync(anyString());
    }

    @Test
    void shouldReEnsureWhenCollectionOrDimChangesWithoutRebuildingClient() {
        RagQdrantSettings settings = new RagQdrantSettings("h1", 6334, 6333, "coll", 1024);
        StubbedProvider provider = new StubbedProvider(settings);
        provider.get();

        // 集合名变化：客户端地址没变，不重建，但要重新确保集合
        settings.override("h1", 6334, 6333, "coll2", 1024);
        QdrantClient sameClient = provider.get();
        assertThat(provider.builtClients).hasSize(1);
        verify(sameClient, times(1)).collectionExistsAsync("coll2");

        // 维度变化：同样要重新确保
        verify(sameClient, times(1)).collectionExistsAsync("coll");
        settings.override("h1", 6334, 6333, "coll2", 1536);
        provider.get();
        verify(sameClient, times(2)).collectionExistsAsync("coll2");
    }

    @Test
    void destroyShouldCloseClient() {
        RagQdrantSettings settings = new RagQdrantSettings("h1", 6334, 6333, "coll", 1024);
        StubbedProvider provider = new StubbedProvider(settings);
        provider.get();
        provider.destroy();
        verify(provider.builtClients.get(0), times(1)).close();
    }

    /** 服务端回答集合不存在、创建与建索引都成功：完整走一遍确保流程。 */
    private static void stubMissingCollectionSoEnsureCreatesIt(QdrantClient mock) {
        when(mock.collectionExistsAsync(anyString())).thenReturn(Futures.immediateFuture(false));
        when(mock.createCollectionAsync(anyString(), any(VectorParams.class)))
                .thenReturn(Futures.immediateFuture(CollectionOperationResponse.getDefaultInstance()));
        when(mock.createPayloadIndexAsync(anyString(), anyString(), any(PayloadSchemaType.class),
                any(), any(), any(), any(Duration.class)))
                .thenReturn(Futures.immediateFuture(UpdateResult.getDefaultInstance()));
    }
}
