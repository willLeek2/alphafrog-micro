package world.willfrog.alphafrogmicro.frontend.controller.rag;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import world.willfrog.alphafrogmicro.externalinfo.idl.ExternalInfoDubboService;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagIngestRpcRequest;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagIngestRpcResponse;
import world.willfrog.alphafrogmicro.frontend.service.AdminUserAccessService;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * 入库接口的状态码与错误码透传：服务端按失败原因返回 502/400/500，网关原样转给调用方。
 */
@ExtendWith(MockitoExtension.class)
class RagIngestControllerTest {

    @Mock
    private AdminUserAccessService adminUserAccessService;
    @Mock
    private ExternalInfoDubboService externalInfoDubboService;
    @Mock
    private Authentication authentication;

    private RagIngestController controller;

    @BeforeEach
    void setUp() {
        when(adminUserAccessService.isActiveAdmin(authentication)).thenReturn(true);
        controller = new RagIngestController(adminUserAccessService, externalInfoDubboService);
    }

    @Test
    void serverErrorStatusAndErrorCodeArePassedThrough() {
        when(externalInfoDubboService.ragIngest(any(RagIngestRpcRequest.class)))
                .thenReturn(RagIngestRpcResponse.newBuilder()
                        .setHttpStatus(502)
                        .setError("向量库暂时不可用，30 秒后重试")
                        .setErrorCode("VECTOR_STORE_UNAVAILABLE")
                        .setDocId("ann_1")
                        .setUpserted(0)
                        .build());

        ResponseEntity<?> response = controller.ingest(authentication,
                Map.of("docId", "ann_1", "docType", "announcement"));

        assertEquals(502, response.getStatusCode().value());
        assertEquals(Map.of("error", "向量库暂时不可用，30 秒后重试", "errorCode", "VECTOR_STORE_UNAVAILABLE"),
                response.getBody());
    }

    @Test
    void successResponseCarriesUpsertedDocIdAndBlankErrorCode() {
        when(externalInfoDubboService.ragIngest(any(RagIngestRpcRequest.class)))
                .thenReturn(RagIngestRpcResponse.newBuilder()
                        .setHttpStatus(200)
                        .setDocId("ann_1")
                        .setUpserted(5)
                        .build());

        ResponseEntity<?> response = controller.ingest(authentication,
                Map.of("docId", "ann_1", "docType", "announcement"));

        assertEquals(200, response.getStatusCode().value());
        assertEquals(Map.of("upserted", 5, "docId", "ann_1", "errorCode", ""), response.getBody());
    }

    @Test
    void dubboFailureMapsToFailedToReach() {
        when(externalInfoDubboService.ragIngest(any(RagIngestRpcRequest.class)))
                .thenThrow(new RuntimeException("registry unavailable"));

        ResponseEntity<?> response = controller.ingest(authentication, Map.of());

        assertEquals(500, response.getStatusCode().value());
        assertEquals(Map.of("error", "Failed to reach externalInfoService"), response.getBody());
    }
}
