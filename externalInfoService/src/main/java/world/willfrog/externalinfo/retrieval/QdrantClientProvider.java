package world.willfrog.externalinfo.retrieval;

import io.qdrant.client.QdrantClient;
import io.qdrant.client.QdrantGrpcClient;
import io.qdrant.client.grpc.Collections.CollectionInfo;
import io.qdrant.client.grpc.Collections.Distance;
import io.qdrant.client.grpc.Collections.PayloadSchemaInfo;
import io.qdrant.client.grpc.Collections.PayloadSchemaType;
import io.qdrant.client.grpc.Collections.VectorParams;
import io.qdrant.client.grpc.Points.UpdateResult;
import io.qdrant.client.grpc.Points.WriteOrderingType;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import world.willfrog.externalinfo.config.RagQdrantSettings;

import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 向量库 gRPC 客户端的懒构建与按当前设置热重建。
 *
 * <p>懒构建：构造客户端本身不发起网络连接，放到首次取用时再建——应用启动时向量库
 * 可能不在线，不允许因此拖垮启动。热重建：当前设置的地址或端口与已建客户端不一致时
 * （热配置改了向量库地址），先关闭旧客户端再按新地址新建。</p>
 *
 * <p>取客户端时顺带按"地址:端口:集合名:维度"为键确保集合存在：不存在就按当前维度与
 * 余弦距离建集合，再为 doc_type / ts_code / ind_name / doc_id 四个字段补建 keyword
 * 索引（先查集合已有索引，缺哪个建哪个，重复执行不报错）。确保失败后进入 30 秒冷却：
 * 冷却期内再有人取客户端直接抛 {@link VectorStoreUnavailableException}，不去连向量库，
 * 避免向量库宕机时每次调用都在锁内白等超时。</p>
 */
@Component
@Slf4j
public class QdrantClientProvider {

    /** 单次远程调用的最长等待。 */
    static final long RPC_TIMEOUT_SECONDS = 5;

    /** 建集合失败后的冷却窗口：窗口内不再重试，直接按向量库不可用处理。 */
    static final long ENSURE_FAILURE_COOLDOWN_MS = 30_000;

    /** 建集合成功后要补齐 keyword 索引的 payload 字段。 */
    private static final List<String> INDEX_FIELDS = List.of("doc_type", "ts_code", "ind_name", "doc_id");

    private final RagQdrantSettings settings;
    private QdrantClient client;
    /** 已建客户端对应的 "host:port"。 */
    private String builtAddress = "";
    /** 已完成集合确保的键（地址 + 集合名 + 维度），任一变化都要重新确保。 */
    private String ensuredKey = "";
    /** 上次集合确保失败的时刻（epoch 毫秒）；0 表示不在冷却期。 */
    private long ensureFailedAtEpochMs = 0;

    public QdrantClientProvider(RagQdrantSettings settings) {
        this.settings = settings;
    }

    /** 按当前设置取客户端；需要时重建客户端、确保集合与字段索引存在。 */
    public synchronized QdrantClient get() {
        RagQdrantSettings.Settings current = settings.current();
        String address = current.host() + ":" + current.port();
        if (client == null || !address.equals(builtAddress)) {
            if (client != null) {
                client.close();
            }
            client = createClient(current.host(), current.port());
            builtAddress = address;
            ensuredKey = "";
            log.info("[QdrantClientProvider] 已按 {}:{} 构建向量库 gRPC 客户端", current.host(), current.port());
        }
        String ensureKey = address + ":" + current.collection() + ":" + current.embeddingDim();
        if (!ensureKey.equals(ensuredKey)) {
            boolean inCooldown = ensureFailedAtEpochMs > 0
                    && System.currentTimeMillis() - ensureFailedAtEpochMs < ENSURE_FAILURE_COOLDOWN_MS;
            if (inCooldown) {
                throw new VectorStoreUnavailableException(
                        "上次建集合失败，30 秒后重试: " + ensureKey);
            }
            try {
                ensureCollection(current);
                ensuredKey = ensureKey;
                ensureFailedAtEpochMs = 0;
            } catch (Exception e) {
                ensureFailedAtEpochMs = System.currentTimeMillis();
                throw new VectorStoreUnavailableException(
                        "确保向量库集合存在失败: " + safeMessage(e), e);
            }
        }
        return client;
    }

    /** 创建 gRPC 客户端（构造本身不发起网络连接）；拆成独立方法便于测试注入桩客户端。 */
    protected QdrantClient createClient(String host, int port) {
        // 第三参 false = 不用 TLS；当前共享向量库部署没有 API key
        return new QdrantClient(QdrantGrpcClient.newBuilder(host, port, false).build());
    }

    /**
     * 确保集合与四个 keyword 索引存在。先用向量库专门的「集合是否存在」接口询问：
     * 只有服务端明确回答不存在才建集合；查询本身失败（网络、超时、权限）原因不明，
     * 直接让本次确保失败进入冷却，不能当成「集合不存在」去对已存在的集合重复建集合，
     * 否则一次网络抖动会被放大成至少 30 秒的知识库不可用。
     */
    private void ensureCollection(RagQdrantSettings.Settings current) throws Exception {
        boolean exists;
        try {
            Boolean answer = client.collectionExistsAsync(current.collection())
                    .get(RPC_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            exists = answer != null && answer;
        } catch (Exception e) {
            throw new IllegalStateException("查询向量库集合是否存在失败: " + safeMessage(e), e);
        }
        Map<String, PayloadSchemaInfo> existingIndexes;
        if (!exists) {
            client.createCollectionAsync(current.collection(), VectorParams.newBuilder()
                            .setDistance(Distance.Cosine)
                            .setSize(current.embeddingDim())
                            .build())
                    .get(RPC_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            log.info("[QdrantClientProvider] 已创建集合 {}（dim={}, Cosine）",
                    current.collection(), current.embeddingDim());
            existingIndexes = Map.of();
        } else {
            CollectionInfo info = client.getCollectionInfoAsync(current.collection())
                    .get(RPC_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            existingIndexes = info.getPayloadSchemaMap();
        }
        for (String field : INDEX_FIELDS) {
            PayloadSchemaInfo schema = existingIndexes.get(field);
            if (schema != null && schema.getDataType() == PayloadSchemaType.Keyword) {
                continue;
            }
            client.createPayloadIndexAsync(current.collection(), field,
                            PayloadSchemaType.Keyword, null, Boolean.TRUE,
                            WriteOrderingType.Weak, java.time.Duration.ofSeconds(RPC_TIMEOUT_SECONDS))
                    .get(RPC_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            log.info("[QdrantClientProvider] 已为集合 {} 的字段 {} 建立 keyword 索引",
                    current.collection(), field);
        }
    }

    @PreDestroy
    public synchronized void destroy() {
        if (client != null) {
            client.close();
            client = null;
            builtAddress = "";
            ensuredKey = "";
        }
    }

    private static String safeMessage(Throwable error) {
        String message = error.getMessage();
        return message == null || message.isBlank() ? error.getClass().getSimpleName() : message;
    }
}
