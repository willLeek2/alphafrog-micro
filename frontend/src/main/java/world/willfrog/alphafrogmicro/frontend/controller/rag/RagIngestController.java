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
 * RAG 向量写入入口（公网侧）。
 *
 * <p>校验当前 JWT 主体为启用状态的管理员用户，通过后经注册中心调用资讯服务写入 Qdrant。
 */
@RestController
@RequestMapping("/rag")
@RequiredArgsConstructor
@Slf4j
public class RagIngestController {

    private final AdminUserAccessService adminUserAccessService;
    private final ExternalInfoDubboService externalInfoDubboService;

    @PostMapping("/ingest")
    public ResponseEntity<?> ingest(
            Authentication authentication,
            @RequestBody Map<String, Object> body) {

        if (!adminUserAccessService.isActiveAdmin(authentication)) {
            log.warn("[RagIngestController] Unauthorized ingest attempt");
            return ResponseEntity.status(403).body(Map.of("error", "Forbidden"));
        }

        try {
            var response = externalInfoDubboService.ragIngest(RagAdminDubboBodies.ingestRequest(body));
            log.info("[RagIngestController] Dubbo ingest status={}", response.getHttpStatus());
            return RagAdminDubboBodies.ingestResponse(response);
        } catch (Exception e) {
            log.error("[RagIngestController] Failed to call ragIngest: {}", e.getMessage());
            return RagAdminDubboBodies.failedToReach();
        }
    }
}
