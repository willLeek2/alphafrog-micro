package world.willfrog.alphafrogmicro.frontend.service.trace;

import org.springframework.http.ResponseEntity;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 运行轨迹只读查询的参数错误或只读连接不可用。
 */
public class AgentRunTraceQueryException extends RuntimeException {

    private final int httpStatus;
    private final String errorCode;

    public AgentRunTraceQueryException(int httpStatus, String errorCode, String message) {
        super(message);
        this.httpStatus = httpStatus;
        this.errorCode = errorCode;
    }

    public static AgentRunTraceQueryException invalidArgument(String message) {
        return new AgentRunTraceQueryException(400, "INVALID_ARGUMENT", message);
    }

    public static AgentRunTraceQueryException readUnavailable(String message) {
        return new AgentRunTraceQueryException(503, "TRACE_READ_UNAVAILABLE", message);
    }

    public static AgentRunTraceQueryException notFound(String errorCode, String message) {
        return new AgentRunTraceQueryException(404, errorCode, message);
    }

    public static AgentRunTraceQueryException internal(String message) {
        return new AgentRunTraceQueryException(500, "INTERNAL_ERROR", message);
    }

    public int httpStatus() {
        return httpStatus;
    }

    public String errorCode() {
        return errorCode;
    }

    public ResponseEntity<Map<String, Object>> toResponse() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", getMessage() == null ? "" : getMessage());
        body.put("errorCode", errorCode);
        return ResponseEntity.status(httpStatus).body(body);
    }
}
