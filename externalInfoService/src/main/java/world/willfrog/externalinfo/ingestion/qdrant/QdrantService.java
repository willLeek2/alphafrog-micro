package world.willfrog.externalinfo.ingestion.qdrant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.qdrant.client.QdrantClient;
import io.qdrant.client.grpc.Common.Filter;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.apache.hc.client5.http.classic.methods.HttpGet;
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
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static io.qdrant.client.ConditionFactory.matchKeyword;

/**
 * 封装对 Qdrant REST API 的调用：建集合、批量写入向量点。
 */
@Service
@Slf4j
public class QdrantService {

    /** 实时探测文档类型是否有索引数据时的超时时间 */
    private static final Duration DOC_TYPE_PROBE_TIMEOUT = Duration.ofMillis(2500);

    private final String baseUrl;
    private final String collectionName;
    private final int embeddingDim;
    private final ObjectMapper objectMapper;
    private final QdrantClient qdrantClient;

    /** 兼容旧构造方式（无 QdrantClient，探测走 REST 兜底）。 */
    public QdrantService(
            String qdrantHost,
            int qdrantPort,
            String collectionName,
            int embeddingDim,
            ObjectMapper objectMapper) {
        this(qdrantHost, qdrantPort, collectionName, embeddingDim, objectMapper, (QdrantClient) null);
    }

    /** Spring 注入入口：集合名统一读取 alphafrog.rag.qdrant.collection，并兼容旧 ingest 属性名。 */
    @Autowired
    public QdrantService(
            @Value("${alphafrog.rag.ingest.qdrant-host:shared-qdrant}") String qdrantHost,
            @Value("${alphafrog.rag.ingest.qdrant-http-port:6333}") int qdrantPort,
            @Value("${alphafrog.rag.qdrant.collection:${alphafrog.rag.ingest.qdrant-collection:alphafrog_rag}}")
            String collectionName,
            @Value("${alphafrog.rag.ingest.embedding-dim:1024}") int embeddingDim,
            ObjectMapper objectMapper,
            ObjectProvider<QdrantClient> qdrantClientProvider) {
        this(qdrantHost, qdrantPort, collectionName, embeddingDim, objectMapper,
                qdrantClientProvider == null ? null : qdrantClientProvider.getIfAvailable());
    }

    public QdrantService(
            String qdrantHost,
            int qdrantPort,
            String collectionName,
            int embeddingDim,
            ObjectMapper objectMapper,
            QdrantClient qdrantClient) {
        this.baseUrl = "http://" + qdrantHost + ":" + qdrantPort;
        this.collectionName = collectionName;
        this.embeddingDim = embeddingDim;
        this.objectMapper = objectMapper;
        this.qdrantClient = qdrantClient;
    }

    /**
     * 服务启动后确保 Qdrant collection 存在（不存在则创建）。
     */
    @PostConstruct
    public void ensureCollection() {
        try (CloseableHttpClient client = buildHttpClient()) {
            // 先检查 collection 是否存在
            HttpGet getReq = new HttpGet(baseUrl + "/collections/" + collectionName);
            try (ClassicHttpResponse resp = client.execute(getReq)) {
                int status = resp.getCode();
                EntityUtils.consume(resp.getEntity());
                if (status == 200) {
                    log.info("[QdrantService] Collection '{}' already exists", collectionName);
                    return;
                }
            }

            // 创建 collection
            Map<String, Object> body = Map.of(
                    "vectors", Map.of(
                            "size", embeddingDim,
                            "distance", "Cosine"
                    )
            );
            HttpPut putReq = new HttpPut(baseUrl + "/collections/" + collectionName);
            putReq.setEntity(new StringEntity(objectMapper.writeValueAsString(body), ContentType.APPLICATION_JSON));

            try (ClassicHttpResponse resp = client.execute(putReq)) {
                int status = resp.getCode();
                String respBody = EntityUtils.toString(resp.getEntity());
                if (status == 200) {
                    log.info("[QdrantService] Created collection '{}' dim={}", collectionName, embeddingDim);
                } else {
                    log.warn("[QdrantService] Failed to create collection '{}': status={} body={}",
                            collectionName, status, respBody);
                }
            }
        } catch (Exception e) {
            log.warn("[QdrantService] Could not ensure collection '{}', Qdrant may not be available: {}",
                    collectionName, e.getMessage());
        }
    }

