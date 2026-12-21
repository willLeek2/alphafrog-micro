package world.willfrog.externalinfo.retrieval;

import io.qdrant.client.QdrantClient;
import io.qdrant.client.grpc.Common.Filter;
import io.qdrant.client.grpc.JsonWithInt.Value;
import io.qdrant.client.grpc.Points.ScoredPoint;
import io.qdrant.client.grpc.Points.SearchPoints;
import io.qdrant.client.grpc.Points.WithPayloadSelector;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagSearchRequest;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagSearchResponse;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagSearchResultItem;
import world.willfrog.externalinfo.config.RagFeatureSwitch;
import world.willfrog.externalinfo.config.RagQdrantSettings;
import world.willfrog.externalinfo.ingestion.RagErrorCodes;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static io.qdrant.client.ConditionFactory.matchKeyword;
import static io.qdrant.client.ConditionFactory.matchKeywords;

@Service
@Slf4j
public class RagSearchServiceImpl {

    private static final int DEFAULT_TOP_K = 5;

    /** 检索 gRPC 调用的最长等待。 */
    private static final long SEARCH_TIMEOUT_SECONDS = 5;

    private final RagQdrantSettings settings;
    private final QdrantClientProvider clientProvider;
    private final RagFeatureSwitch featureSwitch;
    private final EmbeddingApiClient embeddingApiClient;

    @Autowired
    public RagSearchServiceImpl(RagQdrantSettings settings,
                                QdrantClientProvider clientProvider,
                                RagFeatureSwitch featureSwitch,
                                EmbeddingApiClient embeddingApiClient) {
        this.settings = settings;
        this.clientProvider = clientProvider;
        this.featureSwitch = featureSwitch;
        this.embeddingApiClient = embeddingApiClient;
    }

