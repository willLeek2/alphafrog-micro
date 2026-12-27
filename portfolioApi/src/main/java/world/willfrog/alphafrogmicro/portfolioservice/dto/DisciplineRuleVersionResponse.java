package world.willfrog.alphafrogmicro.portfolioservice.dto;

import lombok.Builder;
import lombok.Data;

import java.time.OffsetDateTime;

@Data
@Builder
public class DisciplineRuleVersionResponse {
    private Long id;
    private Long strategyId;
    private Integer versionNo;
    private String snapshotJson;
    private OffsetDateTime createdAt;
}
