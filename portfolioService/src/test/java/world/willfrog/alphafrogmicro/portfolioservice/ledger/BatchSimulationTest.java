package world.willfrog.alphafrogmicro.portfolioservice.ledger;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BatchSimulationTest {

    @Test
    void everyBadRowIsReportedOnceAndGoodRowsStillSimulate() {
        // 已有：1 日入金 2000，2 日买入 A 100 股花 1000。本次五行：
        // 1 卖出 A 100 股得 1200；2 买入 B 100 股花 2000；3 买入 C 100 股花 1500（现金不够）；
        // 4 再卖 A 50 股（已经没有 A）；5 买入 D 100 股花 100（把第 3 行拿掉之后现金够）。
        List<BatchSimulation.Leg> legs = new ArrayList<>();
        legs.add(leg("2024-01-02", 1, false, null, "A", "BUY", "100"));
        legs.add(leg("2024-01-03", 101, true, 1, "A", "SELL", "100"));
        legs.add(leg("2024-01-04", 102, true, 2, "B", "BUY", "100"));
        legs.add(leg("2024-01-07", 105, true, 5, "D", "BUY", "100"));
        // 第 4 行在持仓模拟里单独加，便于检查它被拿掉后其他行不受影响。
        legs.add(leg("2024-01-06", 104, true, 4, "A", "SELL", "50"));
        legs.add(leg("2024-01-05", 103, true, 3, "C", "BUY", "100"));
        Map<Integer, String> errors = new HashMap<>();
        Set<Integer> failed = new HashSet<>();

        Map<Integer, BigDecimal> quantityAfter = BatchSimulation.checkHoldings(legs, errors, failed);

        assertEquals(Map.of(4, "卖出数量超过当时持仓 0"), errors);
        assertEquals(Set.of(4), failed);
        assertEquals(0, new BigDecimal("0").compareTo(quantityAfter.get(1)));
        assertEquals(0, new BigDecimal("100").compareTo(quantityAfter.get(2)));
        assertEquals(0, new BigDecimal("100").compareTo(quantityAfter.get(3)));
        assertNull(quantityAfter.get(4));
        assertEquals(0, new BigDecimal("100").compareTo(quantityAfter.get(5)));

        List<CashTimeline.Effect> effects = new ArrayList<>();
        effects.add(cash("2024-01-01", 1, false, null, "2000"));
        effects.add(cash("2024-01-02", 2, false, null, "-1000"));
        effects.add(cash("2024-01-03", 201, true, 1, "1200"));
        effects.add(cash("2024-01-04", 202, true, 2, "-2000"));
        effects.add(cash("2024-01-05", 203, true, 3, "-1500"));
        effects.add(cash("2024-01-07", 205, true, 5, "-100"));

        // 现金：1000 + 1200 - 2000 = 200，第 3 行买入 1500 缺 1300；补到 0 后第 5 行买入 100 又缺 100。现金不够不再报错。
        assertEquals(Map.of(3, new BigDecimal("1300.000000"), 5, new BigDecimal("100.000000")),
                BatchSimulation.planAutoDeposits(effects));
        assertEquals(1, errors.size());
        assertEquals("卖出数量超过当时持仓 0", errors.get(4));
        assertEquals(Set.of(4), failed);
    }

    @Test
    void proposedSellThatAnExistingSellDependsOnIsBlamed() {
        // 已有 2 日买入 A 100 股、5 日卖出 A 100 股；本次 3 日先卖掉 A 100 股，5 日那笔就没得卖了，责任算到本次这一行。
        List<BatchSimulation.Leg> legs = List.of(
                leg("2024-01-02", 1, false, null, "A", "BUY", "100"),
                leg("2024-01-05", 2, false, null, "A", "SELL", "100"),
                leg("2024-01-03", 101, true, 1, "A", "SELL", "100"));
        Map<Integer, String> errors = new HashMap<>();

        Map<Integer, BigDecimal> quantityAfter = BatchSimulation.checkHoldings(legs, errors, new HashSet<>());

        assertEquals(Map.of(1, "这笔成交后，2024-01-05 已有的一笔卖出持仓不足（当时持仓 0）"), errors);
        assertEquals(0, new BigDecimal("0").compareTo(quantityAfter.get(1)));
    }

    @Test
    void onlyTheRowWhoseBuyOverdrawsIsToppedUp() {
        // 入金 100；第 1 行买入花 50 够用，第 2 行买入花 300 缺 250：只给第 2 行补 250。
        List<CashTimeline.Effect> effects = List.of(
                cash("2024-01-01", 1, false, null, "100"),
                cash("2024-01-02", 101, true, 1, "-50"),
                cash("2024-01-03", 102, true, 2, "-300"));

        assertEquals(Map.of(2, new BigDecimal("250.000000")), BatchSimulation.planAutoDeposits(effects));
    }

    @Test
    void negativeBalanceAlreadyInExistingFlowsProducesNoPlan() {
        List<CashTimeline.Effect> effects = List.of(
                cash("2024-01-01", 1, false, null, "10"),
                cash("2024-01-02", 2, false, null, "-30"),
                cash("2024-01-03", 102, true, 1, "-5"));

        // 已有流水本身就为负，没有本次买入可归责，不补记也不报错（迁移前的历史数据由迁移与估值处理）。
        assertTrue(BatchSimulation.planAutoDeposits(effects).isEmpty());
    }

    private static BatchSimulation.Leg leg(String date, long orderKey, boolean proposed, Integer row, String symbol,
                                           String side, String quantity) {
        return new BatchSimulation.Leg(LocalDate.parse(date), orderKey, proposed, row, symbol, "stock", "CNY", side,
                new BigDecimal(quantity));
    }

    private static CashTimeline.Effect cash(String date, long orderKey, boolean proposed, Integer row, String amount) {
        return new CashTimeline.Effect(LocalDate.parse(date), orderKey, proposed, "CNY", new BigDecimal(amount), row);
    }
}
