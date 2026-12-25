package world.willfrog.alphafrogmicro.portfolioservice.domain;

import lombok.Data;

import java.time.OffsetDateTime;

/**
 * 「检查一次」触发事件。一次检查里，每套启用且已有结构化版本的规则写一行；未到期也写未触发。
 */
@Data
public class StrategyTriggerEventPo {
    private Long id;
    private String checkBatchId;
    private Long portfolioId;
    private Long siloId;
    private Long strategyId;
    private Long ruleVersionId;
    private Integer rank;
    private OffsetDateTime checkedAt;
    private String triggerMode;
    private Boolean fired;
    private String targetGroupUsed;
    private String reasonCode;
    private String reasonText;
    private String priceStatus;
    private String targetWeightsJson;
    private String orderSummaryJson;
    private String ruleSnapshotJson;
    private String userId;
    private OffsetDateTime createdAt;
}
