package world.willfrog.alphafrogmicro.frontend.advice;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import world.willfrog.agent.platform.capability.AgentPermissionDeniedException;
import world.willfrog.alphafrogmicro.common.dto.ResponseWrapper;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 把业务角色权限拒绝映射成 HTTP 403。必须排在通用 Exception 处理之前。
 */
@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
public class AgentPermissionDeniedAdvice {

    @ExceptionHandler(AgentPermissionDeniedException.class)
    public ResponseEntity<ResponseWrapper<Map<String, Object>>> handle(AgentPermissionDeniedException exception) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("deniedFields", exception.deniedFields());
        data.put("roleKey", exception.roleKey());
        return ResponseEntity.status(HttpStatus.FORBIDDEN)
                .body(ResponseWrapper.permissionDenied(exception.getMessage(), data));
    }
}
