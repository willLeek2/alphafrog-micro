package world.willfrog.alphafrogmicro.frontend.advice;

import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.MethodParameter;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpResponse;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice;
import world.willfrog.alphafrogmicro.common.dto.ResponseWrapper;

/**
 * 控制器直接返回 {@code ResponseWrapper.permissionDenied} 时，把 HTTP 状态写成 403。
 */
@RestControllerAdvice
public class AgentPermissionDeniedHttpStatusAdvice implements ResponseBodyAdvice<Object> {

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
                && "AGENT_PERMISSION_DENIED".equals(wrapper.getErrorCode())) {
            response.setStatusCode(org.springframework.http.HttpStatus.FORBIDDEN);
            if (response instanceof ServletServerHttpResponse servletResponse) {
                HttpServletResponse nativeResponse = servletResponse.getServletResponse();
                if (nativeResponse.getStatus() != 403) {
                    nativeResponse.setStatus(403);
                }
            }
        }
        return body;
    }
}
