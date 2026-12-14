package world.willfrog.alphafrogmicro.portfolioservice.ledger;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 按交易日期和流水号重放买入、卖出，得到当前持仓。
 * 卖出按当时的加权平均成本扣减总成本，任意时点数量小于零则整段重放失败。
 */
public final class HoldingReplay {
    private static final int SCALE = 6;
    private static final BigDecimal DUST = new BigDecimal("0.0000005");

    private HoldingReplay() {
    }

    public static List<ReplayPosition> replay(List<ReplayLeg> legs) {
        List<ReplayLeg> ordered = new ArrayList<>(legs);
        ordered.sort(Comparator.comparing(ReplayLeg::tradeDate).thenComparingLong(ReplayLeg::id));
        Map<String, Pool> pools = new LinkedHashMap<>();
        for (ReplayLeg leg : ordered) {
            if (!"BUY".equals(leg.eventType()) && !"SELL".equals(leg.eventType())) {
                continue;
            }
            String key = leg.symbol() + "|" + leg.symbolType() + "|" + leg.currency();
            Pool pool = pools.computeIfAbsent(key, ignored -> new Pool(leg));
            if (leg.exchange() != null && !leg.exchange().isBlank()) {
                pool.exchange = leg.exchange();
            }
            if ("BUY".equals(leg.eventType())) {
                pool.cost = pool.cost.add(leg.price().multiply(leg.quantity()));
                pool.quantity = pool.quantity.add(leg.quantity());
                continue;
            }
            BigDecimal remaining = pool.quantity.subtract(leg.quantity());
            if (remaining.abs().compareTo(DUST) < 0) {
                pool.quantity = BigDecimal.ZERO;
                pool.cost = BigDecimal.ZERO;
                continue;
            }
            if (remaining.signum() < 0) {
                throw new NegativeHoldingException(leg.tradeDate(), leg.symbol());
            }
            BigDecimal soldCost = pool.cost.multiply(leg.quantity())
                    .divide(pool.quantity, SCALE, RoundingMode.HALF_UP);
            pool.cost = pool.cost.subtract(soldCost).setScale(SCALE, RoundingMode.HALF_UP);
            if (pool.cost.signum() < 0) {
                pool.cost = BigDecimal.ZERO;
            }
            pool.quantity = remaining;
        }
        List<ReplayPosition> positions = new ArrayList<>();
        for (Pool pool : pools.values()) {
            if (pool.quantity.signum() <= 0) {
                continue;
            }
            BigDecimal avgCost = pool.cost.divide(pool.quantity, SCALE, RoundingMode.HALF_UP);
            positions.add(new ReplayPosition(
                    pool.symbol,
                    pool.symbolType,
                    pool.currency,
                    pool.exchange,
                    pool.quantity,
                    avgCost
            ));
        }
        return positions;
    }

    private static final class Pool {
        private final String symbol;
        private final String symbolType;
        private final String currency;
        private String exchange;
        private BigDecimal quantity = BigDecimal.ZERO;
        private BigDecimal cost = BigDecimal.ZERO;

        private Pool(ReplayLeg leg) {
            this.symbol = leg.symbol();
            this.symbolType = leg.symbolType();
            this.currency = leg.currency();
            this.exchange = leg.exchange();
        }
    }
}
