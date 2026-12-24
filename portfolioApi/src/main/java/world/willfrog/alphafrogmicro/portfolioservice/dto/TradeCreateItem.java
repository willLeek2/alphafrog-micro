package world.willfrog.alphafrogmicro.portfolioservice.dto;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.math.BigDecimal;
import java.time.OffsetDateTime;

@Data
public class TradeCreateItem {
    @NotBlank
    @Size(max = 64)
    private String symbol;

    @NotBlank
    @Size(max = 32)
    private String symbolType;

    @NotBlank
    @Size(max = 32)
    private String eventType;

    @NotNull
    @DecimalMin("0.00")
    private BigDecimal quantity;

    @DecimalMin("0.00")
    private BigDecimal price;

    @DecimalMin("0.00")
    private BigDecimal fee;

    private BigDecimal slippage;

    /**
     * 业务日期，格式 yyyy-MM-dd。登记和修改以这个字段为准。
     */
    @NotBlank
    @Size(max = 10)
    private String tradeDate;

    private OffsetDateTime tradeTime;

    private OffsetDateTime settleDate;

    @Size(max = 500)
    private String note;

    private String payloadJson;

    /**
     * 所属分仓。批量录入时每笔可以带；修改流水时带上表示要求改到该分仓，省略表示保持原分仓。
     */
    private String silo;
}
