package world.willfrog.alphafrogmicro.portfolioservice.handler;

import jakarta.validation.ConstraintViolationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import world.willfrog.alphafrogmicro.common.dto.ResponseCode;
import world.willfrog.alphafrogmicro.common.dto.ResponseWrapper;
import world.willfrog.alphafrogmicro.portfolioservice.exception.BizException;
import world.willfrog.alphafrogmicro.portfolioservice.exception.ResultSnapshotException;

@RestControllerAdvice
public class GlobalExceptionHandler {
    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(ResultSnapshotException.class)
    public ResponseWrapper<Void> handleResultSnapshotException(ResultSnapshotException ex) {
        ResponseWrapper<Void> body = ResponseWrapper.error(ex.getCode(), ex.getMessage());
        body.setErrorCode(ex.getErrorCode());
        return body;
    }

    @ExceptionHandler(BizException.class)
    public ResponseWrapper<Void> handleBizException(BizException ex) {
        return ResponseWrapper.error(ex.getCode(), ex.getMessage());
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseWrapper<Void> handleIllegalArg(IllegalArgumentException ex) {
        return ResponseWrapper.error(ResponseCode.PARAM_ERROR, ex.getMessage());
    }

    @ExceptionHandler({
            MethodArgumentNotValidException.class,
            ConstraintViolationException.class,
            MissingServletRequestParameterException.class
    })
    public ResponseWrapper<Void> handleValidations(Exception ex) {
        return ResponseWrapper.error(ResponseCode.PARAM_ERROR, "参数格式错误");
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseWrapper<Void> handleUnreadable(HttpMessageNotReadableException ex) {
        return ResponseWrapper.error(ResponseCode.PARAM_ERROR, "参数格式错误");
    }

    @ExceptionHandler(MissingRequestHeaderException.class)
    public ResponseWrapper<Void> handleMissingHeader(MissingRequestHeaderException ex) {
        if ("X-User-Id".equals(ex.getHeaderName())) {
            return ResponseWrapper.error(ResponseCode.UNAUTHORIZED, "未登录或用户不存在");
        }
        return ResponseWrapper.error(ResponseCode.PARAM_ERROR, "参数格式错误");
    }

    @ExceptionHandler(Exception.class)
    public ResponseWrapper<Void> handleOther(Exception ex) {
        log.error("Unexpected error", ex);
        return ResponseWrapper.error(ResponseCode.SYSTEM_ERROR, "系统异常，请稍后再试");
    }
}
