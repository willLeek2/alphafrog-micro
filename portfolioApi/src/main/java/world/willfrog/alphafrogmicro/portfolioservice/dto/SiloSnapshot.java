package world.willfrog.alphafrogmicro.portfolioservice.dto;

import lombok.Builder;
import lombok.Data;

import java.math.BigDecimal;
import java.util.List;

/**
 * 一个分仓在某一天的快照：现金余额、持仓市值、净值和持仓明细。
 * 空仓时金额为 0 而不是空值；只有多币种时顶层金额才为空，分币种金额在 currencyTotals 里。
 */
@Data
@Builder
public class SiloSnapshot {
    private Long portfolioId;
    private String silo;
    private String currency;
    private BigDecimal cashBalance;
    private BigDecimal marketValue;
    private BigDecimal netValue;
    private String valuationDate;
    private Boolean multiCurrencyMixed;
    private List<ValuationResponse.CurrencyTotal> currencyTotals;
    private List<ValuationResponse.ValuationPosition> positions;
}
