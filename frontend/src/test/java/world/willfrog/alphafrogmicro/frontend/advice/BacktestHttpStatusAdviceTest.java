package world.willfrog.alphafrogmicro.frontend.advice;

import org.junit.jupiter.api.Test;
import org.springframework.http.server.ServletServerHttpResponse;
import org.springframework.mock.web.MockHttpServletResponse;
import world.willfrog.alphafrogmicro.common.dto.ResponseCode;
import world.willfrog.alphafrogmicro.common.dto.ResponseWrapper;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

class BacktestHttpStatusAdviceTest {

    @Test
    void mapsTenYearSpanBodyToHttp400() {
        BacktestHttpStatusAdvice advice = new BacktestHttpStatusAdvice();
        MockHttpServletResponse servletResponse = new MockHttpServletResponse();
        ServletServerHttpResponse response = new ServletServerHttpResponse(servletResponse);
        ResponseWrapper<Map<String, Object>> body = ResponseWrapper.<Map<String, Object>>builder()
                .code(ResponseCode.PARAM_ERROR.getCode())
                .errorCode(BacktestHttpStatusAdvice.SPAN_EXCEEDS_TEN_YEARS)
                .message("回测区间不能超过十年")
                .data(Map.of())
                .timestamp(System.currentTimeMillis())
                .build();

        Object returned = advice.beforeBodyWrite(body, null, null, null, null, response);

        assertSame(body, returned);
        assertEquals(400, servletResponse.getStatus());
    }

    @Test
    void mapsPortfolioAccessDeniedBodyToHttp403() {
        BacktestHttpStatusAdvice advice = new BacktestHttpStatusAdvice();
        MockHttpServletResponse servletResponse = new MockHttpServletResponse();
        ServletServerHttpResponse response = new ServletServerHttpResponse(servletResponse);
        ResponseWrapper<Map<String, Object>> body = ResponseWrapper.<Map<String, Object>>builder()
                .code(ResponseCode.FORBIDDEN.getCode())
                .errorCode(BacktestHttpStatusAdvice.PORTFOLIO_ACCESS_DENIED)
                .message("无权访问该组合")
                .data(Map.of())
                .timestamp(System.currentTimeMillis())
                .build();

        Object returned = advice.beforeBodyWrite(body, null, null, null, null, response);

        assertSame(body, returned);
        assertEquals(403, servletResponse.getStatus());
    }

    @Test
    void leavesOtherErrorBodiesWithDefaultHttpStatus() {
        BacktestHttpStatusAdvice advice = new BacktestHttpStatusAdvice();
        MockHttpServletResponse servletResponse = new MockHttpServletResponse();
        ServletServerHttpResponse response = new ServletServerHttpResponse(servletResponse);
        ResponseWrapper<Map<String, Object>> body = ResponseWrapper.<Map<String, Object>>builder()
                .code(ResponseCode.PARAM_ERROR.getCode())
                .errorCode("AGENT_SOURCE_INVALID")
                .message("网页搜索来源不存在")
                .data(Map.of())
                .timestamp(System.currentTimeMillis())
                .build();

        Object returned = advice.beforeBodyWrite(body, null, null, null, null, response);

        assertSame(body, returned);
        assertEquals(200, servletResponse.getStatus());
    }

    @Test
    void mapsPortfolioDownstreamUnavailableBodyToHttp502() {
        BacktestHttpStatusAdvice advice = new BacktestHttpStatusAdvice();
        MockHttpServletResponse servletResponse = new MockHttpServletResponse();
        ServletServerHttpResponse response = new ServletServerHttpResponse(servletResponse);
        ResponseWrapper<Map<String, Object>> body = ResponseWrapper.<Map<String, Object>>builder()
                .code(ResponseCode.EXTERNAL_SERVICE_ERROR.getCode())
                .errorCode(BacktestHttpStatusAdvice.PORTFOLIO_DOWNSTREAM_UNAVAILABLE)
                .message("组合服务暂时不可用")
                .data(Map.of())
                .timestamp(System.currentTimeMillis())
                .build();

        Object returned = advice.beforeBodyWrite(body, null, null, null, null, response);

        assertSame(body, returned);
        assertEquals(502, servletResponse.getStatus());
    }

    @Test
    void mapsInvalidDatesBodyToHttp400() {
        BacktestHttpStatusAdvice advice = new BacktestHttpStatusAdvice();
        MockHttpServletResponse servletResponse = new MockHttpServletResponse();
        ServletServerHttpResponse response = new ServletServerHttpResponse(servletResponse);
        ResponseWrapper<Map<String, Object>> body = ResponseWrapper.<Map<String, Object>>builder()
                .code(ResponseCode.PARAM_ERROR.getCode())
                .errorCode(BacktestHttpStatusAdvice.INVALID_DATES)
                .message("回测结束日期不能早于开始日期")
                .data(Map.of())
                .timestamp(System.currentTimeMillis())
                .build();

        Object returned = advice.beforeBodyWrite(body, null, null, null, null, response);

        assertSame(body, returned);
        assertEquals(400, servletResponse.getStatus());
    }
}
