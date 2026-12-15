package world.willfrog.alphafrogmicro.frontend.advice;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import world.willfrog.agent.platform.capability.AgentSourceInvalidException;
import world.willfrog.alphafrogmicro.common.dto.ResponseCode;
import world.willfrog.alphafrogmicro.common.dto.ResponseWrapper;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 把创建任务时的来源选择不合法映射成真实 HTTP 400，错误码 {@code AGENT_SOURCE_INVALID}。
 * 与权限拒绝的 403 映射相互独立，并排在通用异常处理之前。
 */
@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
public class AgentSourceInvalidAdvice {

    @ExceptionHandler(AgentSourceInvalidException.class)
    public ResponseEntity<ResponseWrapper<Map<String, Object>>> handle(AgentSourceInvalidException exception) {
        Map<String, Object> data = new LinkedHashMap<>();
        ResponseWrapper<Map<String, Object>> body = ResponseWrapper.<Map<String, Object>>builder()
                .code(ResponseCode.PARAM_ERROR.getCode())
                .errorCode(AgentSourceInvalidException.ERROR_CODE)
                .message(exception.getMessage())
                .data(data)
                .timestamp(System.currentTimeMillis())
                .build();
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(body);
    }
}
