package world.willfrog.externalinfo.reconciliation;

import com.aliyun.oss.OSS;
import com.google.common.util.concurrent.Futures;
import io.qdrant.client.QdrantClient;
import io.qdrant.client.grpc.Common.Filter;
import io.qdrant.client.grpc.Common.PointId;
import io.qdrant.client.grpc.JsonWithInt.Value;
import io.qdrant.client.grpc.Points.RetrievedPoint;
import io.qdrant.client.grpc.Points.ScrollPoints;
import io.qdrant.client.grpc.Points.ScrollResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagReconcileDocMismatch;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagReconcileRpcResponse;
import world.willfrog.externalinfo.config.RagQdrantSettings;
import world.willfrog.externalinfo.ingestion.db.RagRecordService;
import world.willfrog.externalinfo.ingestion.oss.OssUploadService;
import world.willfrog.externalinfo.retrieval.QdrantClientProvider;
import world.willfrog.externalinfo.retrieval.VectorStoreUnavailableException;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RagReconcileServiceTest {

    private static final String COLLECTION = "coll";

    @Mock
    private RagRecordService ragRecordService;

    @Mock
    private QdrantClientProvider clientProvider;

    @Mock
    private QdrantClient qdrantClient;

    @Mock
    private OssUploadService ossUploadService;

    /** 对账复用的共享 OSS 客户端桩。 */
    @Mock
    private OSS ossClient;

    private RagReconcileService newService() {
        return new RagReconcileService(ragRecordService, clientProvider,
                new RagQdrantSettings("h1", 6334, 6333, COLLECTION, 1024), ossUploadService);
    }

    private void stubStageCounts(long annPending, long annUploaded, long annVectorized,
                                 long repPending, long repUploaded, long repVectorized) {
        when(ragRecordService.countByStage("announcement"))
                .thenReturn(new RagRecordService.StageCounts("announcement",
                        annPending, annUploaded, annVectorized));
        when(ragRecordService.countByStage("research_report"))
                .thenReturn(new RagRecordService.StageCounts("research_report",
                        repPending, repUploaded, repVectorized));
    }

    private static Map<String, Object> vectorized(long id, String ossUrl) {
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("id", id);
        record.put("ossUrl", ossUrl);
        return record;
    }

    private void stubCounts(long total, long annPoints, long repPoints) {
        when(qdrantClient.countAsync(eq(COLLECTION), isNull(), eq(true)))
                .thenReturn(Futures.immediateFuture(total));
        when(qdrantClient.countAsync(eq(COLLECTION), any(Filter.class), eq(true))).thenAnswer(invocation -> {
            Filter filter = invocation.getArgument(1);
            String docType = filter.getMust(0).getField().getMatch().getKeyword();
            return Futures.immediateFuture("announcement".equals(docType) ? annPoints : repPoints);
        });
    }

    /**
     * 构造一页 scroll 结果。docIds 里每个元素是一个点的 doc_id；
     * 空串表示一个没有 doc_id 字段的点。nextPageOffset 为 null 表示没有下一页。
     */
    private static ScrollResponse scrollPage(PointId nextPageOffset, String... docIds) {
        ScrollResponse.Builder builder = ScrollResponse.newBuilder();
        for (String docId : docIds) {
            if (docId.isEmpty()) {
                builder.addResult(RetrievedPoint.getDefaultInstance());
                continue;
            }
            builder.addResult(RetrievedPoint.newBuilder()
                    .putPayload("doc_id", Value.newBuilder().setStringValue(docId).build())
                    .build());
        }
        if (nextPageOffset != null) {
            builder.setNextPageOffset(nextPageOffset);
        }
        return builder.build();
    }

    private static PointId pointId(String uuid) {
        return PointId.newBuilder().setUuid(uuid).build();
    }

    private static List<String> mismatchDocIds(List<RagReconcileDocMismatch> mismatches) {
        return mismatches.stream().map(RagReconcileDocMismatch::getDocId).toList();
    }

    @Test
    void reconcileShouldReportStageCountsVectorTotalsAndHealthyComparison() {
        stubStageCounts(2, 3, 4, 1, 2, 3);
        when(ragRecordService.listVectorized("announcement"))
                .thenReturn(List.of(vectorized(1, "alphafrog-rag/ann/k1.md")));
        when(ragRecordService.listVectorized("research_report"))
                .thenReturn(List.of(vectorized(2, "alphafrog-rag/report/k2.md")));
        when(clientProvider.get()).thenReturn(qdrantClient);
        stubCounts(9, 4, 5);
        when(qdrantClient.scrollAsync(any(ScrollPoints.class)))
                .thenReturn(Futures.immediateFuture(
                        scrollPage(null, "ann_1", "report_2")));
        when(ossUploadService.newClient()).thenReturn(ossClient);
        when(ossUploadService.doesObjectExist(eq(ossClient), eq("alphafrog-rag/ann/k1.md"))).thenReturn(true);
        when(ossUploadService.doesObjectExist(eq(ossClient), eq("alphafrog-rag/report/k2.md"))).thenReturn(true);

        RagReconcileRpcResponse response = newService().reconcile();

        assertEquals(200, response.getHttpStatus());
        assertEquals(2, response.getTablesCount());
        assertEquals("announcement", response.getTables(0).getDocType());
        assertEquals(2, response.getTables(0).getPending());
        assertEquals(3, response.getTables(0).getUploadedNotVectorized());
        assertEquals(4, response.getTables(0).getVectorized());
        assertEquals("research_report", response.getTables(1).getDocType());
        assertEquals(3, response.getTables(1).getVectorized());

        assertEquals(9, response.getVectorTotalPoints());
        assertEquals(4, response.getVectorPointsByDocTypeOrThrow("announcement"));
        assertEquals(5, response.getVectorPointsByDocTypeOrThrow("research_report"));
        assertEquals(1, response.getPointsPerDocOrThrow("ann_1"));
        assertEquals(1, response.getPointsPerDocOrThrow("report_2"));
        assertEquals(0, response.getPointsWithoutDocId());
        assertTrue(response.getMissingInVectorStoreList().isEmpty());
        assertTrue(response.getOrphanInVectorStoreList().isEmpty());
        assertTrue(response.getObjectMissingList().isEmpty());
        assertTrue(response.getObjectCheckFailedList().isEmpty());
    }

    @Test
    void reconcileShouldReportMissingInVectorStoreWithRecordIdentity() {
        stubStageCounts(0, 0, 1, 0, 0, 0);
        when(ragRecordService.listVectorized("announcement"))
                .thenReturn(List.of(vectorized(11, "alphafrog-rag/ann/k.md")));
        when(ragRecordService.listVectorized("research_report")).thenReturn(List.of());
        when(clientProvider.get()).thenReturn(qdrantClient);
        stubCounts(1, 1, 0);
        // 向量库里只有别的文档：ann_11 缺失
        when(qdrantClient.scrollAsync(any(ScrollPoints.class)))
                .thenReturn(Futures.immediateFuture(
                        scrollPage(null, "report_99")));
        when(ossUploadService.newClient()).thenReturn(ossClient);
        when(ossUploadService.doesObjectExist(eq(ossClient), eq("alphafrog-rag/ann/k.md"))).thenReturn(true);

        RagReconcileRpcResponse response = newService().reconcile();

        assertEquals(1, response.getMissingInVectorStoreCount());
        RagReconcileDocMismatch missing = response.getMissingInVectorStore(0);
        assertEquals("announcement", missing.getDocType());
        assertEquals(11, missing.getRecordId());
        assertEquals("ann_11", missing.getDocId());
        assertEquals("alphafrog-rag/ann/k.md", missing.getOssUrl());
        // 数据库里没有已向量化记录，向量库出现的报告点全部算孤儿
        assertEquals("report_99", response.getOrphanInVectorStore(0).getDocId());
        assertEquals(99, response.getOrphanInVectorStore(0).getRecordId());
        assertEquals("research_report", response.getOrphanInVectorStore(0).getDocType());
    }

    @Test
    void reconcileShouldReportOrphanWithoutParsablePrefixAsRecordZero() {
        stubStageCounts(0, 0, 0, 0, 0, 0);
        when(ragRecordService.listVectorized("announcement")).thenReturn(List.of());
        when(ragRecordService.listVectorized("research_report")).thenReturn(List.of());
        when(clientProvider.get()).thenReturn(qdrantClient);
        stubCounts(2, 0, 0);
        // report_99 前缀可解析；no_prefix_1 前缀不可解析，record_id 记 0
        when(qdrantClient.scrollAsync(any(ScrollPoints.class)))
                .thenReturn(Futures.immediateFuture(
                        scrollPage(null, "report_99", "no_prefix_1")));

        RagReconcileRpcResponse response = newService().reconcile();

        assertEquals(2, response.getOrphanInVectorStoreCount());
        RagReconcileDocMismatch unparsable = response.getOrphanInVectorStoreList().stream()
                .filter(item -> "no_prefix_1".equals(item.getDocId()))
                .findFirst().orElseThrow();
        assertEquals(0, unparsable.getRecordId());
        assertEquals("", unparsable.getDocType());
        assertEquals(0, response.getMissingInVectorStoreCount());
    }

    @Test
    void reconcileShouldCountPointsPerDocAndPointsWithoutDocIdAcrossPages() {
        stubStageCounts(0, 0, 0, 0, 0, 0);
        when(ragRecordService.listVectorized("announcement")).thenReturn(List.of());
        when(ragRecordService.listVectorized("research_report")).thenReturn(List.of());
        when(clientProvider.get()).thenReturn(qdrantClient);
        stubCounts(5, 0, 0);
        // 第一页 3 个点（ann_1 两个、无 doc_id 一个）带下一页偏移；第二页 1 个点（ann_1）
        when(qdrantClient.scrollAsync(any(ScrollPoints.class)))
                .thenReturn(Futures.immediateFuture(
                                scrollPage(pointId("page-2"), "ann_1", "ann_1", "")),
                        Futures.immediateFuture(
                                scrollPage(null, "ann_1")));

        RagReconcileRpcResponse response = newService().reconcile();

        assertEquals(3, response.getPointsPerDocOrThrow("ann_1"));
        assertEquals(1, response.getPointsWithoutDocId());

        // 翻页：第一次不带 offset，第二次带上第一页返回的 next_page_offset
        ArgumentCaptor<ScrollPoints> captor = ArgumentCaptor.forClass(ScrollPoints.class);
        verify(qdrantClient, times(2)).scrollAsync(captor.capture());
        ScrollPoints firstPage = captor.getAllValues().get(0);
        ScrollPoints secondPage = captor.getAllValues().get(1);
        assertEquals(COLLECTION, firstPage.getCollectionName());
        assertEquals(1024, firstPage.getLimit());
        // 第一页不带 offset（空 uuid），第二页从上一页返回的偏移继续
        assertTrue(firstPage.getOffset().getUuid().isEmpty());
        assertEquals("page-2", secondPage.getOffset().getUuid());
        // 只取 doc_id 一个字段，不把正文 text 拉回来
        assertTrue(firstPage.getWithPayload().hasInclude());
        assertTrue(firstPage.getWithPayload().getInclude().getFieldsList().contains("doc_id"));
    }

    @Test
    void reconcileShouldSeparateObjectMissingFromObjectCheckFailed() {
        stubStageCounts(0, 0, 3, 0, 0, 0);
        when(ragRecordService.listVectorized("announcement")).thenReturn(List.of(
                vectorized(1, "alphafrog-rag/ann/gone.md"),
                vectorized(3, ""),
                vectorized(4, "alphafrog-rag/ann/broken.md")));
        when(ragRecordService.listVectorized("research_report")).thenReturn(List.of());
        when(clientProvider.get()).thenReturn(qdrantClient);
        stubCounts(3, 3, 0);
        when(qdrantClient.scrollAsync(any(ScrollPoints.class)))
                .thenReturn(Futures.immediateFuture(
                        scrollPage(null, "ann_1", "ann_3", "ann_4")));
        when(ossUploadService.newClient()).thenReturn(ossClient);
        when(ossUploadService.doesObjectExist(eq(ossClient), eq("alphafrog-rag/ann/gone.md"))).thenReturn(false);
        when(ossUploadService.doesObjectExist(eq(ossClient), eq("alphafrog-rag/ann/broken.md")))
                .thenThrow(new IllegalStateException("对象存储接口超时"));

        RagReconcileRpcResponse response = newService().reconcile();

        // 查不到对象与没有对象路径 → object_missing；检查本身失败 → 只进 object_check_failed
        assertEquals(2, response.getObjectMissingCount());
        assertTrue(mismatchDocIds(response.getObjectMissingList()).contains("ann_1"));
        assertTrue(mismatchDocIds(response.getObjectMissingList()).contains("ann_3"));
        assertEquals(1, response.getObjectCheckFailedCount());
        assertEquals("ann_4", response.getObjectCheckFailed(0).getDocId());
        assertTrue(response.getObjectCheckFailed(0).getReason().contains("对象存储接口超时"));
        assertFalse(mismatchDocIds(response.getObjectMissingList()).contains("ann_4"));
        assertTrue(response.getMissingInVectorStoreList().isEmpty());
    }

    @Test
    void reconcileShouldBuildOnlyOneOssClientPerRun() {
        stubStageCounts(0, 0, 2, 0, 0, 0);
        when(ragRecordService.listVectorized("announcement")).thenReturn(List.of(
                vectorized(1, "alphafrog-rag/ann/k1.md"),
                vectorized(2, "alphafrog-rag/ann/k2.md")));
        when(ragRecordService.listVectorized("research_report")).thenReturn(List.of());
        when(clientProvider.get()).thenReturn(qdrantClient);
        stubCounts(2, 2, 0);
        when(qdrantClient.scrollAsync(any(ScrollPoints.class)))
                .thenReturn(Futures.immediateFuture(scrollPage(null, "ann_1", "ann_2")));

        // 用计数桩服务验证：多条记录只走一次 buildOssClient，不再每条新建客户端
        OSS sharedClient = mock(OSS.class);
        when(sharedClient.doesObjectExist(anyString(), anyString())).thenReturn(true);
        CountingOssUploadService countingService = new CountingOssUploadService(sharedClient);
        ReflectionTestUtils.setField(countingService, "bucket", "reconcile-bucket");
        RagReconcileService service = new RagReconcileService(ragRecordService, clientProvider,
                new RagQdrantSettings("h1", 6334, 6333, COLLECTION, 1024), countingService);

        RagReconcileRpcResponse response = service.reconcile();

        assertEquals(1, countingService.buildOssClientCalls);
        verify(sharedClient, times(2)).doesObjectExist(anyString(), anyString());
        // 共享客户端由对账方关闭，且只关一次
        verify(sharedClient, times(1)).shutdown();
        assertTrue(response.getObjectMissingList().isEmpty());
        assertTrue(response.getObjectCheckFailedList().isEmpty());
    }

    @Test
    void reconcileShouldRecordCheckFailedForEveryDocWhenOssClientCannotBeBuilt() {
        stubStageCounts(0, 0, 2, 0, 0, 0);
        when(ragRecordService.listVectorized("announcement")).thenReturn(List.of(
                vectorized(1, "alphafrog-rag/ann/k1.md"),
                vectorized(2, "alphafrog-rag/ann/k2.md")));
        when(ragRecordService.listVectorized("research_report")).thenReturn(List.of());
        when(clientProvider.get()).thenReturn(qdrantClient);
        stubCounts(2, 2, 0);
        when(qdrantClient.scrollAsync(any(ScrollPoints.class)))
                .thenReturn(Futures.immediateFuture(scrollPage(null, "ann_1", "ann_2")));

        // 共享客户端建不出来（例如缺少对象存储配置）：与改造前逐条建客户端失败同一结果，
        // 每条记录都记入 object_check_failed，报告其余部分（点数、双向比对）照常产出
        when(ossUploadService.newClient()).thenThrow(new IllegalArgumentException("endpoint is null"));

        RagReconcileRpcResponse response = newService().reconcile();

        assertEquals(2, response.getVectorTotalPoints());
        assertTrue(response.getMissingInVectorStoreList().isEmpty());
        assertTrue(response.getObjectMissingList().isEmpty());
        assertEquals(List.of("ann_1", "ann_2"), mismatchDocIds(response.getObjectCheckFailedList()));
        assertTrue(response.getObjectCheckFailed(0).getReason().contains("对象存储客户端创建失败"));
        assertTrue(response.getObjectCheckFailed(0).getReason().contains("endpoint is null"));
        verify(ossUploadService, never()).doesObjectExist(any(OSS.class), anyString());
    }

    @Test
    void reconcileShouldKeepOrderAndIsolateSingleFailureUnderConcurrency() {
        // 12 条记录超过 8 并发线程数：第 3、7 条对象缺失，第 10 条检查抛异常，其余正常。
        // 异常只影响该条，object_missing / object_check_failed 仍按数据库遍历顺序输出
        List<Map<String, Object>> records = new ArrayList<>();
        for (int i = 1; i <= 12; i++) {
            records.add(vectorized(i, "alphafrog-rag/ann/k" + i + ".md"));
        }
        stubStageCounts(0, 0, 12, 0, 0, 0);
        when(ragRecordService.listVectorized("announcement")).thenReturn(records);
        when(ragRecordService.listVectorized("research_report")).thenReturn(List.of());
        when(clientProvider.get()).thenReturn(qdrantClient);
        stubCounts(12, 12, 0);
        when(qdrantClient.scrollAsync(any(ScrollPoints.class))).thenReturn(Futures.immediateFuture(
                scrollPage(null, "ann_1", "ann_2", "ann_3", "ann_4", "ann_5",
                        "ann_6", "ann_7", "ann_8", "ann_9", "ann_10", "ann_11", "ann_12")));
        when(ossUploadService.newClient()).thenReturn(ossClient);
        when(ossUploadService.doesObjectExist(eq(ossClient), anyString())).thenReturn(true);
        when(ossUploadService.doesObjectExist(eq(ossClient), eq("alphafrog-rag/ann/k3.md"))).thenReturn(false);
        when(ossUploadService.doesObjectExist(eq(ossClient), eq("alphafrog-rag/ann/k7.md"))).thenReturn(false);
        when(ossUploadService.doesObjectExist(eq(ossClient), eq("alphafrog-rag/ann/k10.md")))
                .thenThrow(new IllegalStateException("对象存储接口超时"));

        RagReconcileRpcResponse response = newService().reconcile();

        assertEquals(List.of("ann_3", "ann_7"), mismatchDocIds(response.getObjectMissingList()));
        assertEquals(List.of("ann_10"), mismatchDocIds(response.getObjectCheckFailedList()));
        assertTrue(response.getObjectCheckFailed(0).getReason().contains("对象存储接口超时"));
        assertTrue(response.getMissingInVectorStoreList().isEmpty());
        assertTrue(response.getOrphanInVectorStoreList().isEmpty());
        // 12 条记录全部用同一个共享客户端查询，全程没有第二条客户端
        verify(ossUploadService, times(12)).doesObjectExist(eq(ossClient), anyString());
    }

    /** 记录 buildOssClient 调用次数的桩服务：验证一次对账只建一个客户端。 */
    private static class CountingOssUploadService extends OssUploadService {
        private final OSS client;
        private int buildOssClientCalls;

        CountingOssUploadService(OSS client) {
            this.client = client;
        }

        @Override
        protected OSS buildOssClient() {
            buildOssClientCalls++;
            return client;
        }
    }

    @Test
    void reconcileShouldFailWhenVectorStoreClientUnavailable() {
        stubStageCounts(0, 0, 0, 0, 0, 0);
        when(ragRecordService.listVectorized("announcement")).thenReturn(List.of());
        when(ragRecordService.listVectorized("research_report")).thenReturn(List.of());
        when(clientProvider.get()).thenThrow(
                new VectorStoreUnavailableException("上次建集合失败，30 秒后重试"));

        // 客户端不可用异常原样向上抛，由 Dubbo 层转 500，不产出半份对账结果
        VectorStoreUnavailableException failure = assertThrows(
                VectorStoreUnavailableException.class, () -> newService().reconcile());

        assertTrue(failure.getMessage().contains("上次建集合失败"));
        verifyNoInteractions(qdrantClient);
    }

    @Test
    void reconcileShouldFailWhenCountAsyncFails() {
        stubStageCounts(0, 0, 0, 0, 0, 0);
        when(ragRecordService.listVectorized("announcement")).thenReturn(List.of());
        when(ragRecordService.listVectorized("research_report")).thenReturn(List.of());
        when(clientProvider.get()).thenReturn(qdrantClient);
        when(qdrantClient.countAsync(eq(COLLECTION), isNull(), eq(true)))
                .thenReturn(Futures.<Long>immediateFailedFuture(
                        new IllegalStateException("向量库连接断开")));

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> newService().reconcile());

        assertTrue(failure.getMessage().contains("对账统计点数失败"));
        assertTrue(failure.getCause().getMessage().contains("向量库连接断开"));
    }
}
