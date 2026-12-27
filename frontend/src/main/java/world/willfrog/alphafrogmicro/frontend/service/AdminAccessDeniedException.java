package world.willfrog.alphafrogmicro.frontend.service;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 管理后台权限检查失败。控制器把它转成 JSON {@code {"error","errorCode"}}。
 */
public class AdminAccessDeniedException extends RuntimeException {

    private final int httpStatus;
    private final String errorCode;

    public AdminAccessDeniedException(int httpStatus, String errorCode, String message) {
        super(message);
        this.httpStatus = httpStatus;
        this.errorCode = errorCode == null ? "FORBIDDEN" : errorCode;
    }

    public static AdminAccessDeniedException forbidden() {
        return new AdminAccessDeniedException(HttpStatus.FORBIDDEN.value(), "FORBIDDEN", "Forbidden");
    }

    public static AdminAccessDeniedException writeDenied() {
        return new AdminAccessDeniedException(HttpStatus.FORBIDDEN.value(), "WRITE_DENIED", "Write access denied");
    }

    public static AdminAccessDeniedException consoleAccessDenied() {
        return new AdminAccessDeniedException(
                HttpStatus.FORBIDDEN.value(),
                "CONSOLE_ACCESS_DENIED",
                "该账号没有统一入口访问权限");
    }

    public static AdminAccessDeniedException thinkingNotAllowed() {
        return new AdminAccessDeniedException(
                HttpStatus.FORBIDDEN.value(),
                "THINKING_NOT_ALLOWED",
                "当前角色不能查看推理文本");
    }

    public int status() {
        return httpStatus;
    }

    public String errorCode() {
        return errorCode;
    }

    public Map<String, Object> toBody() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", getMessage() == null ? "" : getMessage());
        body.put("errorCode", errorCode);
        return body;
    }

    public ResponseEntity<Map<String, Object>> toResponse() {
        return ResponseEntity.status(httpStatus).body(toBody());
    }
}
