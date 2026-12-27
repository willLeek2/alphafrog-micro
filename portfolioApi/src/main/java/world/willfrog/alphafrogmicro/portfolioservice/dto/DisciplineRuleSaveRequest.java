package world.willfrog.alphafrogmicro.portfolioservice.dto;

import jakarta.validation.Valid;
import lombok.Data;

import java.util.List;

@Data
public class DisciplineRuleSaveRequest {
    private String name;
    private String description;
    private String ruleJson;
    private Integer rank;
    private Boolean enabled;
    @Valid
    private List<DisciplineRuleTargetRequest> targets;
}