    public RagSearchResponse ragSearch(RagSearchRequest request) {
        // 开关对象缺失按完全关闭处理（与 KnowledgeBaseChannelProvider、WebSearchOrchestrator 方向一致）：
        // 拿不到开关就不判断放行、不调向量化服务、不连向量库，直接按未开放返回
        if (featureSwitch == null || featureSwitch.isFullyClosed()) {
            log.info("知识库完全关闭，检索按功能未开放返回: query={}", request.getQueryText());
            return RagSearchResponse.newBuilder()
                    .setTotal(0)
                    .setErrorCode(RagErrorCodes.RAG_FEATURE_DISABLED)
                    .setErrorMessage("知识库功能未开放（总开关关闭且白名单为空）")
                    .build();
        }
        try {
            int topK = request.getTopK() > 0 ? request.getTopK() : DEFAULT_TOP_K;
            List<Float> queryVec;
            try {
                queryVec = embeddingApiClient.embed(request.getQueryText());
            } catch (Exception e) {
                log.warn("向量化服务调用失败: {}", e.getMessage());
                return errorResponse(RagErrorCodes.EMBEDDING_UNAVAILABLE,
                        "向量化服务调用失败: " + safeMessage(e));
            }

            SearchPoints.Builder builder = SearchPoints.newBuilder()
                    .setCollectionName(settings.current().collection())
                    .addAllVector(queryVec)
                    .setLimit(topK)
                    .setWithPayload(WithPayloadSelector.newBuilder().setEnable(true).build());

            Filter.Builder filterBuilder = Filter.newBuilder();
            boolean hasFilter = false;
            List<String> docTypes = normalizeDocTypes(request.getDocTypesList());
            if (!docTypes.isEmpty()) {
                // doc_types 非空时优先于 doc_type，按"任一匹配"过滤
                filterBuilder.addMust(matchKeywords("doc_type", docTypes));
                hasFilter = true;
            } else if (!request.getDocType().isBlank()) {
                filterBuilder.addMust(matchKeyword("doc_type", request.getDocType()));
                hasFilter = true;
            }
            if (!request.getTsCode().isBlank()) {
                filterBuilder.addMust(matchKeyword("ts_code", request.getTsCode()));
                hasFilter = true;
            }
            if (!request.getIndName().isBlank()) {
                filterBuilder.addMust(matchKeyword("ind_name", request.getIndName()));
                hasFilter = true;
            }
            if (hasFilter) {
                builder.setFilter(filterBuilder.build());
            }

            List<ScoredPoint> points;
            try {
                // get() 同时负责建集合与冷却判断，冷却期内抛 VectorStoreUnavailableException
                QdrantClient client = clientProvider.get();
                points = client.searchAsync(builder.build())
                        .get(SEARCH_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return errorResponse(RagErrorCodes.VECTOR_STORE_UNAVAILABLE, "向量库检索被中断");
            } catch (Exception e) {
                log.warn("向量库检索失败: {}", e.getMessage());
                return errorResponse(RagErrorCodes.VECTOR_STORE_UNAVAILABLE,
                        "向量库检索失败: " + safeMessage(e));
            }

            List<RagSearchResultItem> items = new ArrayList<>();
            for (ScoredPoint p : points) {
                Map<String, Value> pl = p.getPayloadMap();
                items.add(RagSearchResultItem.newBuilder()
                        .setScore(p.getScore())
                        .setDocType(getString(pl, "doc_type"))
                        .setTsCode(getString(pl, "ts_code"))
                        .setIndName(getString(pl, "ind_name"))
                        .setTitle(getString(pl, "title"))
                        // ingestion 侧用 ann_date（公告）或 trade_date（研报），且以 BIGINT ms 存储
                        .setDate(getDate(pl))
                        // ingestion 侧 chunk 文本存于 "text" 字段
                        .setChunkText(getString(pl, "text"))
                        .setOssUrl(getString(pl, "oss_url"))
                        .setChunkIndex(getInt(pl, "chunk_index"))
                        .build());
            }
            return RagSearchResponse.newBuilder()
                    .addAllItems(items)
                    .setTotal(items.size())
                    .build();
        } catch (Exception e) {
            log.error("RagSearch failed", e);
            return errorResponse(RagErrorCodes.INTERNAL, "知识库检索内部错误: " + safeMessage(e));
        }
    }

    /** 构造失败响应：total 为 0，带固定错误码与给人看的原因说明。 */
    private static RagSearchResponse errorResponse(String errorCode, String errorMessage) {
        return RagSearchResponse.newBuilder()
                .setTotal(0)
                .setErrorCode(errorCode)
                .setErrorMessage(errorMessage)
                .build();
    }

    private static String safeMessage(Throwable error) {
        String message = error.getMessage();
        return message == null || message.isBlank() ? error.getClass().getSimpleName() : message;
    }

    /** 过滤空白项并去重，保持原有顺序。 */
    private static List<String> normalizeDocTypes(List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        List<String> cleaned = new ArrayList<>();
        for (String item : raw) {
            if (item != null && !item.isBlank()) {
                String value = item.trim();
                if (!cleaned.contains(value)) {
                    cleaned.add(value);
                }
            }
        }
        return cleaned;
    }

    public String getCollectionName() {
        return settings.current().collection();
    }

    private String getString(Map<String, Value> payload, String key) {
        Value v = payload.get(key);
        return v != null ? v.getStringValue() : "";
    }

    private int getInt(Map<String, Value> payload, String key) {
        Value v = payload.get(key);
        if (v == null) {
            return 0;
        }
        if (v.hasIntegerValue()) {
            long value = v.getIntegerValue();
            if (value < Integer.MIN_VALUE) {
                return Integer.MIN_VALUE;
            }
            if (value > Integer.MAX_VALUE) {
                return Integer.MAX_VALUE;
            }
            return (int) value;
        }
        if (v.hasDoubleValue()) {
            return (int) v.getDoubleValue();
        }
        if (!v.getStringValue().isBlank()) {
            try {
                return Integer.parseInt(v.getStringValue());
            } catch (NumberFormatException ignored) {
                return 0;
            }
        }
        return 0;
    }

    /**
     * 从 payload 中读取日期值。
     * ingestion 侧：公告存 "ann_date"、研报存 "trade_date"，均为 BIGINT ms 时间戳。
     * 优先取 ann_date，其次 trade_date，两者均为整数时直接返回数字字符串。
     */
    private String getDate(Map<String, Value> payload) {
        for (String key : new String[]{"ann_date", "trade_date"}) {
            Value v = payload.get(key);
            if (v == null) {
                continue;
            }
            // 字符串类型（兼容未来可能改为字符串存储的情况）
            String s = v.getStringValue();
            if (!s.isBlank()) {
                return s;
            }
            // 整数类型（当前 ingestion 以 BIGINT ms 写入）
            if (v.getIntegerValue() != 0) {
                return String.valueOf(v.getIntegerValue());
            }
        }
        return "";
    }
}
