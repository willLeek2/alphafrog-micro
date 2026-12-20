package world.willfrog.alphafrogmicro.portfolioservice.calculation;

import org.junit.jupiter.api.Test;
import world.willfrog.alphafrogmicro.common.dto.ResponseCode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CalculationRequestValidatorTest {

    @Test
    void blankTimezoneFallsBackToAsiaShanghai() {
        assertEquals("Asia/Shanghai",
                CalculationRequestValidator.resolveTimezone(null, "stock", "MARKET_INSTRUMENT", "600036.SH"));
        assertEquals("Asia/Shanghai",
                CalculationRequestValidator.resolveTimezone("  ", "us_stock", "MARKET_INSTRUMENT", "AAPL"));
    }

    @Test
    void usFundIsNotAKnownSymbolType() {
        assertFalse(SymbolTypes.isKnown("us_fund"));
        InvalidCalculationRequestException describe = assertThrows(
                InvalidCalculationRequestException.class,
                () -> CalculationRequestValidator.validateDescribe(DescribeFieldsRequest.builder()
                        .objectType(CalculationObjectType.MARKET_INSTRUMENT.name())
                        .symbolType("us_fund")
                        .build()));
        assertEquals(ResponseCode.PARAM_ERROR, describe.getResponseCode());
        assertTrue(describe.getMessage().contains("symbolType 非法"));
        assertTrue(describe.getMessage().contains("us_fund"));
    }

    @Test
    void ianaTimezoneAccepted() {
        assertEquals("America/New_York",
                CalculationRequestValidator.resolveTimezone(
                        "America/New_York", "stock", "MARKET_INSTRUMENT", "600036.SH"));
    }

    @Test
    void offsetAndGmtAreNotIana() {
        assertFalse(CalculationRequestValidator.isIanaTimezone("+08:00"));
        assertFalse(CalculationRequestValidator.isIanaTimezone("GMT+8"));
        assertTrue(CalculationRequestValidator.isIanaTimezone("Asia/Shanghai"));

        InvalidCalculationRequestException offset = assertThrows(
                InvalidCalculationRequestException.class,
                () -> CalculationRequestValidator.resolveTimezone(
                        "+08:00", "stock", "MARKET_INSTRUMENT", "600036.SH"));
        assertEquals(ResponseCode.PARAM_ERROR, offset.getResponseCode());
        assertTrue(offset.getMessage().contains("时区无法识别"));

        InvalidCalculationRequestException gmt = assertThrows(
                InvalidCalculationRequestException.class,
                () -> CalculationRequestValidator.resolveTimezone(
                        "GMT+8", "stock", "MARKET_INSTRUMENT", "600036.SH"));
        assertTrue(gmt.getMessage().contains("时区无法识别"));
    }
}
