package world.willfrog.alphafrogmicro.portfolioservice.dto;

import lombok.Builder;
import lombok.Data;

import java.math.BigDecimal;
import java.util.List;

@Data
@Builder
public class ValuationResponse {
    private String valuationDate;
    private Boolean multiCurrencyMixed;
    private String currency;
    private BigDecimal totalValue;
    private BigDecimal pnlAbs;
    private BigDecimal pnlPct;
    private List<CurrencyTotal> currencyTotals;
    private List<ValuationPosition> positions;

    @Data
    @Builder
    public static class CurrencyTotal {
        private String currency;
        private BigDecimal totalMarketValue;
        private BigDecimal totalCost;
        private BigDecimal unrealizedPnl;
        private BigDecimal unrealizedPnlPct;
    }

    @Data
    @Builder
    public static class ValuationPosition {
        private String symbol;
        private String symbolName;
        private String symbolType;
        private String currency;
        private BigDecimal quantity;
        private BigDecimal avgCost;
        private BigDecimal lastPrice;
        private String priceDate;
        private String priceStatus;
        private BigDecimal marketValue;
        private BigDecimal unrealizedPnl;
        private BigDecimal unrealizedPnlPct;
    }
}
