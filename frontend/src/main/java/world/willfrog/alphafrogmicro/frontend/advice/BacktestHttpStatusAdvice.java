package world.willfrog.alphafrogmicro.frontend.advice;

import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpResponse;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice;
import world.willfrog.alphafrogmicro.common.dto.ResponseWrapper;

/**
 * 控制器返回规则分仓回测相关业务错误码时，把 HTTP 状态写成 400 或 403。
 * 默认响应包装体的 HTTP 状态恒为 200，需要按 errorCode 改写。
 */
@RestControllerAdvice
public class BacktestHttpStatusAdvice implements ResponseBodyAdvice<Object> {

    public static final String SPAN_EXCEEDS_TEN_YEARS = "BACKTEST_SPAN_EXCEEDS_TEN_YEARS";
    public static final String PORTFOLIO_ACCESS_DENIED = "PORTFOLIO_ACCESS_DENIED";

    @Override
    public boolean supports(MethodParameter returnType, Class<? extends HttpMessageConverter<?>> converterType) {
        return true;
    }

    @Override
    public Object beforeBodyWrite(Object body,
                                  MethodParameter returnType,
                                  MediaType selectedContentType,
                                  Class<? extends HttpMessageConverter<?>> selectedConverterType,
                                  ServerHttpRequest request,
                                  ServerHttpResponse response) {
        if (!(body instanceof ResponseWrapper<?> wrapper)) {
            return body;
        }
        if (SPAN_EXCEEDS_TEN_YEARS.equals(wrapper.getErrorCode())) {
            applyStatus(response, HttpStatus.BAD_REQUEST);
        } else if (PORTFOLIO_ACCESS_DENIED.equals(wrapper.getErrorCode())) {
            applyStatus(response, HttpStatus.FORBIDDEN);
        }
        return body;
    }

    private static void applyStatus(ServerHttpResponse response, HttpStatus status) {
        response.setStatusCode(status);
        if (response instanceof ServletServerHttpResponse servletResponse) {
            HttpServletResponse nativeResponse = servletResponse.getServletResponse();
            if (nativeResponse.getStatus() != status.value()) {
                nativeResponse.setStatus(status.value());
            }
        }
    }
}
