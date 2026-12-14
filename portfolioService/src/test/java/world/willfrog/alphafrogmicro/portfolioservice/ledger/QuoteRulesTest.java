package world.willfrog.alphafrogmicro.portfolioservice.ledger;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class QuoteRulesTest {

    @Test
    void acceptsBandEndpointAfterRoundingDoubleNoise() {
        BigDecimal price = new BigDecimal("6.600000");
        assertTrue(QuoteRules.withinRawBand(price, 6.6000000000000005d, 6.6000000000000005d));
    }

    @Test
    void rejectsPriceOutsideTheRoundedBand() {
        assertFalse(QuoteRules.withinRawBand(new BigDecimal("6.600001"), 6.6000000000000005d, 6.6000000000000005d));
    }

    @Test
    void matchesFundNavAtFourDecimals() {
        assertTrue(QuoteRules.matchesUnitNav(new BigDecimal("2.4277"), 2.42774d));
        assertFalse(QuoteRules.matchesUnitNav(new BigDecimal("2.4278"), 2.4277d));
    }

    @Test
    void countsSignificantDecimalScale() {
        assertTrue(QuoteRules.decimalScale(new BigDecimal("3.852")) <= 6);
        assertTrue(QuoteRules.decimalScale(new BigDecimal("1.0000001")) > 6);
    }
}
