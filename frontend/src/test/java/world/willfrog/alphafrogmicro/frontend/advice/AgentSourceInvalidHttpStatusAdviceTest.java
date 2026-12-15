package world.willfrog.alphafrogmicro.frontend.advice;

import org.junit.jupiter.api.Test;
import org.springframework.http.server.ServletServerHttpResponse;
import org.springframework.mock.web.MockHttpServletResponse;
import world.willfrog.alphafrogmicro.common.dto.ResponseCode;
import world.willfrog.alphafrogmicro.common.dto.ResponseWrapper;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

class AgentSourceInvalidHttpStatusAdviceTest {

    @Test
    void mapsAgentSourceInvalidBodyToHttp400() {
        AgentSourceInvalidHttpStatusAdvice advice = new AgentSourceInvalidHttpStatusAdvice();
        MockHttpServletResponse servletResponse = new MockHttpServletResponse();
        ServletServerHttpResponse response = new ServletServerHttpResponse(servletResponse);
        ResponseWrapper<Map<String, Object>> body = ResponseWrapper.<Map<String, Object>>builder()
                .code(ResponseCode.PARAM_ERROR.getCode())
                .errorCode("AGENT_SOURCE_INVALID")
                .message("网页搜索来源不存在: bogus")
                .data(Map.of())
                .timestamp(System.currentTimeMillis())
                .build();

        Object returned = advice.beforeBodyWrite(
                body, null, null, null, null, response);

        assertSame(body, returned);
        assertEquals(400, servletResponse.getStatus());
    }

    @Test
    void leavesOtherErrorBodiesWithDefaultHttpStatus() {
        AgentSourceInvalidHttpStatusAdvice advice = new AgentSourceInvalidHttpStatusAdvice();
        MockHttpServletResponse servletResponse = new MockHttpServletResponse();
        ServletServerHttpResponse response = new ServletServerHttpResponse(servletResponse);
        ResponseWrapper<Map<String, Object>> body = ResponseWrapper.<Map<String, Object>>builder()
                .code(ResponseCode.FORBIDDEN.getCode())
                .errorCode("AGENT_PERMISSION_DENIED")
                .message("当前角色无权使用网页搜索来源")
                .data(Map.of())
                .timestamp(System.currentTimeMillis())
                .build();

        Object returned = advice.beforeBodyWrite(
                body, null, null, null, null, response);

        assertSame(body, returned);
        assertEquals(200, servletResponse.getStatus());
    }
}
