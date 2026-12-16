package world.willfrog.alphafrogmicro.frontend.controller.rag;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import world.willfrog.alphafrogmicro.externalinfo.idl.ExternalInfoDubboService;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagReadDocumentRpcRequest;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagReadDocumentRpcResponse;
import world.willfrog.alphafrogmicro.frontend.service.AdminUserAccessService;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * 读原文接口：请求体到远程请求的映射、成功响应的窗口字段、失败状态码与错误码透传。
 */
@ExtendWith(MockitoExtension.class)
class RagDocumentControllerTest {

    @Mock
    private AdminUserAccessService adminUserAccessService;
    @Mock
    private ExternalInfoDubboService externalInfoDubboService;
    @Mock
    private Authentication authentication;

    private RagDocumentController controller;

    @BeforeEach
    void setUp() {
        when(adminUserAccessService.isActiveAdmin(authentication)).thenReturn(true);
        controller = new RagDocumentController(adminUserAccessService, externalInfoDubboService);
    }

    @Test
    void readSuccessReturnsWindowFields() {
        when(externalInfoDubboService.ragReadDocument(any(RagReadDocumentRpcRequest.class)))
                .thenReturn(RagReadDocumentRpcResponse.newBuilder()
                        .setHttpStatus(200)
                        .setContent("正文片段")
                        .setOffset(0)
                        .setNextOffset(200000)
                        .setTotalLength(987654)
                        .setTruncated(true)
                        .build());

        ResponseEntity<?> response = controller.readDocument(authentication,
                Map.of("ossKey", "alphafrog-rag/ann/600519.SH/20240315_x.md", "offset", 0, "limit", 200000));

        assertEquals(200, response.getStatusCode().value());
        assertEquals(Map.of(
                        "content", "正文片段",
                        "offset", 0L,
                        "nextOffset", 200000L,
                        "totalLength", 987654L,
                        "truncated", true),
                response.getBody());
        ArgumentCaptor<RagReadDocumentRpcRequest> captor = ArgumentCaptor.forClass(RagReadDocumentRpcRequest.class);
        org.mockito.Mockito.verify(externalInfoDubboService).ragReadDocument(captor.capture());
        assertEquals("alphafrog-rag/ann/600519.SH/20240315_x.md", captor.getValue().getOssKey());
        assertEquals(0L, captor.getValue().getOffset());
        assertEquals(200000L, captor.getValue().getLimit());
    }

    @Test
    void omittedOffsetAndLimitDefaultToZero() {
        when(externalInfoDubboService.ragReadDocument(any(RagReadDocumentRpcRequest.class)))
                .thenReturn(RagReadDocumentRpcResponse.newBuilder().setHttpStatus(200).build());

        controller.readDocument(authentication, Map.of("ossKey", "alphafrog-rag/ann/x.md"));

        ArgumentCaptor<RagReadDocumentRpcRequest> captor = ArgumentCaptor.forClass(RagReadDocumentRpcRequest.class);
        org.mockito.Mockito.verify(externalInfoDubboService).ragReadDocument(captor.capture());
        assertEquals(0L, captor.getValue().getOffset());
        assertEquals(0L, captor.getValue().getLimit());
    }

    @Test
    void readFailureStatusAndErrorCodeArePassedThrough() {
        when(externalInfoDubboService.ragReadDocument(any(RagReadDocumentRpcRequest.class)))
                .thenReturn(RagReadDocumentRpcResponse.newBuilder()
                        .setHttpStatus(404)
                        .setError("对象不存在")
                        .setErrorCode("DOCUMENT_NOT_FOUND")
                        .build());

        ResponseEntity<?> response = controller.readDocument(authentication,
                Map.of("ossKey", "alphafrog-rag/ann/missing.md"));

        assertEquals(404, response.getStatusCode().value());
        assertEquals(Map.of("error", "对象不存在", "errorCode", "DOCUMENT_NOT_FOUND"), response.getBody());
    }

    @Test
    void dubboFailureMapsToFailedToReach() {
        when(externalInfoDubboService.ragReadDocument(any(RagReadDocumentRpcRequest.class)))
                .thenThrow(new RuntimeException("registry unavailable"));

        ResponseEntity<?> response = controller.readDocument(authentication, Map.of("ossKey", "k"));

        assertEquals(500, response.getStatusCode().value());
        assertEquals(Map.of("error", "Failed to reach externalInfoService"), response.getBody());
    }
}
