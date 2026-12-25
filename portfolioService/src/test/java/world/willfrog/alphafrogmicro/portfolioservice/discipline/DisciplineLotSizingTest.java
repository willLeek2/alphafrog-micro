package world.willfrog.alphafrogmicro.portfolioservice.discipline;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;

class DisciplineLotSizingTest {

    private static void assertQty(String expected, BigDecimal actual) {
        assertEquals(0, new BigDecimal(expected).compareTo(actual),
                () -> "expected " + expected + " but was " + actual);
    }

    @Test
    void buyFloorsToLotOfOneHundred() {
        assertQty("900",
                DisciplineLotSizing.roundBuy("600000.SH", "stock", new BigDecimal("977.27"),
                        new BigDecimal("10"), new BigDecimal("1000000")));
    }

    @Test
    void sellCeilsToLotOfOneHundred() {
        assertQty("500",
                DisciplineLotSizing.roundSell("600000.SH", "stock", new BigDecimal("471.15"),
                        new BigDecimal("10000")));
        assertQty("1800",
                DisciplineLotSizing.roundSell("600000.SH", "etf", new BigDecimal("1745.45"),
                        new BigDecimal("10000")));
    }

    @Test
    void starBoardUsesLotOfTwoHundred() {
        assertQty("800",
                DisciplineLotSizing.roundBuy("688001.SH", "stock", new BigDecimal("977.27"),
                        new BigDecimal("10"), new BigDecimal("1000000")));
        assertQty("400",
                DisciplineLotSizing.roundBuy("689001.SH", "stock", new BigDecimal("500"),
                        new BigDecimal("10"), new BigDecimal("1000000")));
        assertQty("600",
                DisciplineLotSizing.roundSell("688001.SH", "stock", new BigDecimal("471.15"),
                        new BigDecimal("10000")));
    }

    @Test
    void fundDoesNotRoundToLot() {
        assertQty("977.27",
                DisciplineLotSizing.roundBuy("000001", "fund", new BigDecimal("977.27"),
                        new BigDecimal("1"), new BigDecimal("1000000")));
        assertQty("471.15",
                DisciplineLotSizing.roundSell("000001", "fund", new BigDecimal("471.15"),
                        new BigDecimal("500")));
        assertQty("80",
                DisciplineLotSizing.roundSell("000001", "fund", new BigDecimal("100"),
                        new BigDecimal("80")));
    }

    @Test
    void buyCannotExceedCashAndNeedsOneLot() {
        assertQty("800",
                DisciplineLotSizing.roundBuy("600000.SH", "stock", new BigDecimal("977.27"),
                        new BigDecimal("10"), new BigDecimal("8500")));
        assertQty("0",
                DisciplineLotSizing.roundBuy("600000.SH", "stock", new BigDecimal("977.27"),
                        new BigDecimal("10"), new BigDecimal("900")));
        assertQty("0",
                DisciplineLotSizing.roundBuy("600000.SH", "stock", new BigDecimal("977.27"),
                        new BigDecimal("0"), new BigDecimal("1000000")));
    }

    @Test
    void sellCannotExceedHoldingAndNeedsOneLot() {
        assertQty("400",
                DisciplineLotSizing.roundSell("600000.SH", "stock", new BigDecimal("471.15"),
                        new BigDecimal("450")));
        assertQty("0",
                DisciplineLotSizing.roundSell("600000.SH", "stock", new BigDecimal("471.15"),
                        new BigDecimal("50")));
    }
}
