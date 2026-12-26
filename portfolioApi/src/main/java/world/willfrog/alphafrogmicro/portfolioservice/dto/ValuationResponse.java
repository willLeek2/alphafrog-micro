package world.willfrog.alphafrogmicro.portfolioservice.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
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
    /** 持仓市值，含义不变；两个分仓合计时是两边持仓市值之和。 */
    private BigDecimal totalValue;
    private BigDecimal pnlAbs;
    private BigDecimal pnlPct;
    /** 分仓现金余额，由现金流水按业务日期累计；多币种或两个分仓合计时顶层为空，分币种在 currencyTotals。 */
    private BigDecimal cashBalance;
    /** 分仓净值 = 持仓市值 + 现金余额；多币种时顶层为空。 */
    private BigDecimal netValue;
    /** 按单个分仓查询时的分仓取值；按组合合计查询时为空。 */
    private String silo;
    /** 仅手动分仓估值返回：冻结原文在组合版本为 0 时的 SHA-256。合计和纪律分仓不输出该字段。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String viewContentSha256;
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
        private BigDecimal cashBalance;
        private BigDecimal netValue;
    }

    @Data
    @Builder
    public static class ValuationPosition {
        private String silo;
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
