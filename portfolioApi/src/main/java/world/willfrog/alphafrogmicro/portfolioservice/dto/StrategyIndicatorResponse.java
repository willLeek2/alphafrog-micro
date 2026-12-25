package world.willfrog.alphafrogmicro.portfolioservice.dto;

import lombok.Builder;
import lombok.Data;

@Data
@Builder
public class StrategyIndicatorResponse {
    private String name;
    private String field;
    private Integer defaultWindow;
}
