package world.willfrog.alphafrogmicro.portfolioservice.ledger;

import org.junit.jupiter.api.Test;
import world.willfrog.alphafrogmicro.common.dto.ResponseCode;
import world.willfrog.alphafrogmicro.portfolioservice.constants.PortfolioConstants;
import world.willfrog.alphafrogmicro.portfolioservice.exception.BizException;

import java.math.BigDecimal;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TradeLotRulesTest {

    @Test
    void exchangeTradedAssetsTradeInLotsOfOneHundred() {
        for (String type : new String[]{"stock", "etf", "us_stock"}) {
            assertDoesNotThrow(() -> TradeLotRules.validate(type, new BigDecimal("100")));
            assertDoesNotThrow(() -> TradeLotRules.validate(type, new BigDecimal("1500")));
            assertTrue(TradeLotRules.violation(type, new BigDecimal("150")).isPresent());
            assertTrue(TradeLotRules.violation(type, new BigDecimal("50")).isPresent());
            assertEquals("场内资产按手买卖，数量必须是 100 的整数倍且不低于 100（当前 150）",
                    TradeLotRules.violation(type, new BigDecimal("150")).get());
        }
    }

    @Test
    void fundsTradeByAnyPositiveQuantity() {
        assertEquals(Optional.empty(), TradeLotRules.violation("fund", new BigDecimal("2.4277")));
        assertEquals(Optional.empty(), TradeLotRules.violation("fund", new BigDecimal("0.000001")));
    }

    @Test
    void indexCannotBeTraded() {
        BizException error = assertThrows(BizException.class, () -> TradeLotRules.validate("index", new BigDecimal("100")));
        assertEquals(ResponseCode.PARAM_ERROR, error.getCode());
        assertEquals(PortfolioConstants.MESSAGE_INDEX_NOT_TRADABLE, error.getMessage());
    }

    @Test
    void otherTypesAreNotSupportedForManualTrading() {
        assertEquals("该类别这一版不支持手工买卖：bond",
                TradeLotRules.violation("bond", new BigDecimal("100")).get());
        assertEquals("该类别这一版不支持手工买卖：",
                TradeLotRules.violation(" ", new BigDecimal("100")).get());
    }
}
