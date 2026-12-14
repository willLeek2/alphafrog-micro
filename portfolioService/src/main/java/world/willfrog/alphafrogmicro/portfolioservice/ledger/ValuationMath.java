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
 */
public final class ValuationMath {
    private static final int MONEY_SCALE = 2;
    private static final int RATIO_SCALE = 4;

    private ValuationMath() {
    }

    public static ValuationResponse assemble(String valuationDate, String baseCurrency, List<PricedLine> lines) {
        Map<String, Bucket> buckets = new LinkedHashMap<>();
        List<ValuationResponse.ValuationPosition> positions = new ArrayList<>();
        for (PricedLine line : lines) {
            BigDecimal marketValue = money(line.lastPrice().multiply(line.quantity()));
            BigDecimal cost = money(line.avgCost().multiply(line.quantity()));
            BigDecimal pnl = marketValue.subtract(cost);
            Bucket bucket = buckets.computeIfAbsent(line.currency(), ignored -> new Bucket());
            bucket.market = bucket.market.add(marketValue);
            bucket.cost = bucket.cost.add(cost);
            positions.add(ValuationResponse.ValuationPosition.builder()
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

    private static final class Bucket {
        private BigDecimal market = BigDecimal.ZERO.setScale(MONEY_SCALE, RoundingMode.HALF_UP);
        private BigDecimal cost = BigDecimal.ZERO.setScale(MONEY_SCALE, RoundingMode.HALF_UP);
    }
}
