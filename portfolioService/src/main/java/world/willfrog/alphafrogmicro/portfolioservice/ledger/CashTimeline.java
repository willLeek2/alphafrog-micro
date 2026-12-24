package world.willfrog.alphafrogmicro.portfolioservice.ledger;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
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
        public String describe() {
            return date + " 还差 " + deficit.toPlainString() + " " + currency;
        }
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
