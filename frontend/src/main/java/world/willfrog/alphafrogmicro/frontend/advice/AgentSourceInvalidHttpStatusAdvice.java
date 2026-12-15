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
import world.willfrog.agent.platform.capability.AgentSourceInvalidException;
import world.willfrog.alphafrogmicro.common.dto.ResponseWrapper;

/**
 * 控制器直接返回错误码为 {@code AGENT_SOURCE_INVALID} 的响应时，把 HTTP 状态写成 400。
 */
@RestControllerAdvice
public class AgentSourceInvalidHttpStatusAdvice implements ResponseBodyAdvice<Object> {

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
        if (body instanceof ResponseWrapper<?> wrapper
                && AgentSourceInvalidException.ERROR_CODE.equals(wrapper.getErrorCode())) {
            response.setStatusCode(HttpStatus.BAD_REQUEST);
            if (response instanceof ServletServerHttpResponse servletResponse) {
                HttpServletResponse nativeResponse = servletResponse.getServletResponse();
                if (nativeResponse.getStatus() != HttpStatus.BAD_REQUEST.value()) {
                    nativeResponse.setStatus(HttpStatus.BAD_REQUEST.value());
                }
            }
        }
        return body;
    }
}
