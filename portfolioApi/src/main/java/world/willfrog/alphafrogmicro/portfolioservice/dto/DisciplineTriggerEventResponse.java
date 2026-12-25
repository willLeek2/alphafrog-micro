package world.willfrog.alphafrogmicro.portfolioservice.dto;

import lombok.Builder;
import lombok.Data;

import java.time.OffsetDateTime;

@Data
@Builder
public class DisciplineTriggerEventResponse {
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
}
