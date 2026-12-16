package world.willfrog.alphafrogmicro.frontend.controller.rag;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import world.willfrog.alphafrogmicro.externalinfo.idl.ExternalInfoDubboService;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagReconcileDocMismatch;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagReconcileRpcRequest;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagReconcileRpcResponse;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagReconcileTableReport;
import world.willfrog.alphafrogmicro.frontend.service.AdminUserAccessService;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * 对账接口：proto 响应转 JSON（camelCase、map 转 JSON 对象）、失败透传与远程调用失败映射。
 */
@ExtendWith(MockitoExtension.class)
class RagReconcileControllerTest {

    @Mock
    private AdminUserAccessService adminUserAccessService;
    @Mock
    private ExternalInfoDubboService externalInfoDubboService;
    @Mock
    private Authentication authentication;

    private RagReconcileController controller;

    @BeforeEach
    void setUp() {
        when(adminUserAccessService.isActiveAdmin(authentication)).thenReturn(true);
        controller = new RagReconcileController(adminUserAccessService, externalInfoDubboService);
    }

    @Test
    void reconcileResponseIsMappedToCamelCaseJson() {
        when(externalInfoDubboService.ragReconcile(any(RagReconcileRpcRequest.class)))
                .thenReturn(RagReconcileRpcResponse.newBuilder()
                        .setHttpStatus(200)
                        .addTables(RagReconcileTableReport.newBuilder()
                                .setDocType("announcement")
                                .setPending(3)
                                .setUploadedNotVectorized(2)
                                .setVectorized(100)
                                .build())
                        .setVectorTotalPoints(1200)
                        .putVectorPointsByDocType("announcement", 1000)
                        .putVectorPointsByDocType("research_report", 200)
                        .putPointsPerDoc("ann_1", 30)
                        .addMissingInVectorStore(RagReconcileDocMismatch.newBuilder()
                                .setDocType("announcement")
                                .setRecordId(9)
                                .setDocId("ann_9")
                                .setReason("数据库已向量化但向量库里没有点")
                                .build())
                        .addOrphanInVectorStore(RagReconcileDocMismatch.newBuilder()
                                .setDocType("announcement")
                                .setDocId("ann_orphan")
                                .setReason("向量库里有点但没有对应记录")
                                .build())
                        .setPointsWithoutDocId(4)
                        .addObjectMissing(RagReconcileDocMismatch.newBuilder()
                                .setDocType("announcement")
                                .setRecordId(8)
                                .setDocId("ann_8")
                                .setOssUrl("alphafrog-rag/ann/x.md")
                                .setReason("对象存储里查不到对象")
                                .build())
                        .addObjectCheckFailed(RagReconcileDocMismatch.newBuilder()
                                .setDocType("research_report")
                                .setRecordId(7)
                                .setDocId("report_7")
                                .setOssUrl("alphafrog-rag/report/y.md")
                                .setReason("对象存在性检查失败")
                                .build())
                        .build());

        ResponseEntity<?> response = controller.reconcile(authentication);

        assertEquals(200, response.getStatusCode().value());
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) response.getBody();
        assertEquals(List.of(Map.of(
                "docType", "announcement",
                "pending", 3L,
                "uploadedNotVectorized", 2L,
                "vectorized", 100L)), body.get("tables"));
        assertEquals(1200L, body.get("vectorTotalPoints"));
        assertEquals(Map.of("announcement", 1000L, "research_report", 200L), body.get("vectorPointsByDocType"));
        assertEquals(Map.of("ann_1", 30L), body.get("pointsPerDoc"));
        assertEquals(List.of(Map.of(
                "docType", "announcement",
                "recordId", 9L,
                "docId", "ann_9",
                "ossUrl", "",
                "reason", "数据库已向量化但向量库里没有点")), body.get("missingInVectorStore"));
        assertEquals(4L, body.get("pointsWithoutDocId"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> objectMissing = (List<Map<String, Object>>) body.get("objectMissing");
        assertEquals("alphafrog-rag/ann/x.md", objectMissing.get(0).get("ossUrl"));
        assertEquals(List.of(Map.of(
                "docType", "research_report",
                "recordId", 7L,
                "docId", "report_7",
                "ossUrl", "alphafrog-rag/report/y.md",
                "reason", "对象存在性检查失败")), body.get("objectCheckFailed"));
    }

    @Test
    void reconcileFailureStatusIsPassedThrough() {
        when(externalInfoDubboService.ragReconcile(any(RagReconcileRpcRequest.class)))
                .thenReturn(RagReconcileRpcResponse.newBuilder()
                        .setHttpStatus(502)
                        .setError("向量库暂时不可用")
                        .build());

        ResponseEntity<?> response = controller.reconcile(authentication);

        assertEquals(502, response.getStatusCode().value());
        assertEquals(Map.of("error", "向量库暂时不可用"), response.getBody());
    }

    @Test
    void dubboFailureMapsToFailedToReach() {
        when(externalInfoDubboService.ragReconcile(any(RagReconcileRpcRequest.class)))
                .thenThrow(new RuntimeException("registry unavailable"));

        ResponseEntity<?> response = controller.reconcile(authentication);

        assertEquals(500, response.getStatusCode().value());
        assertEquals(Map.of("error", "Failed to reach externalInfoService"), response.getBody());
    }
}
