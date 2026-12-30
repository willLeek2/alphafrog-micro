package world.willfrog.alphafrogmicro.portfolioservice.handler;

import org.junit.jupiter.api.Test;
import org.springframework.core.MethodParameter;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import world.willfrog.alphafrogmicro.common.dto.ResponseCode;
import world.willfrog.alphafrogmicro.common.dto.ResponseWrapper;

import static org.junit.jupiter.api.Assertions.assertEquals;

class GlobalExceptionHandlerTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    @Test
    void missingRequestParameterMapsToParamError() {
        ResponseWrapper<Void> response = handler.handleValidations(
                new MissingServletRequestParameterException("from", "String"));
        assertEquals(ResponseCode.PARAM_ERROR.getCode(), response.getCode());
        assertEquals("参数格式错误", response.getMessage());
    }

    @Test
    void missingUserHeaderMapsToUnauthorized() throws Exception {
        MethodParameter parameter = new MethodParameter(
                GlobalExceptionHandlerTest.class.getDeclaredMethod("headerSink", String.class), 0);
        ResponseWrapper<Void> response = handler.handleMissingHeader(
                new MissingRequestHeaderException("X-User-Id", parameter));
        assertEquals(ResponseCode.UNAUTHORIZED.getCode(), response.getCode());
        assertEquals("未登录或用户不存在", response.getMessage());
    }

    @SuppressWarnings("unused")
    private static void headerSink(String userId) {
    }
}
