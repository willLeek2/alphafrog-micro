package world.willfrog.alphafrogmicro.frontend.controller.rag;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import world.willfrog.alphafrogmicro.externalinfo.idl.ExternalInfoDubboService;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagReconcileRpcRequest;
import world.willfrog.alphafrogmicro.frontend.service.AdminUserAccessService;

import java.util.Map;

/**
 * 知识库对账公网侧入口。
 *
 * <p>校验当前 JWT 主体为启用状态的管理员用户，通过后经注册中心调用资讯服务的对账：
 * 数据库两张记录表与向量库集合双向核对，输出表级计数、向量库点数分布与四类不一致清单，
 * 供试点验收使用。只读，不接受任何参数。</p>
 */
@RestController
@RequestMapping("/rag")
@RequiredArgsConstructor
@Slf4j
public class RagReconcileController {

    private final AdminUserAccessService adminUserAccessService;
    private final ExternalInfoDubboService externalInfoDubboService;

    @GetMapping("/reconcile")
    public ResponseEntity<?> reconcile(Authentication authentication) {
        if (!adminUserAccessService.isActiveAdmin(authentication)) {
            log.warn("[RagReconcileController] Unauthorized reconcile attempt");
            return ResponseEntity.status(403).body(Map.of("error", "Forbidden"));
        }
        try {
            var response = externalInfoDubboService.ragReconcile(RagReconcileRpcRequest.newBuilder().build());
            log.info("[RagReconcileController] Dubbo reconcile status={}", response.getHttpStatus());
            return RagAdminDubboBodies.reconcileResponse(response);
        } catch (Exception e) {
            log.error("[RagReconcileController] Failed to call ragReconcile: {}", e.getMessage());
            return RagAdminDubboBodies.failedToReach();
        }
    }
}
