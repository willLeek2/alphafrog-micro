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
        // 给人看的缺口保留两位小数。
        assertEquals("2024-01-03 还差 50.00 CNY", violation.get().describe());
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

    @Test
    void buyWithoutCashIsToppedUpWithTheDeficitOnItsOwnRow() {
        CashTimeline.AutoDepositPlan plan = CashTimeline.planAutoDeposits(List.of(
                effect("2024-01-01", 1, false, "CNY", "100"),
                rowEffect("2024-01-03", 2, "CNY", "-150", 1)));

        assertTrue(plan.unfixable().isEmpty());
        assertEquals(Map.of(1, new BigDecimal("50.000000")), plan.amounts());
    }

    @Test
    void noTopUpWhenCashCoversTheBuy() {
        CashTimeline.AutoDepositPlan plan = CashTimeline.planAutoDeposits(List.of(
                effect("2024-01-01", 1, false, "CNY", "150"),
                rowEffect("2024-01-03", 2, "CNY", "-150", 1)));

        assertTrue(plan.unfixable().isEmpty());
        assertTrue(plan.amounts().isEmpty());
    }

    @Test
    void eachBuyIsToppedUpForItsOwnDeficitInOrder() {
        // 入金 100；第 1 行买入花 60 剩 40，第 2 行买入花 60 缺 20：只给第 2 行补 20。
        CashTimeline.AutoDepositPlan plan = CashTimeline.planAutoDeposits(List.of(
                effect("2024-01-01", 1, false, "CNY", "100"),
                rowEffect("2024-01-02", 2, "CNY", "-60", 1),
                rowEffect("2024-01-03", 3, "CNY", "-60", 2)));
        assertEquals(Map.of(2, new BigDecimal("20.000000")), plan.amounts());

        // 第 1 行买入花 150 就缺 50，补到 0 后第 2 行买入花 60 再缺 60：两行各补各的。
        CashTimeline.AutoDepositPlan both = CashTimeline.planAutoDeposits(List.of(
                effect("2024-01-01", 1, false, "CNY", "100"),
                rowEffect("2024-01-02", 2, "CNY", "-150", 1),
                rowEffect("2024-01-03", 3, "CNY", "-60", 2)));
        assertEquals(Map.of(1, new BigDecimal("50.000000"), 2, new BigDecimal("60.000000")), both.amounts());
    }

    @Test
    void deficitShowingUpAtALaterExistingOutflowIsChargedToTheEarlierBuy() {
        // 已有 1 日入金 100、20 日出金 60、25 日出金 40（余额正好归零）；本次 10 日买入 50：
        // 10 日后剩 50，20 日出金后缺 10，补到 0 后 25 日出金又缺 40。两处都算在这笔买入上，合计 50。
        CashTimeline.AutoDepositPlan plan = CashTimeline.planAutoDeposits(List.of(
                effect("2024-01-01", 1, false, "CNY", "100"),
                effect("2024-01-25", 3, false, "CNY", "-40"),
                effect("2024-01-20", 2, false, "CNY", "-60"),
                rowEffect("2024-01-10", 4, "CNY", "-50", 1)));

        assertTrue(plan.unfixable().isEmpty());
        assertEquals(Map.of(1, new BigDecimal("50.000000")), plan.amounts());
    }

    @Test
    void amountIsRoundedUpToSixDecimals() {
        CashTimeline.AutoDepositPlan plan = CashTimeline.planAutoDeposits(List.of(
                rowEffect("2024-01-03", 2, "CNY", "-10.1234564", 1)));

        assertEquals(Map.of(1, new BigDecimal("10.123457")), plan.amounts());
    }

    @Test
    void negativeBalanceAlreadyInExistingFlowsIsNotToppedUp() {
        CashTimeline.AutoDepositPlan plan = CashTimeline.planAutoDeposits(List.of(
                effect("2024-01-01", 1, false, "CNY", "10"),
                effect("2024-01-02", 2, false, "CNY", "-30"),
                rowEffect("2024-01-03", 3, "CNY", "5", 1)));

        // 已有流水本身就让余额为负，没有本次买入可以归责：不计算补记，把这一处交给调用方。
        assertTrue(plan.amounts().isEmpty());
        assertTrue(plan.unfixable().isPresent());
        assertNull(plan.unfixable().get().row());
        assertEquals("2024-01-02 还差 20.00 CNY", plan.unfixable().get().describe());
    }

    @Test
    void proposedBuyWithoutARowIsNotToppedUp() {
        CashTimeline.AutoDepositPlan plan = CashTimeline.planAutoDeposits(List.of(
                effect("2024-01-03", 2, true, "CNY", "-150")));

        assertTrue(plan.amounts().isEmpty());
        assertTrue(plan.unfixable().isPresent());
    }

    private static CashTimeline.Effect effect(String date, long orderKey, boolean proposed, String currency, String amount) {
        return new CashTimeline.Effect(LocalDate.parse(date), orderKey, proposed, currency, new BigDecimal(amount), null);
    }

    private static CashTimeline.Effect rowEffect(String date, long orderKey, String currency, String amount, int row) {
        return new CashTimeline.Effect(LocalDate.parse(date), orderKey, true, currency, new BigDecimal(amount), row);
    }
}
