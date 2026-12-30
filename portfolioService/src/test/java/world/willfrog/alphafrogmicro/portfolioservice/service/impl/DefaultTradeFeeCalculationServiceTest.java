package world.willfrog.alphafrogmicro.portfolioservice.service.impl;

import org.junit.jupiter.api.Test;
import world.willfrog.alphafrogmicro.common.dto.ResponseCode;
import world.willfrog.alphafrogmicro.portfolioservice.exception.BizException;
import world.willfrog.alphafrogmicro.portfolioservice.service.TradeFeeCalculationService;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class DefaultTradeFeeCalculationServiceTest {

    private final TradeFeeCalculationService service = new DefaultTradeFeeCalculationService();

    @Test
    void listedStockWithPositiveRateUsesNotionalTimesRateRoundedToFen() {
        assertEquals(new BigDecimal("0.25"),
                service.calculate("BUY", "stock", new BigDecimal("100"), new BigDecimal("10"),
                        new BigDecimal("0.00025")));
        assertEquals(new BigDecimal("0.31"),
                service.calculate("SELL", "ETF", new BigDecimal("100"), new BigDecimal("12.34"),
                        new BigDecimal("0.00025")));
        assertEquals(new BigDecimal("2.50"),
                service.calculate("buy", "listed_fund", new BigDecimal("1000"), new BigDecimal("10"),
                        new BigDecimal("0.00025")));
    }

    @Test
    void missingZeroRateSlippageStampTaxAndOtcReturnZero() {
        assertEquals(new BigDecimal("0.00"),
                service.calculate("BUY", "stock", new BigDecimal("100"), new BigDecimal("10"), null));
        assertEquals(new BigDecimal("0.00"),
                service.calculate("SELL", "stock", new BigDecimal("100"), new BigDecimal("10"),
                        BigDecimal.ZERO));
        assertEquals(new BigDecimal("0.00"),
                service.calculate("BUY", "slippage", new BigDecimal("100"), new BigDecimal("10"),
                        new BigDecimal("0.00025")));
        assertEquals(new BigDecimal("0.00"),
                service.calculate("SELL", "stamp_tax", new BigDecimal("100"), new BigDecimal("10"),
                        new BigDecimal("0.00025")));
        assertEquals(new BigDecimal("0.00"),
                service.calculate("BUY", "fund", new BigDecimal("1000"), new BigDecimal("1.5"),
                        new BigDecimal("0.001")));
        assertEquals(new BigDecimal("0.00"),
                service.calculate("SELL", "otc_redemption", new BigDecimal("1000"), new BigDecimal("1.5"),
                        new BigDecimal("0.001")));
    }

    @Test
    void negativeRateOrIllegalQuantityPriceThrowParamError() {
        assertEquals(ResponseCode.PARAM_ERROR,
                assertThrows(BizException.class, () -> service.calculate("BUY", "stock",
                        new BigDecimal("100"), new BigDecimal("10"), new BigDecimal("-0.0001"))).getCode());
        assertEquals(ResponseCode.PARAM_ERROR,
                assertThrows(BizException.class, () -> service.calculate("BUY", "stock",
                        BigDecimal.ZERO, new BigDecimal("10"), new BigDecimal("0.00025"))).getCode());
        assertEquals(ResponseCode.PARAM_ERROR,
                assertThrows(BizException.class, () -> service.calculate("SELL", "stock",
                        new BigDecimal("100"), new BigDecimal("-1"), new BigDecimal("0.00025"))).getCode());
        assertEquals(ResponseCode.PARAM_ERROR,
                assertThrows(BizException.class, () -> service.calculate("HOLD", "stock",
                        new BigDecimal("100"), new BigDecimal("10"), new BigDecimal("0.00025"))).getCode());
    }
}
