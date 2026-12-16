package world.willfrog.externalinfo.reconciliation;

import com.aliyun.oss.OSS;
import io.qdrant.client.QdrantClient;
import io.qdrant.client.WithPayloadSelectorFactory;
import io.qdrant.client.grpc.Common.Filter;
import io.qdrant.client.grpc.Common.PointId;
import io.qdrant.client.grpc.JsonWithInt.Value;
import io.qdrant.client.grpc.Points.ScrollPoints;
import io.qdrant.client.grpc.Points.ScrollResponse;
import io.qdrant.client.grpc.Points.RetrievedPoint;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagReconcileDocMismatch;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagReconcileRpcResponse;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagReconcileTableReport;
import world.willfrog.externalinfo.config.RagQdrantSettings;
import world.willfrog.externalinfo.ingestion.db.RagRecordService;
import world.willfrog.externalinfo.ingestion.oss.OssUploadService;
import world.willfrog.externalinfo.retrieval.QdrantClientProvider;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static io.qdrant.client.ConditionFactory.matchKeyword;

/**
 * 知识库对账：数据库两张记录表与向量库集合之间的双向核对，供试点验收使用。
 *
 * <p>核对内容：
 * <ul>
 *   <li>两表按阶段计数（待处理 / 已上传未向量化 / 已向量化）</li>
 *   <li>向量库精确总点数、按文档类型点数、每个 doc_id 的点数分布、没有 doc_id 的旧点数</li>
 *   <li>missing_in_vector_store：数据库已向量化、向量库里没有对应点</li>
 *   <li>orphan_in_vector_store：向量库里有点、数据库里没有对应的已向量化记录</li>
 *   <li>object_missing / object_check_failed：已向量化记录的对象在对象存储里查不到 / 检查本身失败</li>
 * </ul>
 *
 * <p>数据库与对象存储逐条检查互不短路：单条对象检查失败只记入 object_check_failed，
 * 不影响其余记录。对象检查一次对账只建一个 OSS 客户端，用 8 并发的固定线程池查询，
 * 输出顺序仍与数据库遍历顺序一致。向量库访问失败（连不上、超时、建集合冷却期）直接抛异常，
 * 由调用方按服务不可用返回，不产出半份对账结果。</p>
 */
@Service
@Slf4j
public class RagReconcileService {

    /** 参与对账的两张记录表对应的文档类型，与 RagRecordService 的分表一一对应。 */
    private static final List<String> DOC_TYPES = List.of("announcement", "research_report");

    private static final String ANN_DOC_ID_PREFIX = "ann_";
    private static final String REPORT_DOC_ID_PREFIX = "report_";

    /** scroll 每页拉取的点数。 */
    private static final int SCROLL_PAGE_SIZE = 1024;

    /** 单次远程调用最长等待，与 QdrantClientProvider 口径一致。 */
    private static final long RPC_TIMEOUT_SECONDS = 5;

    /** 翻页保护上限：正常远小于此值，防住向量库返回异常时死循环。 */
    private static final int MAX_SCROLL_PAGES = 10_000;

    /** 对象存在性检查的并发数：单客户端 + 多线程查询，试点 1000 条以内可在秒级查完。 */
    private static final int OBJECT_CHECK_CONCURRENCY = 8;

    private final RagRecordService ragRecordService;
    private final QdrantClientProvider clientProvider;
    private final RagQdrantSettings settings;
    private final OssUploadService ossUploadService;

    public RagReconcileService(RagRecordService ragRecordService,
                               QdrantClientProvider clientProvider,
                               RagQdrantSettings settings,
                               OssUploadService ossUploadService) {
        this.ragRecordService = ragRecordService;
        this.clientProvider = clientProvider;
        this.settings = settings;
        this.ossUploadService = ossUploadService;
    }