    /**
     * 将 ingest 请求中的所有 chunk 写入 Qdrant，返回成功写入的点数。
     */
    public int upsert(RagIngestRequest request) {
        if (request.getChunks() == null || request.getChunks().isEmpty()) {
            return 0;
        }

        List<Map<String, Object>> points = new ArrayList<>();
        for (int i = 0; i < request.getChunks().size(); i++) {
            RagIngestRequest.ChunkItem chunk = request.getChunks().get(i);
            if (chunk.getEmbedding() == null || chunk.getEmbedding().isEmpty()) {
                continue;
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

            points.add(Map.of(
                    "id", pointId,
                    "vector", chunk.getEmbedding(),
                    "payload", payload
            ));
        }

        if (points.isEmpty()) {
            return 0;
        }

        try (CloseableHttpClient client = buildHttpClient()) {
            Map<String, Object> body = Map.of("points", points);
            HttpPut putReq = new HttpPut(
                    baseUrl + "/collections/" + collectionName + "/points?wait=true"
            );
            putReq.setEntity(new StringEntity(objectMapper.writeValueAsString(body), ContentType.APPLICATION_JSON));

            try (ClassicHttpResponse resp = client.execute(putReq)) {
                int status = resp.getCode();
                String respBody = EntityUtils.toString(resp.getEntity());
                if (status == 200) {
                    log.debug("[QdrantService] Upserted {} points for doc_id={}", points.size(), request.getDocId());
                    return points.size();
                } else {
                    log.warn("[QdrantService] Upsert failed for doc_id={}: status={} body={}",
                            request.getDocId(), status, respBody);
                    return 0;
                }
            }
        } catch (Exception e) {
            log.error("[QdrantService] Upsert error for doc_id={}: {}", request.getDocId(), e.getMessage(), e);
            return 0;
        }
    }

    /**
     * 实时探测集合中是否存在 payload.doc_type 等于指定值的数据。
     *
     * <p>带短超时（2.5 秒）；连接失败、超时、集合不存在等情况都返回 false 并记录警告日志，
     * 不向调用方抛出异常。</p>
     */
    public boolean hasIndexedDocType(String docType) {
        if (docType == null || docType.isBlank()) {
            return false;
        }
        String normalized = docType.trim();
        if (qdrantClient != null) {
            return hasIndexedDocTypeByGrpc(normalized);
        }
        return hasIndexedDocTypeByRest(normalized);
    }

    private boolean hasIndexedDocTypeByGrpc(String docType) {
        try {
            Filter filter = Filter.newBuilder()
                    .addMust(matchKeyword("doc_type", docType))
                    .build();
            Long count = qdrantClient.countAsync(collectionName, filter, true, DOC_TYPE_PROBE_TIMEOUT)
                    .get(DOC_TYPE_PROBE_TIMEOUT.toMillis() + 500, TimeUnit.MILLISECONDS);
            return count != null && count > 0;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("[QdrantService] 探测文档类型索引被中断: docType={}, collection={}",
                    docType, collectionName);
            return false;
        } catch (Exception e) {
            log.warn("[QdrantService] 探测文档类型索引失败: docType={}, collection={}, error={}",
                    docType, collectionName, e.getMessage());
            return false;
        }
    }

    /** 没有 QdrantClient Bean 时的 REST 兜底探测，同样使用短超时。 */
    private boolean hasIndexedDocTypeByRest(String docType) {
        RequestConfig config = RequestConfig.custom()
                .setConnectTimeout(Timeout.ofMilliseconds(2500))
                .setResponseTimeout(Timeout.ofMilliseconds(2500))
                .build();
        try (CloseableHttpClient client = HttpClients.custom().setDefaultRequestConfig(config).build()) {
            Map<String, Object> filter = Map.of(
                    "must", List.of(Map.of(
                            "key", "doc_type",
                            "match", Map.of("value", docType)
                    ))
            );
            Map<String, Object> body = Map.of("filter", filter, "exact", true);
            HttpPost postReq = new HttpPost(baseUrl + "/collections/" + collectionName + "/points/count");
            postReq.setEntity(new StringEntity(objectMapper.writeValueAsString(body), ContentType.APPLICATION_JSON));
            try (ClassicHttpResponse resp = client.execute(postReq)) {
                int status = resp.getCode();
                String respBody = EntityUtils.toString(resp.getEntity());
                if (status != 200) {
                    log.warn("[QdrantService] 探测文档类型索引失败: docType={}, collection={}, status={}, body={}",
                            docType, collectionName, status, respBody);
                    return false;
                }
                JsonNode root = objectMapper.readTree(respBody);
                JsonNode countNode = root == null ? null : root.path("result").path("count");
                return countNode != null && countNode.asLong(0) > 0;
            }
        } catch (Exception e) {
            log.warn("[QdrantService] 探测文档类型索引失败: docType={}, collection={}, error={}",
                    docType, collectionName, e.getMessage());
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

    public String getCollectionName() {
        return collectionName;
    }

    public String getBaseUrl() {
        return baseUrl;
    }
}
