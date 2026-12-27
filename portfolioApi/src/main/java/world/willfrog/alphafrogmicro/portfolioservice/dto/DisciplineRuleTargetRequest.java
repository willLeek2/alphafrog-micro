package world.willfrog.alphafrogmicro.portfolioservice.dto;

import lombok.Data;

import java.math.BigDecimal;

@Data
public class DisciplineRuleTargetRequest {
    private String symbol;
    private String symbolType;
    private BigDecimal targetWeight;
    private String targetGroup;
}