    /** 执行对账，返回完整报告；向量库不可用时抛异常，数据库与对象存储检查不产生半份结果。 */
    public RagReconcileRpcResponse reconcile() {
        // 1. 数据库侧：两表阶段计数 + 已向量化记录
        List<RagRecordService.StageCounts> stageCounts = new ArrayList<>();
        Map<String, VectorizedDoc> vectorizedByDocId = new LinkedHashMap<>();
        for (String docType : DOC_TYPES) {
            stageCounts.add(ragRecordService.countByStage(docType));
            for (Map<String, Object> record : ragRecordService.listVectorized(docType)) {
                long recordId = recordNumber(record.get("id"));
                String docId = docIdOf(docType, recordId);
                vectorizedByDocId.put(docId, new VectorizedDoc(docType, recordId,
                        docId, record.get("ossUrl") == null ? "" : String.valueOf(record.get("ossUrl")).trim()));
            }
        }

        // 2. 向量库侧：总点数、按文档类型点数、翻页收集每个 doc_id 的点数
        String collection = settings.current().collection();
        QdrantClient client = clientProvider.get();
        long vectorTotalPoints = requireCount(client.countAsync(collection, null, true), collection);
        Map<String, Long> vectorPointsByDocType = new LinkedHashMap<>();
        for (String docType : DOC_TYPES) {
            Filter filter = Filter.newBuilder()
                    .addMust(matchKeyword("doc_type", docType))
                    .build();
            vectorPointsByDocType.put(docType,
                    requireCount(client.countAsync(collection, filter, true), collection));
        }
        Set<String> vectorDocIds = new LinkedHashSet<>();
        Map<String, Long> pointsPerDoc = new LinkedHashMap<>();
        long pointsWithoutDocId = 0;
        PointId offset = null;
        for (int page = 0; page < MAX_SCROLL_PAGES; page++) {
            ScrollPoints.Builder scrollRequest = ScrollPoints.newBuilder()
                    .setCollectionName(collection)
                    .setLimit(SCROLL_PAGE_SIZE)
                    // 只取 doc_id 一个字段，不把正文 text 拉回来
                    .setWithPayload(WithPayloadSelectorFactory.include(List.of("doc_id")));
            if (offset != null) {
                scrollRequest.setOffset(offset);
            }
            ScrollResponse response;
            try {
                response = client.scrollAsync(scrollRequest.build())
                        .get(RPC_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("对账扫描被中断: " + collection, e);
            } catch (Exception e) {
                throw new IllegalStateException("对账扫描失败: " + collection, e);
            }
            List<RetrievedPoint> points = response.getResultList();
            if (points == null || points.isEmpty()) {
                break;
            }
            for (RetrievedPoint point : points) {
                Value docIdValue = point.getPayloadMap().get("doc_id");
                String docId = docIdValue == null ? "" : docIdValue.getStringValue().trim();
                if (docId.isEmpty()) {
                    pointsWithoutDocId++;
                    continue;
                }
                vectorDocIds.add(docId);
                pointsPerDoc.merge(docId, 1L, Long::sum);
            }
            if (!response.hasNextPageOffset()) {
                break;
            }
            offset = response.getNextPageOffset();
        }
        log.info("[RagReconcileService] 对账完成: collection={} totalPoints={} dbVectorized={} vectorDocs={}",
                collection, vectorTotalPoints, vectorizedByDocId.size(), vectorDocIds.size());

        // 3. 双向比对：数据库有、向量库没有；向量库有、数据库没有
        List<RagReconcileDocMismatch> missingInVectorStore = new ArrayList<>();
        for (VectorizedDoc doc : vectorizedByDocId.values()) {
            if (!vectorDocIds.contains(doc.docId())) {
                missingInVectorStore.add(RagReconcileDocMismatch.newBuilder()
                        .setDocType(doc.docType()).setRecordId(doc.recordId()).setDocId(doc.docId())
                        .setOssUrl(doc.ossUrl())
                        .setReason("数据库已向量化但向量库里没有该文档的点")
                        .build());
            }
        }
        List<RagReconcileDocMismatch> orphanInVectorStore = new ArrayList<>();
        for (String docId : vectorDocIds) {
            if (!vectorizedByDocId.containsKey(docId)) {
                DocIdParts parts = parseDocId(docId);
                orphanInVectorStore.add(RagReconcileDocMismatch.newBuilder()
                        .setDocType(parts.docType()).setRecordId(parts.recordId()).setDocId(docId)
                        .setReason("向量库里有点但数据库没有对应的已向量化记录")
                        .build());
            }
        }

        // 4. 对象存储存在性检查：一次对账只建一个客户端，8 并发查询，逐条独立，失败不短路。
        // 试点规模最多上千条记录，旧实现每条新建客户端再关闭，串行查完容易拖到 Dubbo 超时
        List<RagReconcileDocMismatch> objectMissing = new ArrayList<>();
        List<RagReconcileDocMismatch> objectCheckFailed = new ArrayList<>();
        List<VectorizedDoc> docsToCheck = new ArrayList<>();
        for (VectorizedDoc doc : vectorizedByDocId.values()) {
            if (!doc.ossUrl().isEmpty()) {
                docsToCheck.add(doc);
            }
        }
        // 检查结果与 docsToCheck 一一对齐：exists 表示对象在不在，failure 非空表示检查本身失败
        List<ObjectCheckResult> checkResults = List.of();
        if (!docsToCheck.isEmpty()) {
            checkResults = checkObjects(docsToCheck);
        }
        // 归档仍按数据库遍历顺序输出，便于逐条核对
        int checkIndex = 0;
        for (VectorizedDoc doc : vectorizedByDocId.values()) {
            if (doc.ossUrl().isEmpty()) {
                // 「已向量化但记录没有对象路径」和「对象存储里查不到对象」都记进 object_missing：
                // 两者对验收来说都是「已向量化的记录在对象存储里没有可读原文」，靠 reason 文案区分
                objectMissing.add(RagReconcileDocMismatch.newBuilder()
                        .setDocType(doc.docType()).setRecordId(doc.recordId()).setDocId(doc.docId())
                        .setReason("已向量化但记录没有对象路径")
                        .build());
                continue;
            }
            ObjectCheckResult result = checkResults.get(checkIndex++);
            if (result.failure() != null) {
                objectCheckFailed.add(RagReconcileDocMismatch.newBuilder()
                        .setDocType(doc.docType()).setRecordId(doc.recordId()).setDocId(doc.docId())
                        .setOssUrl(doc.ossUrl())
                        .setReason("对象存在性检查失败: " + result.failure())
                        .build());
            } else if (!result.exists()) {
                objectMissing.add(RagReconcileDocMismatch.newBuilder()
                        .setDocType(doc.docType()).setRecordId(doc.recordId()).setDocId(doc.docId())
                        .setOssUrl(doc.ossUrl())
                        .setReason("对象存储里查不到该对象")
                        .build());
            }
        }

        RagReconcileRpcResponse.Builder builder = RagReconcileRpcResponse.newBuilder()
                .setHttpStatus(200)
                .setVectorTotalPoints(vectorTotalPoints)
                .setPointsWithoutDocId(pointsWithoutDocId);
        for (RagRecordService.StageCounts counts : stageCounts) {
            builder.addTables(RagReconcileTableReport.newBuilder()
                    .setDocType(counts.docType())
                    .setPending(counts.pending())
                    .setUploadedNotVectorized(counts.uploadedNotVectorized())
                    .setVectorized(counts.vectorized())
                    .build());
        }
        vectorPointsByDocType.forEach(builder::putVectorPointsByDocType);
        pointsPerDoc.forEach(builder::putPointsPerDoc);
        builder.addAllMissingInVectorStore(missingInVectorStore)
                .addAllOrphanInVectorStore(orphanInVectorStore)
                .addAllObjectMissing(objectMissing)
                .addAllObjectCheckFailed(objectCheckFailed);
        return builder.build();
    }

    /**
     * 建一个 OSS 客户端并发检查全部记录，返回结果顺序与入参一致。
     *
     * <p>客户端建不出来（例如缺少对象存储配置）时，与逐条检查失败同一处理：
     * 每条记录都记为检查失败、原因写「对象存储客户端创建失败」，报告其余部分照常产出，
     * 不让一处配置问题吞掉整份对账结果。这与改造前「每条各自建客户端失败、各记一条」的结果一致。</p>
     */
    private List<ObjectCheckResult> checkObjects(List<VectorizedDoc> docs) {
        OSS ossClient;
        try {
            ossClient = ossUploadService.newClient();
        } catch (Exception e) {
            String reason = "对象存储客户端创建失败: " + safeMessage(e);
            List<ObjectCheckResult> failed = new ArrayList<>(docs.size());
            for (int i = 0; i < docs.size(); i++) {
                failed.add(ObjectCheckResult.failed(reason));
            }
            return failed;
        }
        try {
            return checkObjectsConcurrently(docs, ossClient);
        } finally {
            // 哪怕中途异常也要关闭客户端，不泄漏连接
            ossClient.shutdown();
        }
    }

    /**
     * 用固定线程池并发检查每条记录的对象存在性，返回结果顺序与入参一致。
     *
     * <p>单条检查的异常只记在该条结果里（failure 字段），不影响其余记录；
     * 线程池在返回前关闭，异常时同样关闭不泄漏。</p>
     */
    private List<ObjectCheckResult> checkObjectsConcurrently(List<VectorizedDoc> docs, OSS ossClient) {
        ExecutorService pool = Executors.newFixedThreadPool(OBJECT_CHECK_CONCURRENCY);
        try {
            List<Future<ObjectCheckResult>> futures = new ArrayList<>(docs.size());
            for (VectorizedDoc doc : docs) {
                futures.add(pool.submit(() -> {
                    try {
                        return ObjectCheckResult.of(ossUploadService.doesObjectExist(ossClient, doc.ossUrl()));
                    } catch (Exception e) {
                        // 单条检查失败只影响该条：记入结果，由归档阶段写进 object_check_failed
                        return ObjectCheckResult.failed(safeMessage(e));
                    }
                }));
            }
            List<ObjectCheckResult> results = new ArrayList<>(docs.size());
            for (Future<ObjectCheckResult> future : futures) {
                try {
                    results.add(future.get());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    results.add(ObjectCheckResult.failed("对象存在性检查被中断"));
                } catch (ExecutionException e) {
                    results.add(ObjectCheckResult.failed(safeMessage(e.getCause() == null ? e : e.getCause())));
                }
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }

    /** 单条对象存在性检查的结果：exists 表示对象在不在，failure 非空表示检查本身失败。 */
    private record ObjectCheckResult(boolean exists, String failure) {

        static ObjectCheckResult of(boolean exists) {
            return new ObjectCheckResult(exists, null);
        }

        static ObjectCheckResult failed(String message) {
            return new ObjectCheckResult(false, message);
        }
    }

    /** 已向量化记录的最小信息：所属文档类型、记录 id、doc_id、对象路径。 */
    private record VectorizedDoc(String docType, long recordId, String docId, String ossUrl) {
    }

    /** doc_id 解析结果：ann_ 前缀归公告、report_ 前缀归研报，其余解析不出。 */
    private record DocIdParts(String docType, long recordId) {
    }

    private static String docIdOf(String docType, long recordId) {
        return ("announcement".equals(docType) ? ANN_DOC_ID_PREFIX : REPORT_DOC_ID_PREFIX) + recordId;
    }

    /** 解析 doc_id 里的记录 id；ann_123 → announcement/123，解析不了 recordId 记 0。 */
    private static DocIdParts parseDocId(String docId) {
        if (docId.startsWith(ANN_DOC_ID_PREFIX)) {
            return new DocIdParts("announcement", recordNumber(docId.substring(ANN_DOC_ID_PREFIX.length())));
        }
        if (docId.startsWith(REPORT_DOC_ID_PREFIX)) {
            return new DocIdParts("research_report",
                    recordNumber(docId.substring(REPORT_DOC_ID_PREFIX.length())));
        }
        return new DocIdParts("", 0);
    }

    private static long recordNumber(Object raw) {
        if (raw instanceof Number number) {
            return number.longValue();
        }
        if (raw instanceof String text) {
            try {
                return Long.parseLong(text.trim());
            } catch (NumberFormatException ignored) {
                return 0;
            }
        }
        return 0;
    }

    /** 异常信息兜底：message 为空时用异常类名，避免报告里出现 "检查失败: null"。 */
    private static String safeMessage(Throwable error) {
        String message = error.getMessage();
        return message == null || message.isBlank() ? error.getClass().getSimpleName() : message;
    }

    private static long requireCount(java.util.concurrent.Future<Long> future, String collection) {
        try {
            Long count = future.get(RPC_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            return count == null ? 0 : count;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("对账统计被中断: " + collection, e);
        } catch (Exception e) {
            throw new IllegalStateException("对账统计点数失败: " + collection, e);
        }
    }
}
