package world.willfrog.alphafrogmicro.portfolioservice.domain;

import lombok.Data;

import java.math.BigDecimal;
import java.time.OffsetDateTime;

@Data
public class PortfolioTradePo {
    private Long id;
    private Long portfolioId;
    private String userId;
    private String symbol;
    private String symbolType;
    private String currency;
    /**
     * 只在本次重放时使用，交易表没有单独的交易所列。
     */
    private String exchange;
    private String eventType;
    private BigDecimal quantity;
    private BigDecimal price;
    private BigDecimal fee;
    private BigDecimal slippage;
    private String tradeDate;
    private OffsetDateTime tradeTime;
    private OffsetDateTime settleDate;
    private String note;
    private String payloadJson;
    private OffsetDateTime createdAt;
}
