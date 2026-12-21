package world.willfrog.alphafrogmicro.portfolioservice.handler;

import org.junit.jupiter.api.Test;
import org.springframework.core.MethodParameter;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import world.willfrog.alphafrogmicro.common.dto.ResponseCode;
import world.willfrog.alphafrogmicro.common.dto.ResponseWrapper;
import world.willfrog.alphafrogmicro.portfolioservice.calculation.CalculationObjectType;
import world.willfrog.alphafrogmicro.portfolioservice.calculation.DelistedBuyRejectedException;
import world.willfrog.alphafrogmicro.portfolioservice.calculation.InvalidCalculationRequestException;
import world.willfrog.alphafrogmicro.portfolioservice.calculation.LotSizeRejectedException;
import world.willfrog.alphafrogmicro.portfolioservice.calculation.UnsupportedCalculationObjectException;

import static org.junit.jupiter.api.Assertions.assertEquals;

class GlobalExceptionHandlerTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    @Test
    void invalidCalculationRequestMapsToParamError() {
        ResponseWrapper<Void> response = handler.handleInvalidCalculationRequest(
                new InvalidCalculationRequestException("时区无法识别"));
        assertEquals(ResponseCode.PARAM_ERROR.getCode(), response.getCode());
        assertEquals("时区无法识别", response.getMessage());
    }

    @Test
    void unsupportedCalculationObjectMapsToBusinessError() {
        ResponseWrapper<Void> response = handler.handleUnsupportedCalculationObject(
                new UnsupportedCalculationObjectException(CalculationObjectType.EXTERNAL));
        assertEquals(ResponseCode.BUSINESS_ERROR.getCode(), response.getCode());
        assertEquals("计算对象类别 EXTERNAL 未支持", response.getMessage());
    }

    @Test
    void lotSizeRejectedMapsToBusinessError() {
        ResponseWrapper<Void> response = handler.handleLotSizeRejected(
                new LotSizeRejectedException("下单数量不满足手数"));
        assertEquals(ResponseCode.BUSINESS_ERROR.getCode(), response.getCode());
        assertEquals("下单数量不满足手数", response.getMessage());
    }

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

    @Test
    void delistedBuyRejectedUsesFixedMessage() {
        ResponseWrapper<Void> response = handler.handleDelistedBuyRejected(
                new DelistedBuyRejectedException("other"));
        assertEquals(ResponseCode.BUSINESS_ERROR.getCode(), response.getCode());
        assertEquals("标的已退市，不可买入", response.getMessage());
    }
}
