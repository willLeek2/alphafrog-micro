package world.willfrog.alphafrogmicro.frontend.controller.rag;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import world.willfrog.alphafrogmicro.externalinfo.idl.ExternalInfoDubboService;
import world.willfrog.alphafrogmicro.frontend.service.AdminUserAccessService;

import java.util.Map;

/**
 * RAG 原文读取公网侧入口。
 *
 * <p>校验当前 JWT 主体为启用状态的管理员用户，通过后经注册中心调用资讯服务，按对象路径
 * 从对象存储读取正文的一个字符窗口（offset / limit 单位是字符），供人工核对与补偿扫描使用。</p>
 */
@RestController
@RequestMapping("/rag")
@RequiredArgsConstructor
@Slf4j
public class RagDocumentController {

    private final AdminUserAccessService adminUserAccessService;
    private final ExternalInfoDubboService externalInfoDubboService;

    @PostMapping("/documents/read")
    public ResponseEntity<?> readDocument(
            Authentication authentication,
            @RequestBody Map<String, Object> body) {
        if (!adminUserAccessService.isActiveAdmin(authentication)) {
            log.warn("[RagDocumentController] Unauthorized readDocument attempt");
            return ResponseEntity.status(403).body(Map.of("error", "Forbidden"));
        }
        try {
            var response = externalInfoDubboService.ragReadDocument(RagAdminDubboBodies.readDocumentRequest(body));
            log.info("[RagDocumentController] Dubbo readDocument status={}", response.getHttpStatus());
            return RagAdminDubboBodies.readDocumentResponse(response);
        } catch (Exception e) {
            log.error("[RagDocumentController] Failed to call ragReadDocument: {}", e.getMessage());
            return RagAdminDubboBodies.failedToReach();
        }
    }
}
