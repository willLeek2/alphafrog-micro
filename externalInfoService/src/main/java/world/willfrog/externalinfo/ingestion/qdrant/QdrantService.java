package world.willfrog.externalinfo.ingestion.qdrant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.qdrant.client.QdrantClient;
import io.qdrant.client.grpc.Common.Filter;
import lombok.extern.slf4j.Slf4j;
import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.client5.http.classic.methods.HttpPut;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.io.entity.EntityUtils;
import org.apache.hc.core5.http.io.entity.StringEntity;
import org.apache.hc.core5.util.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import world.willfrog.externalinfo.config.RagQdrantSettings;
import world.willfrog.externalinfo.ingestion.RagErrorCodes;
import world.willfrog.externalinfo.ingestion.RagOperationException;
import world.willfrog.externalinfo.retrieval.QdrantClientProvider;
import world.willfrog.externalinfo.retrieval.VectorStoreUnavailableException;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static io.qdrant.client.ConditionFactory.matchKeyword;

/**
 * 封装对 Qdrant REST API 的调用：批量写入向量点；探测某文档类型是否已有索引数据。
 *
 * <p>向量库地址、集合名与维度每次从 {@link RagQdrantSettings#current()} 取，
 * 支持热配置改地址后写入端随之切换。写入失败不再吞掉：无法连接、超时、返回非 2xx
 * 都抛 {@link RagOperationException}（VECTOR_STORE_UNAVAILABLE），切片缺向量或维度不符
 * 在发送前就拦截。建集合与冷却判断由 {@link QdrantClientProvider#get()} 负责。</p>
 */
@Service
@Slf4j
public class QdrantService {

    /** 实时探测文档类型是否有索引数据时的超时时间 */
    private static final Duration DOC_TYPE_PROBE_TIMEOUT = Duration.ofMillis(2500);

    private final RagQdrantSettings settings;
    /** 建集合与冷却判断的入口；为 null 时不做集合确保（仅无容器构造的旧测试路径）。 */
    private final QdrantClientProvider clientProvider;
    /** 无容器构造直接持有的 gRPC 客户端；为 null 时探测走 REST 兜底。 */
    private final QdrantClient grpcClient;
    private final ObjectMapper objectMapper;

    /** Spring 注入入口：建集合、冷却与客户端重建统一交给 QdrantClientProvider。 */
    @Autowired
    public QdrantService(RagQdrantSettings settings,
                         QdrantClientProvider clientProvider,
                         ObjectMapper objectMapper) {
        this.settings = settings;
        this.clientProvider = clientProvider;
        this.grpcClient = null;
        this.objectMapper = objectMapper;
    }

    /** 兼容旧测试的无容器构造：基于固定设置，gRPC 探测用传入客户端（可为 null，走 REST 兜底）。 */
    public QdrantService(RagQdrantSettings settings, ObjectMapper objectMapper, QdrantClient qdrantClient) {
        this.settings = settings;
        this.clientProvider = null;
        this.grpcClient = qdrantClient;
        this.objectMapper = objectMapper;
    }

