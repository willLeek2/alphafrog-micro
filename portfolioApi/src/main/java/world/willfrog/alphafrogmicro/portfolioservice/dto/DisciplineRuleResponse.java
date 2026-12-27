package world.willfrog.alphafrogmicro.portfolioservice.dto;

import lombok.Builder;
import lombok.Data;

import java.time.OffsetDateTime;
import java.util.List;

@Data
@Builder
public class DisciplineRuleResponse {
    private Long id;
    private Long portfolioId;
    private Long siloId;
    private String userId;
    private String name;
    private String description;
    private String ruleJson;
    private Integer rank;
    private Boolean enabled;
    private Long currentVersionId;
    private List<DisciplineRuleTargetResponse> targets;
    private OffsetDateTime createdAt;
    private OffsetDateTime updatedAt;
}
