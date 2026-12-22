package world.willfrog.alphafrogmicro.portfolioservice.ledger;

import world.willfrog.alphafrogmicro.portfolioservice.dto.ValuationResponse;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 按币种汇总估值。两种及以上币种时，不把市值加到同一个总数里。
 * 分仓改造后可以一次传入多个分仓（每个分仓的持仓明细带自己的 silo），各分仓的现金按币种分别累加；
 * 顶层 cashBalance、netValue 与 totalValue 一样，多币种时置空。
 */
public final class ValuationMath {
    private static final int MONEY_SCALE = 2;
    private static final int RATIO_SCALE = 4;

    private ValuationMath() {
    }

    public static ValuationResponse assemble(String valuationDate, String baseCurrency, List<PricedLine> lines) {
        return assembleParts(valuationDate, baseCurrency, List.of(new SiloLines(null, lines, List.of())));
    }

    /** 多个分仓分别估值后相加；每个分仓的持仓明细带自己的 silo。 */
    public static ValuationResponse assembleParts(String valuationDate, String baseCurrency, List<SiloLines> parts) {
        Map<String, Bucket> buckets = new LinkedHashMap<>();
        List<ValuationResponse.ValuationPosition> positions = new ArrayList<>();
        for (SiloLines part : parts) {
            for (PricedLine line : part.lines()) {
                BigDecimal marketValue = money(line.lastPrice().multiply(line.quantity()));
                BigDecimal cost = money(line.avgCost().multiply(line.quantity()));
                BigDecimal pnl = marketValue.subtract(cost);
                Bucket bucket = buckets.computeIfAbsent(line.currency(), ignored -> new Bucket());
                bucket.market = bucket.market.add(marketValue);
                bucket.cost = bucket.cost.add(cost);
                positions.add(ValuationResponse.ValuationPosition.builder()
                        .silo(part.silo())
                        .symbol(line.symbol())
                        .symbolName(line.symbolName())
                        .symbolType(line.symbolType())
                        .currency(line.currency())
                        .quantity(line.quantity())
                        .avgCost(line.avgCost())
                        .lastPrice(line.lastPrice())
                        .priceDate(line.priceDate())
                        .priceStatus(line.priceStatus())
                        .marketValue(marketValue)
                        .unrealizedPnl(pnl)
                        .unrealizedPnlPct(ratio(pnl, cost))
                        .build());
            }
            for (CashAmount cash : part.cash()) {
                Bucket bucket = buckets.computeIfAbsent(cash.currency(), ignored -> new Bucket());
                bucket.cash = bucket.cash.add(money(cash.amount()));
            }
        }
        if (buckets.isEmpty()) {
            buckets.put(baseCurrency, new Bucket());
        }
        List<ValuationResponse.CurrencyTotal> totals = new ArrayList<>();
        for (Map.Entry<String, Bucket> entry : buckets.entrySet()) {
            Bucket bucket = entry.getValue();
            BigDecimal pnl = bucket.market.subtract(bucket.cost);
            totals.add(ValuationResponse.CurrencyTotal.builder()
                    .currency(entry.getKey())
                    .totalMarketValue(bucket.market)
                    .totalCost(bucket.cost)
                    .unrealizedPnl(pnl)
                    .unrealizedPnlPct(ratio(pnl, bucket.cost))
                    .cashBalance(bucket.cash)
                    .netValue(bucket.market.add(bucket.cash))
                    .build());
        }
        boolean mixed = buckets.size() > 1;
        ValuationResponse.CurrencyTotal only = mixed ? null : totals.get(0);
        return ValuationResponse.builder()
                .valuationDate(valuationDate)
                .multiCurrencyMixed(mixed)
                .currency(mixed ? null : only.getCurrency())
                .totalValue(mixed ? null : only.getTotalMarketValue())
                .pnlAbs(mixed ? null : only.getUnrealizedPnl())
                .pnlPct(mixed ? null : only.getUnrealizedPnlPct())
                .cashBalance(mixed ? null : only.getCashBalance())
                .netValue(mixed ? null : only.getNetValue())
                .silo(parts.size() == 1 ? parts.get(0).silo() : null)
                .currencyTotals(totals)
                .positions(positions)
                .build();
    }

    private static BigDecimal money(BigDecimal value) {
        return value.setScale(MONEY_SCALE, RoundingMode.HALF_UP);
    }

    private static BigDecimal ratio(BigDecimal pnl, BigDecimal cost) {
        if (cost.signum() == 0) {
            return BigDecimal.ZERO.setScale(RATIO_SCALE, RoundingMode.HALF_UP);
        }
        return pnl.divide(cost, RATIO_SCALE, RoundingMode.HALF_UP);
    }

    public record PricedLine(
            String symbol,
            String symbolName,
            String symbolType,
            String currency,
            BigDecimal quantity,
            BigDecimal avgCost,
            BigDecimal lastPrice,
            String priceDate,
            String priceStatus
    ) {
    }

    /** 某个币种截至估值日的现金余额（已累计，可正可负，正常情况下不为负）。 */
    public record CashAmount(
            String currency,
            BigDecimal amount
    ) {
    }

    /** 一个分仓参与估值的全部内容：持仓明细行与分币种现金。 */
    public record SiloLines(
            String silo,
            List<PricedLine> lines,
            List<CashAmount> cash
    ) {
    }

    private static final class Bucket {
        private BigDecimal market = BigDecimal.ZERO.setScale(MONEY_SCALE, RoundingMode.HALF_UP);
        private BigDecimal cost = BigDecimal.ZERO.setScale(MONEY_SCALE, RoundingMode.HALF_UP);
        private BigDecimal cash = BigDecimal.ZERO.setScale(MONEY_SCALE, RoundingMode.HALF_UP);
    }
}
