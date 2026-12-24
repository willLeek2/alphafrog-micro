package world.willfrog.alphafrogmicro.portfolioservice.dto;

import lombok.Builder;
import lombok.Data;

import java.math.BigDecimal;
import java.time.OffsetDateTime;

@Data
@Builder
public class CashFlowResponse {
    private Long id;
    private Long portfolioId;
    private String silo;
    private String direction;
    private BigDecimal amount;
    private String currency;
    private String businessDate;
    private Long tradeId;
    private String source;
    private String note;
    private OffsetDateTime createdAt;
}
