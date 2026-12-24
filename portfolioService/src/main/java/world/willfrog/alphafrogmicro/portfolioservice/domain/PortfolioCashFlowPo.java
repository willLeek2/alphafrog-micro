package world.willfrog.alphafrogmicro.portfolioservice.domain;

import lombok.Data;

import java.math.BigDecimal;
import java.time.OffsetDateTime;

/**
 * 现金流水。分仓现金余额由这张表按业务日期、编号累计：入金为正，买入为流出，卖出为流入。
 * 手工或规则买卖每笔成交对应一条 source = TRADE 或 DISCIPLINE_RULE 的现金流水，trade_id 指向那条交易流水。
 */
@Data
public class PortfolioCashFlowPo {
    private Long id;
    private Long portfolioId;
    private String userId;
    private Long siloId;
    /** CASH_IN / CASH_OUT。这一版的新增资金只写 CASH_IN；买卖现金流水的方向也用这两个取值。 */
    private String direction;
    private BigDecimal amount;
    private String currency;
    private String businessDate;
    private Long tradeId;
    /** DEPOSIT 新增资金 / TRADE 手工买卖 / DISCIPLINE_RULE 规则买卖。 */
    private String source;
    private String note;
    private String payloadJson;
    private OffsetDateTime createdAt;
}
