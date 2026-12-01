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
 * RAG 元数据查询 / 状态更新公网侧入口。
 *
 * <p>校验当前 JWT 主体为启用状态的管理员用户，通过后经注册中心调用资讯服务。
 */
@RestController
@RequestMapping("/rag/records")
@RequiredArgsConstructor
@Slf4j
public class RagRecordController {

    private final AdminUserAccessService adminUserAccessService;
    private final ExternalInfoDubboService externalInfoDubboService;

    @PostMapping("/list-unprocessed")
    public ResponseEntity<?> listUnprocessed(
            Authentication authentication,
            @RequestBody Map<String, Object> body) {
        if (!adminUserAccessService.isActiveAdmin(authentication)) {
            log.warn("[RagRecordController] Unauthorized listUnprocessed attempt");
            return ResponseEntity.status(403).body(Map.of("error", "Forbidden"));
        }
        try {
            var response = externalInfoDubboService.ragListUnprocessed(RagAdminDubboBodies.listRequest(body));
            log.info("[RagRecordController] Dubbo listUnprocessed status={}", response.getHttpStatus());
            return RagAdminDubboBodies.listResponse(response);
        } catch (Exception e) {
            log.error("[RagRecordController] Failed to call ragListUnprocessed: {}", e.getMessage());
            return RagAdminDubboBodies.failedToReach();
        }
    }

    @PostMapping("/mark-oss-uploaded")
    public ResponseEntity<?> markOssUploaded(
            Authentication authentication,
            @RequestBody Map<String, Object> body) {
        if (!adminUserAccessService.isActiveAdmin(authentication)) {
            log.warn("[RagRecordController] Unauthorized markOssUploaded attempt");
            return ResponseEntity.status(403).body(Map.of("error", "Forbidden"));
        }
        try {
            var response = externalInfoDubboService.ragMarkOssUploaded(RagAdminDubboBodies.markRequest(body));
            log.info("[RagRecordController] Dubbo markOssUploaded status={}", response.getHttpStatus());
            return RagAdminDubboBodies.markResponse(response);
        } catch (Exception e) {
            log.error("[RagRecordController] Failed to call ragMarkOssUploaded: {}", e.getMessage());
            return RagAdminDubboBodies.failedToReach();
        }
    }

    @PostMapping("/mark-vectorized")
    public ResponseEntity<?> markVectorized(
            Authentication authentication,
            @RequestBody Map<String, Object> body) {
        if (!adminUserAccessService.isActiveAdmin(authentication)) {
            log.warn("[RagRecordController] Unauthorized markVectorized attempt");
            return ResponseEntity.status(403).body(Map.of("error", "Forbidden"));
        }
        try {
            var response = externalInfoDubboService.ragMarkVectorized(RagAdminDubboBodies.markRequest(body));
            log.info("[RagRecordController] Dubbo markVectorized status={}", response.getHttpStatus());
            return RagAdminDubboBodies.markResponse(response);
        } catch (Exception e) {
            log.error("[RagRecordController] Failed to call ragMarkVectorized: {}", e.getMessage());
            return RagAdminDubboBodies.failedToReach();
        }
    }
}
