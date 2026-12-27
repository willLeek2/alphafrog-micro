package world.willfrog.alphafrogmicro.portfolioservice.ledger;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 按业务日期顺序累计一个分仓的现金，逐币种记余额。入金为正、买入为负、卖出为正。
 * 用来在写入前检查「按记账顺序现金不能为负」：已有流水加上本次要写的成交一起排好序，
 * 第一个让某个币种余额变成负数的位置就是问题所在，责任算到它之前最近的一笔本次买入上。
 * 手动分仓写入时不算拒绝而是自动补记：{@link #planAutoDeposits} 按同样的顺序累计，
 * 余额为负时视为给责任买入补一笔入金把余额补到 0，再继续累计。
 */
public final class CashTimeline {
    private CashTimeline() {
    }

    /**
     * 一条现金效果。proposed 表示本次准备写入的成交；orderKey 在同一天内排序，已有流水用流水号，
     * 本次成交用行号。同一天里本次成交排在已有流水之后。
     */
    public record Effect(
            LocalDate date,
            long orderKey,
            boolean proposed,
            String currency,
            BigDecimal signedAmount,
            Integer row
    ) {
    }

    public record Violation(
            Integer row,
            String currency,
            BigDecimal deficit,
            LocalDate date
    ) {
        /** 给人看的缺口说明，金额保留两位小数。 */
        public String describe() {
            return date + " 还差 " + deficit.setScale(2, RoundingMode.HALF_UP).toPlainString() + " " + currency;
        }
    }

    /**
     * 自动补记入金的方案：amounts 是每笔本次买入（按行号）需要补记的金额，同一笔买入在几处造成缺口时合并成一个数，
     * 金额向上保留 6 位小数（现金流水表的精度），保证补记后余额不会因为舍入再变成负数；
     * unfixable 非空表示已有流水本身已经让某个币种的余额为负、前面没有任何本次买入可以归责，这时不再计算补记。
     */
    public record AutoDepositPlan(Map<Integer, BigDecimal> amounts, Optional<Violation> unfixable) {
    }

    public static List<Effect> ordered(List<Effect> effects) {
        List<Effect> sorted = new ArrayList<>(effects);
        sorted.sort(Comparator.comparing(Effect::date)
                .thenComparingInt(e -> e.proposed() ? 1 : 0)
                .thenComparingLong(Effect::orderKey));
        return sorted;
    }

    /** 返回第一处让某币种余额为负的位置；没有则为空。row 是责任行的行号（本次成交），已有流水没有行号时为 null。 */
    public static Optional<Violation> firstNegative(List<Effect> effects) {
        Map<String, BigDecimal> balances = new HashMap<>();
        Map<String, Effect> lastProposedOut = new HashMap<>();
        for (Effect effect : ordered(effects)) {
            BigDecimal balance = balances.merge(effect.currency(), effect.signedAmount(), BigDecimal::add);
            if (effect.proposed() && effect.signedAmount().signum() < 0) {
                lastProposedOut.put(effect.currency(), effect);
            }
            if (balance.signum() < 0) {
                Effect responsible = effect.proposed() ? effect : lastProposedOut.getOrDefault(effect.currency(), effect);
                return Optional.of(new Violation(responsible.row(), effect.currency(), balance.abs(), effect.date()));
            }
        }
        return Optional.empty();
    }

    /**
     * 按记账顺序累计现金，某个币种的余额变成负数时，视为给责任成交补记一笔入金把余额补到 0，再继续累计。
     * 责任成交是余额变成负数之前最近的一笔本次买入，补记金额就是这一处的缺口，日期跟随这笔买入。
     * 本次成交没有行号、或者余额为负时前面没有任何本次买入，就不再计算，把这一处放进 unfixable，由调用方决定拒绝还是忽略。
     */
    public static AutoDepositPlan planAutoDeposits(List<Effect> effects) {
        Map<String, BigDecimal> balances = new HashMap<>();
        Map<String, Effect> lastProposedOut = new HashMap<>();
        Map<Integer, BigDecimal> amounts = new LinkedHashMap<>();
        for (Effect effect : ordered(effects)) {
            BigDecimal balance = balances.merge(effect.currency(), effect.signedAmount(), BigDecimal::add);
            if (effect.proposed() && effect.signedAmount().signum() < 0) {
                lastProposedOut.put(effect.currency(), effect);
            }
            if (balance.signum() < 0) {
                Effect responsible = effect.proposed() && effect.signedAmount().signum() < 0
                        ? effect
                        : lastProposedOut.get(effect.currency());
                if (responsible == null || responsible.row() == null) {
                    return new AutoDepositPlan(Collections.unmodifiableMap(amounts), Optional.of(new Violation(
                            responsible == null ? null : responsible.row(), effect.currency(), balance.abs(), effect.date())));
                }
                amounts.merge(responsible.row(), balance.abs(), BigDecimal::add);
                balances.put(effect.currency(), BigDecimal.ZERO);
            }
        }
        amounts.replaceAll((row, amount) -> amount.setScale(6, RoundingMode.CEILING));
        return new AutoDepositPlan(Collections.unmodifiableMap(amounts), Optional.empty());
    }

    /** 全部效果按顺序累计后的分币种余额。 */
    public static Map<String, BigDecimal> balances(List<Effect> effects) {
        Map<String, BigDecimal> balances = new LinkedHashMap<>();
        for (Effect effect : ordered(effects)) {
            balances.merge(effect.currency(), effect.signedAmount(), BigDecimal::add);
        }
        return balances;
    }

    /** 某一条效果记完账之后，它所在币种的余额。 */
    public static BigDecimal balanceAfter(List<Effect> effects, Effect target) {
        Map<String, BigDecimal> balances = new HashMap<>();
        for (Effect effect : ordered(effects)) {
            BigDecimal balance = balances.merge(effect.currency(), effect.signedAmount(), BigDecimal::add);
            if (effect == target) {
                return balance;
            }
        }
        return balances.getOrDefault(target.currency(), BigDecimal.ZERO);
    }
}
