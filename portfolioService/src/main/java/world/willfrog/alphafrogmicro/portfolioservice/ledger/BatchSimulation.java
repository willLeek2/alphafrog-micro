package world.willfrog.alphafrogmicro.portfolioservice.ledger;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 批量录入的按时间顺序模拟：把一个分仓已有的流水和本次准备写入的成交放在一起，
 * 逐笔检查「卖出不能超过当时持仓」，再算出每笔买入需要自动补记的入金。
 * 持仓发现问题时不中断，而是把责任算到本次某一笔上，记下错误后把那一笔拿掉继续模拟，
 * 这样一次提交里所有有问题的行都能报出来；现金不够不再报错，按行补记入金（见 {@link #planAutoDeposits}）。
 */
public final class BatchSimulation {
    private static final BigDecimal DUST = new BigDecimal("0.0000005");

    private BatchSimulation() {
    }

    /** 参与持仓模拟的一笔成交。proposed 表示本次准备写入的；row 是请求里的行号（从 1 开始）。 */
    public record Leg(
            LocalDate date,
            long orderKey,
            boolean proposed,
            Integer row,
            String symbol,
            String symbolType,
            String currency,
            String eventType,
            BigDecimal quantity
    ) {
        public String key() {
            return symbol + "|" + symbolType + "|" + currency;
        }
    }

    /**
     * 按顺序模拟持仓。有问题的本次卖出记进 errors（key 为行号）并加进 failed；
     * 返回每一笔本次成交记完后其标的的持仓数量（key 为行号）。
     */
    public static Map<Integer, BigDecimal> checkHoldings(List<Leg> legs, Map<Integer, String> errors, Set<Integer> failed) {
        List<Leg> ordered = new ArrayList<>(legs);
        ordered.sort(Comparator.comparing(Leg::date)
                .thenComparingInt(l -> l.proposed() ? 1 : 0)
                .thenComparingLong(Leg::orderKey));
        Map<String, BigDecimal> quantities = new LinkedHashMap<>();
        Map<String, Leg> lastProposedSell = new HashMap<>();
        Map<Integer, BigDecimal> quantityAfter = new HashMap<>();
        for (Leg leg : ordered) {
            String key = leg.key();
            BigDecimal have = quantities.getOrDefault(key, BigDecimal.ZERO);
            if ("BUY".equals(leg.eventType())) {
                quantities.put(key, have.add(leg.quantity()));
            } else {
                BigDecimal remaining = have.subtract(leg.quantity());
                if (remaining.signum() < 0 && remaining.abs().compareTo(DUST) > 0) {
                    Leg responsible = leg.proposed() ? leg : lastProposedSell.get(key);
                    if (responsible == null) {
                        continue;
                    }
                    if (failed.add(responsible.row())) {
                        // 本次这笔卖出自己就超过当时持仓，或者它把持仓卖光后、后面一条已有流水没得卖了。
                        errors.put(responsible.row(), responsible == leg
                                ? "卖出数量超过当时持仓 " + plain(have)
                                : "这笔成交后，" + leg.date() + " 已有的一笔卖出持仓不足（当时持仓 " + plain(have) + "）");
                    }
                    if (responsible != leg) {
                        // 把那一笔有问题的本次卖出拿掉，再按原持仓重算这一笔。
                        lastProposedSell.remove(key);
                        quantities.put(key, have.add(responsible.quantity()));
                        have = quantities.get(key);
                        remaining = have.subtract(leg.quantity());
                        if (remaining.signum() < 0 && remaining.abs().compareTo(DUST) > 0) {
                            continue;
                        }
                    } else {
                        continue;
                    }
                }
                quantities.put(key, remaining.abs().compareTo(DUST) <= 0 ? BigDecimal.ZERO : remaining);
            }
            if (leg.proposed()) {
                quantityAfter.put(leg.row(), quantities.get(key));
                if ("SELL".equals(leg.eventType())) {
                    lastProposedSell.put(key, leg);
                }
            }
        }
        return quantityAfter;
    }

    /**
     * 按顺序模拟现金：哪一笔本次买入让现金变成负数，就为它补一笔入金把余额补到 0 再继续，
     * 返回每行需要补记的金额（key 为行号，不需要补记的行不在里面）。
     * 已有流水本身就已经为负时返回空方案、不报错（迁移前的历史数据由迁移与估值处理）。
     */
    public static Map<Integer, BigDecimal> planAutoDeposits(List<CashTimeline.Effect> effects) {
        CashTimeline.AutoDepositPlan plan = CashTimeline.planAutoDeposits(effects);
        return plan.unfixable().isPresent() ? Map.of() : plan.amounts();
    }

    private static String plain(BigDecimal value) {
        return value.setScale(6, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
    }
}
