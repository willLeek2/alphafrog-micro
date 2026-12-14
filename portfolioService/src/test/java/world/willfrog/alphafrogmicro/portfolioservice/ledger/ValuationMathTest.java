package world.willfrog.alphafrogmicro.portfolioservice.ledger;

import org.junit.jupiter.api.Test;
import world.willfrog.alphafrogmicro.portfolioservice.dto.ValuationResponse;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ValuationMathTest {

    @Test
    void emptyPortfolioReturnsOneZeroTotalInBaseCurrency() {
        ValuationResponse response = ValuationMath.assemble("2024-01-05", "CNY", List.of());
        assertFalse(response.getMultiCurrencyMixed());
        assertEquals(1, response.getCurrencyTotals().size());
        assertEquals("CNY", response.getCurrencyTotals().get(0).getCurrency());
        assertEquals(new BigDecimal("0.00"), response.getTotalValue());
    }

    @Test
    void mixedCurrenciesLeaveTheTopTotalEmpty() {
        ValuationResponse response = ValuationMath.assemble("2024-01-05", "CNY", List.of(
                line("600519.SH", "CNY", "10", "1200", "1230", "2024-01-04", "CARRY_FORWARD"),
                line("AAPL.US", "USD", "1", "180", "190", "2024-01-05", "EXACT_DATE")
        ));
        assertTrue(response.getMultiCurrencyMixed());
        assertNull(response.getTotalValue());
        assertNull(response.getPnlAbs());
        assertEquals(2, response.getCurrencyTotals().size());
        assertEquals("CARRY_FORWARD", response.getPositions().get(0).getPriceStatus());
    }

    @Test
    void singleCurrencyFillsTheTopTotal() {
        ValuationResponse response = ValuationMath.assemble("2024-01-05", "CNY", List.of(
                line("000001.OF", "CNY", "588.0875", "2.3466", "2.4277", "2024-01-05", "EXACT_DATE")
        ));
        assertFalse(response.getMultiCurrencyMixed());
        assertEquals(new BigDecimal("1427.70"), response.getTotalValue());
        assertEquals(new BigDecimal("47.69"), response.getPnlAbs());
    }

    private static ValuationMath.PricedLine line(String symbol, String currency, String quantity, String avg, String last,
                                                String priceDate, String status) {
        return new ValuationMath.PricedLine(symbol, symbol, "stock", currency,
                new BigDecimal(quantity), new BigDecimal(avg), new BigDecimal(last), priceDate, status);
    }
}