    /**
     * 将 ingest 请求中的所有切片写入 Qdrant，返回实际写入的点数。
     *
     * <p>切片为空、任何切片缺向量或向量长度与集合维度不符时整次写入不发送，
     * 按错误码如实报错；向量库不可用（含建集合失败冷却期）同样抛错。</p>
     */
    public int upsert(RagIngestRequest request) {
        if (request.getChunks() == null || request.getChunks().isEmpty()) {
            throw new RagOperationException(RagErrorCodes.INVALID_REQUEST, 400, "chunks 不能为空");
        }
        RagQdrantSettings.Settings current = settings.current();

        List<Map<String, Object>> points = new ArrayList<>();
        List<RagIngestRequest.ChunkItem> chunks = request.getChunks();
        for (int i = 0; i < chunks.size(); i++) {
            RagIngestRequest.ChunkItem chunk = chunks.get(i);
            if (chunk.getEmbedding() == null || chunk.getEmbedding().isEmpty()) {
                // 空向量本质上也是「长度不等于集合维度」，和维度不匹配归同一个错误码，
                // 调用方按 EMBEDDING_DIM_MISMATCH 过滤维度类故障时不会漏掉它
                throw new RagOperationException(RagErrorCodes.EMBEDDING_DIM_MISMATCH, 502,
                        "第 " + (i + 1) + " 个切片没有向量");
            }
            if (chunk.getEmbedding().size() != current.embeddingDim()) {
                throw new RagOperationException(RagErrorCodes.EMBEDDING_DIM_MISMATCH, 502,
                        "第 " + (i + 1) + " 个切片向量长度 " + chunk.getEmbedding().size()
                                + " 与集合维度 " + current.embeddingDim() + " 不一致");
            }

            // 用 doc_id + 序号生成确定性 UUID
            String pointId = UUID.nameUUIDFromBytes(
                    (request.getDocId() + "_" + i).getBytes()
            ).toString();

            Map<String, Object> payload = new HashMap<>();
            if (chunk.getMetadata() != null) {
                payload.putAll(chunk.getMetadata());
            }
            payload.put("text", chunk.getText());
            payload.put("doc_type", request.getDocType());
            payload.put("chunk_index", i);
            // 对账按文档统计点数需要 doc_id，任何写入路径都必须带上
            payload.put("doc_id", request.getDocId());

            points.add(Map.of(
                    "id", pointId,
                    "vector", chunk.getEmbedding(),
                    "payload", payload
            ));
        }

        if (clientProvider != null) {
            // 触发建集合与冷却判断：建集合失败或冷却期内抛出的向量库不可用异常
            // 统一转成 VECTOR_STORE_UNAVAILABLE(502)，两条写入入口（内网 HTTP 与 Dubbo）
            // 都按 RagOperationException 的状态码如实返回，不再漏进兜底分支回 500 INTERNAL
            try {
                clientProvider.get();
            } catch (VectorStoreUnavailableException e) {
                throw new RagOperationException(RagErrorCodes.VECTOR_STORE_UNAVAILABLE, 502,
                        "向量库客户端不可用: " + e.getMessage(), e);
            }
        }

        try (CloseableHttpClient client = buildHttpClient()) {
            Map<String, Object> body = Map.of("points", points);
            HttpPut putReq = new HttpPut(
                    buildBaseUrl(current) + "/collections/" + current.collection() + "/points?wait=true"
            );
            putReq.setEntity(new StringEntity(objectMapper.writeValueAsString(body), ContentType.APPLICATION_JSON));

            try (ClassicHttpResponse resp = client.execute(putReq)) {
                int status = resp.getCode();
                String respBody = EntityUtils.toString(resp.getEntity());
                if (status >= 200 && status < 300) {
                    log.debug("[QdrantService] Upserted {} points for doc_id={}",
                            points.size(), request.getDocId());
                    return points.size();
                }
                throw new RagOperationException(RagErrorCodes.VECTOR_STORE_UNAVAILABLE, 502,
                        "向量库写入返回非 2xx: status=" + status + " body=" + respBody);
            }
        } catch (RagOperationException e) {
            throw e;
        } catch (Exception e) {
            log.error("[QdrantService] Upsert error for doc_id={}: {}", request.getDocId(), e.getMessage(), e);
            throw new RagOperationException(RagErrorCodes.VECTOR_STORE_UNAVAILABLE, 502,
                    "向量库写入失败: " + e.getMessage(), e);
        }
    }

