package world.willfrog.alphafrogmicro.portfolioservice.domain;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;

@Data
public class StrategyDefinitionPo {
    private Long id;
    private Long portfolioId;
    private String userId;
    private String name;
    private String description;
    private String ruleJson;
    private String rebalanceRule;
    private BigDecimal capitalBase;
    private LocalDate startDate;
    private LocalDate endDate;
    private String status;
    private OffsetDateTime createdAt;
    private OffsetDateTime updatedAt;
    private String extJson;
    /** 纪律分仓主键，引用 alphafrog_portfolio_silo(id)；旧策略允许为空。 */
    private Long siloId;
    /** 同一纪律分仓内的执行名次，1 最先结算。 */
    private Integer rank;
    /** 是否参与「检查一次」。 */
    private Boolean enabled;
    /** 当前规则版本主键；旧策略没有结构化版本时为空。 */
    private Long currentVersionId;
}
