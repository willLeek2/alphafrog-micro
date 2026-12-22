package world.willfrog.alphafrogmicro.portfolioservice.ledger;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CashTimelineTest {

    @Test
    void sortsByDateThenExistingBeforeProposedThenOrderKey() {
        CashTimeline.Effect late = effect("2024-01-05", 1, false, "CNY", "10");
        CashTimeline.Effect proposedSameDay = effect("2024-01-05", 1, true, "CNY", "-3");
        CashTimeline.Effect early = effect("2024-01-02", 9, false, "CNY", "5");

        List<CashTimeline.Effect> ordered = CashTimeline.ordered(List.of(late, proposedSameDay, early));

        assertEquals(List.of(early, late, proposedSameDay), ordered);
    }

    @Test
    void runningNegativeIsReportedWithDateCurrencyAndDeficit() {
        Optional<CashTimeline.Violation> violation = CashTimeline.firstNegative(List.of(
                effect("2024-01-02", 1, false, "CNY", "100"),
                effect("2024-01-03", 2, true, "CNY", "-150")));

        assertTrue(violation.isPresent());
        assertEquals(LocalDate.parse("2024-01-03"), violation.get().date());
        assertEquals("CNY", violation.get().currency());
        assertEquals(0, new BigDecimal("50").compareTo(violation.get().deficit()));
        assertEquals("2024-01-03 还差 50 CNY", violation.get().describe());
        assertNull(violation.get().row());
    }

    @Test
    void currenciesAreTrackedSeparately() {
        Optional<CashTimeline.Violation> violation = CashTimeline.firstNegative(List.of(
                effect("2024-01-02", 1, false, "CNY", "100"),
                effect("2024-01-03", 2, true, "USD", "-150")));

        // 美元不足与人民币余额无关，这里人民币够用、美元没有入金，所以报美元的缺口。
        assertTrue(violation.isPresent());
        assertEquals("USD", violation.get().currency());
    }

    @Test
    void proposedBuyOnALaterDayAfterAnExistingOutflowIsBlamed() {
        // 已有流水里 1 月 3 日有一笔出金 80，本次 1 月 2 日买入 50：按日期顺序 2 日先扣 50，3 日再扣 80 时为负，
        // 责任算到之前最近的一笔本次买入（第 2 行）。
        Optional<CashTimeline.Violation> violation = CashTimeline.firstNegative(List.of(
                effect("2024-01-01", 1, false, "CNY", "100"),
                effect("2024-01-03", 3, false, "CNY", "-80"),
                rowEffect("2024-01-02", 2, "CNY", "-50", 2)));

        assertTrue(violation.isPresent());
        assertEquals(2, violation.get().row());
        assertEquals(LocalDate.parse("2024-01-03"), violation.get().date());
        assertEquals(0, new BigDecimal("30").compareTo(violation.get().deficit()));
    }

    @Test
    void balancesAndBalanceAfterAccumulateInOrder() {
        CashTimeline.Effect first = effect("2024-01-01", 1, false, "CNY", "100");
        CashTimeline.Effect second = effect("2024-01-02", 2, false, "USD", "7");
        CashTimeline.Effect third = effect("2024-01-03", 3, false, "CNY", "-40");

        Map<String, BigDecimal> balances = CashTimeline.balances(List.of(third, first, second));

        assertEquals(0, new BigDecimal("60").compareTo(balances.get("CNY")));
        assertEquals(0, new BigDecimal("7").compareTo(balances.get("USD")));
        assertEquals(0, new BigDecimal("100").compareTo(CashTimeline.balanceAfter(List.of(third, first, second), first)));
        assertEquals(0, new BigDecimal("60").compareTo(CashTimeline.balanceAfter(List.of(third, first, second), third)));
    }

    private static CashTimeline.Effect effect(String date, long orderKey, boolean proposed, String currency, String amount) {
        return new CashTimeline.Effect(LocalDate.parse(date), orderKey, proposed, currency, new BigDecimal(amount), null);
    }

    private static CashTimeline.Effect rowEffect(String date, long orderKey, String currency, String amount, int row) {
        return new CashTimeline.Effect(LocalDate.parse(date), orderKey, true, currency, new BigDecimal(amount), row);
    }
}
