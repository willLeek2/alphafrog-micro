package world.willfrog.alphafrogmicro.frontend.advice;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import world.willfrog.alphafrogmicro.frontend.service.FetchApiException;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 把 {@link FetchApiException} 统一转换成 {@code {"error":"...","errorCode":"..."}} 错误体。
 *
 * <p>只处理抓取任务控制面自己抛出的 {@link FetchApiException}，不影响其他接口的异常处理。</p>
 */
@RestControllerAdvice
public class FetchApiExceptionHandler {

    @ExceptionHandler(FetchApiException.class)
    public ResponseEntity<Map<String, Object>> handleFetchApiException(FetchApiException ex) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", ex.getMessage());
        body.put("errorCode", ex.getErrorCode());
        return ResponseEntity.status(ex.getHttpStatus()).body(body);
    }
}
