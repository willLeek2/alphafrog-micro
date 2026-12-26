package world.willfrog.alphafrogmicro.portfolioservice.dto;

import lombok.Builder;
import lombok.Data;

import java.math.BigDecimal;

/**
 * 一笔成交入账时自动补记的入金：手动分仓买入时账上现金不够，系统按缺口补记的那笔入金。
 * 只在保存接口的返回里带，没有补记时整个对象为空。
 */
@Data
@Builder
public class TradeAutoDeposit {
    /** 补记金额，等于现金缺口，最多 6 位小数。 */
    private BigDecimal amount;
    /** 币种，和成交的币种相同。 */
    private String currency;
    /** 这笔入金在现金流水里的编号。 */
    private Long flowId;
}
