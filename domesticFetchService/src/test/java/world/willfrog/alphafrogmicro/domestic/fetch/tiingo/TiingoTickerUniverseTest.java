package world.willfrog.alphafrogmicro.domestic.fetch.tiingo;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TiingoTickerUniverseTest {

    @Test
    void zipSplitsStockEtfAndMutualFundAndSkipsShgShePink() {
        byte[] zip = TiingoTestSupport.zipCsv(TiingoTestSupport.sampleUniverseCsv());
        List<TiingoTickerUniverse.TickerRow> rows = TiingoTickerUniverse.parseZip(zip);

        List<String> stocks = rows.stream()
                .filter(TiingoTickerUniverse::acceptStockOrEtf)
                .map(TiingoTickerUniverse.TickerRow::tsCode)
                .toList();
        List<String> funds = rows.stream()
                .filter(TiingoTickerUniverse::acceptMutualFund)
                .map(TiingoTickerUniverse.TickerRow::tsCode)
                .toList();

        assertTrue(stocks.contains("AAPL.US"));
        assertTrue(stocks.contains("SPY.US"));
        assertTrue(stocks.contains("BRK-A.US"));
        assertTrue(stocks.contains("ZERO.US"));
        assertFalse(stocks.contains("000001.US") || stocks.stream().anyMatch(s -> s.startsWith("000001")));
        assertFalse(stocks.stream().anyMatch(s -> s.contains("ABCD")));
        assertEquals(List.of("VFINX.US"), funds);
        assertEquals("BRK-A", rows.stream()
                .filter(r -> "BRK-A.US".equals(r.tsCode()))
                .findFirst()
                .orElseThrow()
                .ticker());
    }

    @Test
    void zipEndDateLaggedByOneSessionStillCountsAsActive() {
        LocalDate today = LocalDate.of(2026, 12, 15);
        TiingoTickerUniverse.TickerRow spy = new TiingoTickerUniverse.TickerRow(
                "SPY", "SPY.US", "NYSE", "ETF", "USD",
                LocalDate.of(1993, 1, 29), LocalDate.of(2026, 12, 14),
                "SPDR S&P 500", null, null, null);
        assertTrue(TiingoTickerUniverse.isActiveOn(spy, today));
        assertTrue(TiingoTickerUniverse.isActiveEndDate(LocalDate.of(2026, 12, 14), today));
        assertTrue(TiingoTickerUniverse.isActiveEndDate(today.minusDays(10), today));
        assertFalse(TiingoTickerUniverse.isActiveEndDate(today.minusDays(11), today));
        assertFalse(TiingoTickerUniverse.isActiveEndDate(LocalDate.of(2020, 1, 1), today));
        assertTrue(TiingoTickerUniverse.isActiveEndDate(null, today));
        assertFalse(TiingoTickerUniverse.isActiveOn(spy, null));
    }
}
