package world.willfrog.alphafrogmicro.portfolioservice.dto;

import lombok.Builder;
import lombok.Data;

import java.math.BigDecimal;

/**
 * 批量录入里一笔入账后的结果：保存后的流水、记账后该币种的现金余额、记账后该标的在手动分仓的持仓数量。
 */
@Data
@Builder
public class TradeBatchItemResult {
    /** 请求里的行号，从 1 开始。 */
    private Integer row;
    private TradeResponse trade;
    private BigDecimal cashAfter;
    private BigDecimal quantityAfter;
}
