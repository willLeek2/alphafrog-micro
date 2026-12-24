package world.willfrog.alphafrogmicro.portfolioservice.dto;

import lombok.Builder;
import lombok.Data;

import java.math.BigDecimal;
import java.util.List;

/**
 * 批量录入通过后的返回：保存后的流水（按记账顺序，每笔带记账后的现金与持仓）、
 * 手动分仓记账后的现金余额、净值和持仓。多币种时顶层金额为空，分币种金额在快照接口里查。
 */
@Data
@Builder
public class TradeBatchCreateResponse {
    /** 本次提交的批次编号，同时写进每条流水的 payload。 */
    private String batchId;
    private List<TradeBatchItemResult> items;
    private BigDecimal cashBalance;
    private BigDecimal netValue;
    private List<ValuationResponse.ValuationPosition> positions;
}