    /**
     * 实时探测集合中是否存在 payload.doc_type 等于指定值的数据。
     *
     * <p>带短超时（2.5 秒）；连接失败、超时、冷却期内、集合不存在等情况都返回 false
     * 并记录警告日志，不向调用方抛出异常。</p>
     */
    public boolean hasIndexedDocType(String docType) {
        if (docType == null || docType.isBlank()) {
            return false;
        }
        String normalized = docType.trim();
        if (clientProvider != null) {
            try {
                return hasIndexedDocTypeByGrpc(clientProvider.get(), normalized);
            } catch (Exception e) {
                log.warn("[QdrantService] 向量库客户端不可用，探测文档类型索引失败: docType={}, error={}",
                        normalized, e.getMessage());
                return false;
            }
        }
        if (grpcClient != null) {
            return hasIndexedDocTypeByGrpc(grpcClient, normalized);
        }
        return hasIndexedDocTypeByRest(normalized);
    }

    private boolean hasIndexedDocTypeByGrpc(QdrantClient client, String docType) {
        try {
            Filter filter = Filter.newBuilder()
                    .addMust(matchKeyword("doc_type", docType))
                    .build();
            Long count = client.countAsync(settings.current().collection(), filter, true, DOC_TYPE_PROBE_TIMEOUT)
                    .get(DOC_TYPE_PROBE_TIMEOUT.toMillis() + 500, TimeUnit.MILLISECONDS);
            return count != null && count > 0;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("[QdrantService] 探测文档类型索引被中断: docType={}, collection={}",
                    docType, settings.current().collection());
            return false;
        } catch (Exception e) {
            log.warn("[QdrantService] 探测文档类型索引失败: docType={}, collection={}, error={}",
                    docType, settings.current().collection(), e.getMessage());
            return false;
        }
    }

    /** 没有 gRPC 客户端时的 REST 兜底探测，同样使用短超时。 */
    private boolean hasIndexedDocTypeByRest(String docType) {
        RequestConfig config = RequestConfig.custom()
                .setConnectTimeout(Timeout.ofMilliseconds(2500))
                .setResponseTimeout(Timeout.ofMilliseconds(2500))
                .build();
        RagQdrantSettings.Settings current = settings.current();
        try (CloseableHttpClient client = HttpClients.custom().setDefaultRequestConfig(config).build()) {
            Map<String, Object> filter = Map.of(
                    "must", List.of(Map.of(
                            "key", "doc_type",
                            "match", Map.of("value", docType)
                    ))
            );
            Map<String, Object> body = Map.of("filter", filter, "exact", true);
            HttpPost postReq = new HttpPost(
                    buildBaseUrl(current) + "/collections/" + current.collection() + "/points/count");
            postReq.setEntity(new StringEntity(objectMapper.writeValueAsString(body), ContentType.APPLICATION_JSON));
            try (ClassicHttpResponse resp = client.execute(postReq)) {
                int status = resp.getCode();
                String respBody = EntityUtils.toString(resp.getEntity());
                if (status != 200) {
                    log.warn("[QdrantService] 探测文档类型索引失败: docType={}, collection={}, status={}, body={}",
                            docType, current.collection(), status, respBody);
                    return false;
                }
                JsonNode root = objectMapper.readTree(respBody);
                JsonNode countNode = root == null ? null : root.path("result").path("count");
                return countNode != null && countNode.asLong(0) > 0;
            }
        } catch (Exception e) {
            log.warn("[QdrantService] 探测文档类型索引失败: docType={}, collection={}, error={}",
                    docType, current.collection(), e.getMessage());
            return false;
        }
    }

    private CloseableHttpClient buildHttpClient() {
        RequestConfig config = RequestConfig.custom()
                .setConnectTimeout(Timeout.ofSeconds(5))
                .setResponseTimeout(Timeout.ofSeconds(20))
                .build();
        return HttpClients.custom().setDefaultRequestConfig(config).build();
    }

    private static String buildBaseUrl(RagQdrantSettings.Settings current) {
        return "http://" + current.host() + ":" + current.httpPort();
    }

    public String getCollectionName() {
        return settings.current().collection();
    }

    public String getBaseUrl() {
        return buildBaseUrl(settings.current());
    }
}
