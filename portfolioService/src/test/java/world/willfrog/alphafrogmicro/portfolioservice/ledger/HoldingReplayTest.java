package world.willfrog.alphafrogmicro.portfolioservice.ledger;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HoldingReplayTest {

    @Test
    void keepsSixDecimalFundQuantityAndWeightedCost() {
        List<ReplayPosition> positions = HoldingReplay.replay(List.of(
                leg(1, "2024-01-03", "BUY", "588.0875", "2.3466"),
                leg(2, "2024-01-04", "BUY", "100", "2.5000")
        ));
        assertEquals(1, positions.size());
        assertEquals(new BigDecimal("688.0875"), positions.get(0).quantity());
        BigDecimal expected = new BigDecimal("588.0875").multiply(new BigDecimal("2.3466"))
                .add(new BigDecimal("100").multiply(new BigDecimal("2.5000")))
                .divide(new BigDecimal("688.0875"), 6, java.math.RoundingMode.HALF_UP);
        assertEquals(expected, positions.get(0).avgCost());
    }

    @Test
    void sellUsesAverageCostAndClearsAZeroPosition() {
        List<ReplayPosition> positions = HoldingReplay.replay(List.of(
                leg(1, "2024-01-03", "BUY", "10", "1200"),
                leg(2, "2024-01-04", "SELL", "10", "1230")
        ));
        assertTrue(positions.isEmpty());
    }

    @Test
    void rejectsASellDatedBeforeTheBuy() {
        NegativeHoldingException error = assertThrows(NegativeHoldingException.class, () -> HoldingReplay.replay(List.of(
                leg(2, "2024-01-10", "BUY", "1", "10"),
                leg(1, "2024-01-03", "SELL", "1", "10")
        )));
        assertEquals(LocalDate.parse("2024-01-03"), error.getTradeDate());
    }

    @Test
    void rejectsRemovingTheEarlyBuyThatLaterSellsDependOn() {
        assertThrows(NegativeHoldingException.class, () -> HoldingReplay.replay(List.of(
                leg(2, "2024-01-10", "SELL", "1", "10")
        )));
    }

    @Test
    void keepsCurrenciesSeparate() {
        ReplayLeg cny = new ReplayLeg(1, "600519.SH", "stock", "CNY", "SSE",
                LocalDate.parse("2024-01-03"), "BUY", new BigDecimal("1"), new BigDecimal("10"));
        ReplayLeg usd = new ReplayLeg(2, "AAPL.US", "us_stock", "USD", "NASDAQ",
                LocalDate.parse("2024-01-03"), "BUY", new BigDecimal("1"), new BigDecimal("180"));
        List<ReplayPosition> positions = HoldingReplay.replay(List.of(usd, cny));
        assertEquals(2, positions.size());
    }

    @Test
    void clearsAPositionWhenPartialSellsLeaveOnlyDust() {
        List<ReplayPosition> cleared = HoldingReplay.replay(List.of(
                leg(1, "2024-01-03", "BUY", "1", "10"),
                leg(2, "2024-01-04", "SELL", "0.6", "10"),
                leg(3, "2024-01-05", "SELL", "0.3999996", "10")
        ));
        assertTrue(cleared.isEmpty());

        List<ReplayPosition> kept = HoldingReplay.replay(List.of(
                leg(1, "2024-01-03", "BUY", "1", "10"),
                leg(2, "2024-01-04", "SELL", "0.999999", "10")
        ));
        assertEquals(new BigDecimal("0.000001"), kept.get(0).quantity());
    }

    @Test
    void rejectsANegativeRemainderSmallerThanDust() {
        NegativeHoldingException error = assertThrows(NegativeHoldingException.class, () -> HoldingReplay.replay(List.of(
                leg(1, "2024-01-03", "BUY", "1", "10"),
                leg(2, "2024-01-04", "SELL", "1.0000004", "10")
        )));
        assertEquals(LocalDate.parse("2024-01-04"), error.getTradeDate());
    }

    private static ReplayLeg leg(long id, String date, String side, String quantity, String price) {
        return new ReplayLeg(id, "000001.OF", "fund", "CNY", "",
                LocalDate.parse(date), side, new BigDecimal(quantity), new BigDecimal(price));
    }
}
