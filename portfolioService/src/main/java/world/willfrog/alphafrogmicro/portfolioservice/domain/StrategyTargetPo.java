package world.willfrog.alphafrogmicro.portfolioservice.domain;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;

@Data
public class StrategyTargetPo {
    private Long id;
    private Long strategyId;
    private String userId;
    private String symbol;
    private String symbolType;
    private BigDecimal targetWeight;
    /** 目标组：DEFAULT、ON_TRUE、ON_FALSE。 */
    private String targetGroup;
    private LocalDate effectiveDate;
    private OffsetDateTime createdAt;
    private OffsetDateTime updatedAt;
    private String extJson;
}
