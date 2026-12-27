package world.willfrog.alphafrogmicro.portfolioservice.dto;

import lombok.Builder;
import lombok.Data;

import java.math.BigDecimal;
import java.time.OffsetDateTime;

@Data
@Builder
public class TradeResponse {
    private Long id;
    private Long portfolioId;
    private String symbol;
    private String symbolType;
    private String currency;
    private String eventType;
    private BigDecimal quantity;
    private BigDecimal price;
    private BigDecimal fee;
    private BigDecimal slippage;
    private String tradeDate;
    private OffsetDateTime tradeTime;
    private OffsetDateTime settleDate;
    private String note;
    private String silo;
    /** 这次入账时账上现金不足、系统自动补记的入金；没有补记时为空。只有保存接口的返回里带。 */
    private TradeAutoDeposit autoDeposit;
}
